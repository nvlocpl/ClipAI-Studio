package com.locstudio.clipai.media.render

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.google.common.util.concurrent.MoreExecutors
import com.locstudio.clipai.data.model.FaceTrackKeyFrame
import com.locstudio.clipai.media.tracking.FaceTrackPlanner
import java.util.concurrent.Executor
import kotlin.math.roundToInt

object StudioShaderMath {
    const val OUTPUT_WIDTH = 1080
    const val OUTPUT_HEIGHT = 1920

    fun computeTargetBitrateBps(sourceBitrateBps: Int, frameRate: Float = 30f): Int {
        val fpsScale = (frameRate.takeIf { it > 0f } ?: 30f).div(30f).coerceIn(1.0f, 1.6f)
        val base = (24_000_000f * fpsScale).roundToInt()
        val boosted = if (sourceBitrateBps > 0) (sourceBitrateBps.toLong() * 3L).coerceAtMost(38_000_000L).toInt() else 0
        return maxOf(base, boosted).coerceIn(18_000_000, 38_000_000)
    }

    /**
     * Computes texture UV transform `(cropW, cropH, offsetX, offsetY)` panning horizontally around
     * `centerX` (`0..1`) so a `16:9` (or arbitrary) source fills `outputWidth x outputHeight` cleanly.
     */
    fun computeDynamicPanCropRect(
        inputWidth: Int,
        inputHeight: Int,
        outputWidth: Int,
        outputHeight: Int,
        centerX: Float
    ): FloatArray {
        val inAspect = inputWidth.coerceAtLeast(1).toFloat() / inputHeight.coerceAtLeast(1).toFloat()
        val outAspect = outputWidth.coerceAtLeast(1).toFloat() / outputHeight.coerceAtLeast(1).toFloat()
        val cropW: Float
        val cropH: Float
        if (inAspect > outAspect) {
            cropW = (outAspect / inAspect).coerceIn(0.1f, 1f)
            cropH = 1f
        } else {
            cropW = 1f
            cropH = (inAspect / outAspect).coerceIn(0.1f, 1f)
        }
        val maxOffX = (1f - cropW).coerceAtLeast(0f)
        val offX = (centerX.coerceIn(0f, 1f) - cropW / 2f).coerceIn(0f, maxOffX)
        val offY = 0.5f * (1f - cropH)
        return floatArrayOf(
            cropW, 0f, 0f, 0f,
            0f, cropH, 0f, 0f,
            0f, 0f, 1f, 0f,
            offX, offY, 0f, 1f
        )
    }

    /**
     * Computes non-distorted UV matrix for half of a top/bottom split screen centered at `focusX`.
     */
    fun computeSplitHalfCropMatrix(
        inputWidth: Int,
        inputHeight: Int,
        panelWidth: Int,
        panelHeight: Int,
        focusX: Float
    ): FloatArray {
        val inAspect = inputWidth.coerceAtLeast(1).toFloat() / inputHeight.coerceAtLeast(1).toFloat()
        val panelAspect = panelWidth.coerceAtLeast(1).toFloat() / panelHeight.coerceAtLeast(1).toFloat()
        var cropW = 0.48f
        var cropH = (cropW * inAspect / panelAspect).coerceIn(0.15f, 1f)
        if (inAspect < panelAspect) {
            cropH = (inAspect / panelAspect).coerceIn(0.15f, 1f)
            cropW = 0.48f
        }
        val offX = (focusX - cropW / 2f).coerceIn(0f, (1f - cropW).coerceAtLeast(0f))
        val offY = 0.5f * (1f - cropH)
        return floatArrayOf(
            cropW, 0f, 0f, 0f,
            0f, cropH, 0f, 0f,
            0f, 0f, 1f, 0f,
            offX, offY, 0f, 1f
        )
    }

    fun computeCoverCropFactors(
        inputWidth: Int,
        inputHeight: Int,
        outputWidth: Int,
        outputHeight: Int
    ): Pair<Float, Float> {
        val inAspect = inputWidth.coerceAtLeast(1).toFloat() / inputHeight.coerceAtLeast(1).toFloat()
        val outAspect = outputWidth.coerceAtLeast(1).toFloat() / outputHeight.coerceAtLeast(1).toFloat()
        return if (inAspect > outAspect) {
            (outAspect / inAspect).coerceIn(0.05f, 1f) to 1f
        } else {
            1f to (inAspect / outAspect).coerceIn(0.05f, 1f)
        }
    }

    fun computeSharpScaleFactors(
        inputWidth: Int,
        inputHeight: Int,
        innerBoxWidth: Int,
        innerBoxHeight: Int,
        outputWidth: Int,
        outputHeight: Int
    ): Pair<Float, Float> {
        val inW = inputWidth.coerceAtLeast(1).toFloat()
        val inH = inputHeight.coerceAtLeast(1).toFloat()
        val boxW = innerBoxWidth.coerceAtLeast(2).toFloat()
        val boxH = innerBoxHeight.coerceAtLeast(2).toFloat()
        val scale = minOf(boxW / inW, boxH / inH)
        val scaleX = ((inW * scale) / outputWidth.coerceAtLeast(2).toFloat()).coerceIn(0.05f, 1f)
        val scaleY = ((inH * scale) / outputHeight.coerceAtLeast(2).toFloat()).coerceIn(0.05f, 1f)
        return scaleX to scaleY
    }

    fun createScaleMatrix(scaleX: Float, scaleY: Float): FloatArray = floatArrayOf(
        scaleX, 0f, 0f, 0f,
        0f, scaleY, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    )

    fun createTexCropMatrix(cropX: Float, cropY: Float): FloatArray {
        val offsetX = 0.5f * (1f - cropX)
        val offsetY = 0.5f * (1f - cropY)
        return floatArrayOf(
            cropX, 0f, 0f, 0f,
            0f, cropY, 0f, 0f,
            0f, 0f, 1f, 0f,
            offsetX, offsetY, 0f, 1f
        )
    }
}

internal object StudioGlsl {
    const val VERTEX = """#version 100
attribute vec4 aFramePosition;
uniform mat4 uTransformationMatrix;
uniform mat4 uTexTransformationMatrix;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = uTransformationMatrix * aFramePosition;
  vec4 texturePosition = vec4(
    aFramePosition.x * 0.5 + 0.5,
    aFramePosition.y * 0.5 + 0.5,
    0.0,
    1.0
  );
  vTexSamplingCoord = (uTexTransformationMatrix * texturePosition).xy;
}
"""

    const val FRAGMENT_SHARP_CAS = """#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec2 uTexelSize;
uniform float uSharpness;
varying vec2 vTexSamplingCoord;

float luma(vec3 c) {
  return dot(c, vec3(0.299, 0.587, 0.114));
}

void main() {
  vec3 c = texture2D(uTexSampler, vTexSamplingCoord).rgb;
  if (uSharpness <= 0.001) {
    gl_FragColor = vec4(c, 1.0);
    return;
  }
  vec3 n = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, -uTexelSize.y)).rgb;
  vec3 s = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0,  uTexelSize.y)).rgb;
  vec3 w = texture2D(uTexSampler, vTexSamplingCoord + vec2(-uTexelSize.x, 0.0)).rgb;
  vec3 e = texture2D(uTexSampler, vTexSamplingCoord + vec2( uTexelSize.x, 0.0)).rgb;

  float lc = luma(c);
  float ln = luma(n);
  float ls = luma(s);
  float lw = luma(w);
  float le = luma(e);

  float avg = 0.25 * (ln + ls + lw + le);
  float detail = lc - avg;

  float minL = min(lc, min(min(ln, ls), min(lw, le)));
  float maxL = max(lc, max(max(ln, ls), max(lw, le)));
  float headroom = max(maxL, 1.0);
  float amp = sqrt(clamp(min(minL, headroom - maxL) / max(maxL, 0.0001), 0.0, 1.0));

  float delta = clamp(detail * uSharpness * (0.45 + 0.55 * amp), -0.09, 0.09);
  vec3 localMin = min(c, min(min(n, s), min(w, e)));
  vec3 localMax = max(c, max(max(n, s), max(w, e)));
  vec3 sharpened = clamp(c + vec3(delta), max(localMin - vec3(0.02), vec3(0.0)), localMax + vec3(0.02));
  gl_FragColor = vec4(sharpened, 1.0);
}
"""

    const val FRAGMENT_DOWNSAMPLE = """#version 100
precision mediump float;
uniform sampler2D uTexSampler;
uniform vec2 uTexelOffset;
varying vec2 vTexSamplingCoord;
void main() {
  vec4 sum = texture2D(uTexSampler, vTexSamplingCoord + vec2(-uTexelOffset.x, -uTexelOffset.y));
  sum += texture2D(uTexSampler, vTexSamplingCoord + vec2( uTexelOffset.x, -uTexelOffset.y));
  sum += texture2D(uTexSampler, vTexSamplingCoord + vec2(-uTexelOffset.x,  uTexelOffset.y));
  sum += texture2D(uTexSampler, vTexSamplingCoord + vec2( uTexelOffset.x,  uTexelOffset.y));
  gl_FragColor = sum * 0.25;
}
"""

    const val FRAGMENT_BLUR = """#version 100
precision mediump float;
uniform sampler2D uTexSampler;
uniform vec2 uStep;
varying vec2 vTexSamplingCoord;
void main() {
  vec4 sum = texture2D(uTexSampler, vTexSamplingCoord) * 0.22702703;
  vec2 off1 = uStep * 1.3846154;
  vec2 off2 = uStep * 3.2307692;
  sum += texture2D(uTexSampler, vTexSamplingCoord + off1) * 0.31621622;
  sum += texture2D(uTexSampler, vTexSamplingCoord - off1) * 0.31621622;
  sum += texture2D(uTexSampler, vTexSamplingCoord + off2) * 0.07027027;
  sum += texture2D(uTexSampler, vTexSamplingCoord - off2) * 0.07027027;
  gl_FragColor = vec4(sum.rgb, 1.0);
}
"""

    const val FRAGMENT_COPY = """#version 100
precision mediump float;
uniform sampler2D uTexSampler;
varying vec2 vTexSamplingCoord;
void main() {
  gl_FragColor = vec4(texture2D(uTexSampler, vTexSamplingCoord).rgb, 1.0);
}
"""
}

/**
 * Dynamic ML-Kit-guided 9:16 panning camera effect + CAS luminance sharpening.
 */
@OptIn(UnstableApi::class)
class DynamicFaceReframeEffect(
    private val keyframes: List<FaceTrackKeyFrame>,
    private val outputWidth: Int = StudioShaderMath.OUTPUT_WIDTH,
    private val outputHeight: Int = StudioShaderMath.OUTPUT_HEIGHT,
    private val sharpenStrength: Float = 0.52f
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return object : BaseGlShaderProgram(useHdr, 2) {
            private val program = try {
                GlProgram(StudioGlsl.VERTEX, StudioGlsl.FRAGMENT_SHARP_CAS)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
            private val quad = GlUtil.getNormalizedCoordinateBounds()
            private val identity = GlUtil.create4x4IdentityMatrix()
            private var inW = outputWidth
            private var inH = outputHeight

            override fun configure(inputWidth: Int, inputHeight: Int): Size {
                inW = inputWidth.coerceAtLeast(2)
                inH = inputHeight.coerceAtLeast(2)
                return Size(outputWidth, outputHeight)
            }

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                val centerX = FaceTrackPlanner.interpolateCenterX(keyframes, presentationTimeUs / 1000L)
                val texMatrix = StudioShaderMath.computeDynamicPanCropRect(
                    inputWidth = inW,
                    inputHeight = inH,
                    outputWidth = outputWidth,
                    outputHeight = outputHeight,
                    centerX = centerX
                )
                program.use()
                program.setBufferAttribute("aFramePosition", quad, GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                program.setFloatsUniform("uTransformationMatrix", identity)
                program.setFloatsUniform("uTexTransformationMatrix", texMatrix)
                program.setFloatsUniform("uTexelSize", floatArrayOf(0.85f / inW, 0.85f / inH))
                program.setFloatUniform("uSharpness", sharpenStrength)
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            }

            override fun release() {
                super.release()
                program.delete()
            }
        }
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

/**
 * Splits a wide horizontal two-speaker video into stacked Top (Left host) + Bottom (Right guest)
 * panels inside 1080x1920 with CAS detail sharpening and zero aspect distortion.
 */
@OptIn(UnstableApi::class)
class SplitTwoSpeakersEffect(
    private val outputWidth: Int = StudioShaderMath.OUTPUT_WIDTH,
    private val outputHeight: Int = StudioShaderMath.OUTPUT_HEIGHT,
    private val sharpenStrength: Float = 0.52f
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return object : BaseGlShaderProgram(useHdr, 2) {
            private val program = try {
                GlProgram(StudioGlsl.VERTEX, StudioGlsl.FRAGMENT_SHARP_CAS)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e)
            }
            private val topQuad = floatArrayOf(
                -1f, 0.005f, 0f, 1f,
                1f, 0.005f, 0f, 1f,
                -1f, 1f, 0f, 1f,
                1f, 1f, 0f, 1f
            )
            private val bottomQuad = floatArrayOf(
                -1f, -1f, 0f, 1f,
                1f, -1f, 0f, 1f,
                -1f, -0.005f, 0f, 1f,
                1f, -0.005f, 0f, 1f
            )
            private val identity = GlUtil.create4x4IdentityMatrix()
            private var inW = 1920
            private var inH = 1080
            private var topTexMatrix = identity
            private var bottomTexMatrix = identity

            override fun configure(inputWidth: Int, inputHeight: Int): Size {
                inW = inputWidth.coerceAtLeast(2)
                inH = inputHeight.coerceAtLeast(2)
                val halfH = outputHeight / 2
                topTexMatrix = StudioShaderMath.computeSplitHalfCropMatrix(inW, inH, outputWidth, halfH, 0.25f)
                bottomTexMatrix = StudioShaderMath.computeSplitHalfCropMatrix(inW, inH, outputWidth, halfH, 0.75f)
                return Size(outputWidth, outputHeight)
            }

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                program.setFloatsUniform("uTransformationMatrix", identity)
                program.setFloatsUniform("uTexelSize", floatArrayOf(0.85f / inW, 0.85f / inH))
                program.setFloatUniform("uSharpness", sharpenStrength)

                program.setBufferAttribute("aFramePosition", topQuad, GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                program.setFloatsUniform("uTexTransformationMatrix", topTexMatrix)
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                program.setBufferAttribute("aFramePosition", bottomQuad, GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                program.setFloatsUniform("uTexTransformationMatrix", bottomTexMatrix)
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            }

            override fun release() {
                super.release()
                program.delete()
            }
        }
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

/**
 * 1/4-to-1/6 resolution Gaussian ambient blur background + centered CAS-sharpened sharp foreground.
 */
@OptIn(UnstableApi::class)
class AmbientBlurSharpenEffect(
    private val outputWidth: Int = StudioShaderMath.OUTPUT_WIDTH,
    private val outputHeight: Int = StudioShaderMath.OUTPUT_HEIGHT,
    private val innerBoxWidth: Int = 972,
    private val innerBoxHeight: Int = 1728,
    private val sharpenStrength: Float = 0.55f
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return object : GlShaderProgram {
            private var inputListener: GlShaderProgram.InputListener = object : GlShaderProgram.InputListener {}
            private var outputListener: GlShaderProgram.OutputListener = object : GlShaderProgram.OutputListener {}
            private var errorListener: GlShaderProgram.ErrorListener = GlShaderProgram.ErrorListener {}
            private var errorExecutor: Executor = MoreExecutors.directExecutor()

            private val downsampleProgram = GlProgram(StudioGlsl.VERTEX, StudioGlsl.FRAGMENT_DOWNSAMPLE)
            private val blurProgram = GlProgram(StudioGlsl.VERTEX, StudioGlsl.FRAGMENT_BLUR)
            private val copyProgram = GlProgram(StudioGlsl.VERTEX, StudioGlsl.FRAGMENT_COPY)
            private val casProgram = GlProgram(StudioGlsl.VERTEX, StudioGlsl.FRAGMENT_SHARP_CAS)

            private val quad = GlUtil.getNormalizedCoordinateBounds()
            private val identity = GlUtil.create4x4IdentityMatrix()

            private var dsTex = GlTextureInfo.UNSET
            private var blurA = GlTextureInfo.UNSET
            private var blurB = GlTextureInfo.UNSET
            private var outTex = GlTextureInfo.UNSET
            private var outInUse = false

            private var lastInW = -1
            private var lastInH = -1
            private var coverMatrix = identity
            private var sharpMatrix = identity
            private var dsOffset = floatArrayOf(0.001f, 0.001f)
            private var casTexel = floatArrayOf(0.001f, 0.001f)

            override fun setInputListener(listener: GlShaderProgram.InputListener) {
                inputListener = listener
                if (!outInUse) listener.onReadyToAcceptInputFrame()
            }

            override fun setOutputListener(listener: GlShaderProgram.OutputListener) {
                outputListener = listener
            }

            override fun setErrorListener(exec: Executor, listener: GlShaderProgram.ErrorListener) {
                errorExecutor = exec
                errorListener = listener
            }

            override fun queueInputFrame(
                glObjectsProvider: GlObjectsProvider,
                inputTexture: GlTextureInfo,
                presentationTimeUs: Long
            ) {
                if (outInUse) return
                try {
                    configureTextures(glObjectsProvider, inputTexture.width, inputTexture.height)
                    outInUse = true

                    GlUtil.focusFramebufferUsingCurrentContext(dsTex.fboId, dsTex.width, dsTex.height)
                    GlUtil.clearFocusedBuffers()
                    downsampleProgram.use()
                    downsampleProgram.setSamplerTexIdUniform("uTexSampler", inputTexture.texId, 0)
                    downsampleProgram.setBufferAttribute("aFramePosition", quad, GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                    downsampleProgram.setFloatsUniform("uTransformationMatrix", identity)
                    downsampleProgram.setFloatsUniform("uTexTransformationMatrix", coverMatrix)
                    downsampleProgram.setFloatsUniform("uTexelOffset", dsOffset)
                    downsampleProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                    blurPass(dsTex, blurA, 1.25f / 270f, 0f)
                    blurPass(blurA, blurB, 0f, 1.25f / 320f)
                    blurPass(blurB, blurA, 1.65f / 180f, 0f)
                    blurPass(blurA, blurB, 0f, 1.65f / 320f)

                    GlUtil.focusFramebufferUsingCurrentContext(outTex.fboId, outTex.width, outTex.height)
                    GLES20.glClearColor(0f, 0f, 0f, 1f)
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

                    copyProgram.use()
                    copyProgram.setBufferAttribute("aFramePosition", quad, GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                    copyProgram.setSamplerTexIdUniform("uTexSampler", blurB.texId, 0)
                    copyProgram.setFloatsUniform("uTransformationMatrix", identity)
                    copyProgram.setFloatsUniform("uTexTransformationMatrix", identity)
                    copyProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                    casProgram.use()
                    casProgram.setBufferAttribute("aFramePosition", quad, GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                    casProgram.setSamplerTexIdUniform("uTexSampler", inputTexture.texId, 0)
                    casProgram.setFloatsUniform("uTransformationMatrix", sharpMatrix)
                    casProgram.setFloatsUniform("uTexTransformationMatrix", identity)
                    casProgram.setFloatsUniform("uTexelSize", casTexel)
                    casProgram.setFloatUniform("uSharpness", sharpenStrength)
                    casProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()

                    inputListener.onInputFrameProcessed(inputTexture)
                    outputListener.onOutputFrameAvailable(outTex, presentationTimeUs)
                } catch (e: Exception) {
                    outInUse = false
                    errorExecutor.execute { errorListener.onError(VideoFrameProcessingException.from(e, presentationTimeUs)) }
                }
            }

            private fun blurPass(src: GlTextureInfo, dst: GlTextureInfo, sx: Float, sy: Float) {
                GlUtil.focusFramebufferUsingCurrentContext(dst.fboId, dst.width, dst.height)
                GlUtil.clearFocusedBuffers()
                blurProgram.use()
                blurProgram.setSamplerTexIdUniform("uTexSampler", src.texId, 0)
                blurProgram.setBufferAttribute("aFramePosition", quad, GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                blurProgram.setFloatsUniform("uTransformationMatrix", identity)
                blurProgram.setFloatsUniform("uTexTransformationMatrix", identity)
                blurProgram.setFloatsUniform("uStep", floatArrayOf(sx, sy))
                blurProgram.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }

            private fun configureTextures(provider: GlObjectsProvider, w: Int, h: Int) {
                dsTex = ensureTex(provider, dsTex, 270, 480)
                blurA = ensureTex(provider, blurA, 180, 320)
                blurB = ensureTex(provider, blurB, 180, 320)
                outTex = ensureTex(provider, outTex, outputWidth, outputHeight)
                if (w != lastInW || h != lastInH) {
                    lastInW = w
                    lastInH = h
                    val (cx, cy) = StudioShaderMath.computeCoverCropFactors(w, h, outputWidth, outputHeight)
                    coverMatrix = StudioShaderMath.createTexCropMatrix(cx, cy)
                    val (sx, sy) = StudioShaderMath.computeSharpScaleFactors(
                        w, h, innerBoxWidth, innerBoxHeight, outputWidth, outputHeight
                    )
                    sharpMatrix = StudioShaderMath.createScaleMatrix(sx, sy)
                    dsOffset = floatArrayOf(1f / w.coerceAtLeast(1), 1f / h.coerceAtLeast(1))
                    casTexel = floatArrayOf(0.85f / w.coerceAtLeast(1), 0.85f / h.coerceAtLeast(1))
                }
            }

            private fun ensureTex(provider: GlObjectsProvider, existing: GlTextureInfo, w: Int, h: Int): GlTextureInfo {
                if (existing != GlTextureInfo.UNSET && existing.width == w && existing.height == h) return existing
                existing.release()
                return provider.createBuffersForTexture(GlUtil.createTexture(w, h, useHdr), w, h)
            }

            override fun releaseOutputFrame(tex: GlTextureInfo) {
                if (outInUse && tex.texId == outTex.texId) {
                    outInUse = false
                    inputListener.onReadyToAcceptInputFrame()
                }
            }

            override fun signalEndOfCurrentInputStream() {
                outputListener.onCurrentOutputStreamEnded()
            }

            override fun flush() {
                outInUse = false
                inputListener.onFlush()
                inputListener.onReadyToAcceptInputFrame()
            }

            override fun release() {
                runCatching { dsTex.release() }
                runCatching { blurA.release() }
                runCatching { blurB.release() }
                runCatching { outTex.release() }
                runCatching { downsampleProgram.delete() }
                runCatching { blurProgram.delete() }
                runCatching { copyProgram.delete() }
                runCatching { casProgram.delete() }
            }
        }
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}
