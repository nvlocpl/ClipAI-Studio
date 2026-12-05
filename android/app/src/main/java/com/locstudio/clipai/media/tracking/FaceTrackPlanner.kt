package com.locstudio.clipai.media.tracking

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.locstudio.clipai.data.model.FaceTrackKeyFrame
import com.locstudio.clipai.data.model.ReframeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.abs

data class FaceTrackAnalysisResult(
    val keyframes: List<FaceTrackKeyFrame>,
    val recommendedMode: ReframeMode,
    val sourceWidth: Int,
    val sourceHeight: Int
)

/**
 * 100% Offline, Free ML Kit face tracking sampler that analyzes sampled frames across a clip
 * window `[clipStartMs, clipEndMs]` and outputs smoothed `[0..1]` horizontal camera pan targets.
 */
object FaceTrackPlanner {

    suspend fun analyzeClipTrack(
        videoFile: File,
        clipStartMs: Long,
        clipEndMs: Long,
        sampleIntervalMs: Long = 400L
    ): FaceTrackAnalysisResult = withContext(Dispatchers.Default) {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.10f)
            .build()
        val detector = FaceDetection.getClient(options)
        val retriever = MediaMetadataRetriever()

        val rawSamples = mutableListOf<FaceTrackKeyFrame>()
        var srcW = 1920
        var srcH = 1080
        var twoSpeakerFrames = 0

        try {
            retriever.setDataSource(videoFile.absolutePath)
            val wRaw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1920
            val hRaw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1080
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) {
                srcW = hRaw
                srcH = wRaw
            } else {
                srcW = wRaw
                srcH = hRaw
            }

            val safeEnd = clipEndMs.coerceAtLeast(clipStartMs + 1000L)
            var t = clipStartMs
            while (t <= safeEnd) {
                val frame = retriever.getFrameAtTime(t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (frame != null) {
                    val thumb = downscaleForMlKit(frame, maxWidth = 480)
                    val faces = detectFacesAwait(detector, thumb)
                    val sample = extractDominantSubject(t - clipStartMs, faces, thumb.width)
                    if (sample.speakerCount >= 2) {
                        val xs = faces.map { it.boundingBox.centerX().toFloat() / thumb.width.coerceAtLeast(1) }
                        if ((xs.maxOrNull() ?: 0.5f) - (xs.minOrNull() ?: 0.5f) > 0.28f) {
                            twoSpeakerFrames++
                        }
                    }
                    rawSamples += sample
                    if (thumb !== frame) thumb.recycle()
                    frame.recycle()
                }
                t += sampleIntervalMs.coerceAtLeast(200L)
            }
        } catch (_: Exception) {
            // Cleanly fall back to center framing if device codec refuses frame extraction
        } finally {
            runCatching { retriever.release() }
            runCatching { detector.close() }
        }

        val halfCropSpan = computeNineSixteenHalfSpan(srcW, srcH)
        val smoothed = smoothCenterTrack(rawSamples, halfCropSpan)
        val recommended = when {
            srcW <= srcH -> ReframeMode.AMBIENT_BLUR
            rawSamples.isNotEmpty() && twoSpeakerFrames >= (rawSamples.size * 0.55f) -> ReframeMode.SPLIT_TWO_SPEAKERS
            else -> ReframeMode.AUTO_FACE_TRACK
        }

        FaceTrackAnalysisResult(
            keyframes = smoothed,
            recommendedMode = recommended,
            sourceWidth = srcW,
            sourceHeight = srcH
        )
    }

    private fun downscaleForMlKit(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val ratio = maxWidth.toFloat() / bitmap.width.toFloat()
        val targetH = (bitmap.height * ratio).toInt().coerceAtLeast(2)
        return Bitmap.createScaledBitmap(bitmap, maxWidth, targetH, true)
    }

    private suspend fun detectFacesAwait(
        detector: com.google.mlkit.vision.face.FaceDetector,
        bitmap: Bitmap
    ): List<Face> = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        detector.process(image)
            .addOnSuccessListener { faces ->
                if (cont.isActive) cont.resume(faces ?: emptyList())
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(emptyList())
            }
    }

    private fun extractDominantSubject(
        relTimeMs: Long,
        faces: List<Face>,
        imageWidth: Int
    ): FaceTrackKeyFrame {
        if (faces.isEmpty()) {
            return FaceTrackKeyFrame(timeMs = relTimeMs, centerXFraction = 0.5f, speakerCount = 0)
        }
        val mainFace = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() } ?: faces.first()
        val normX = (mainFace.boundingBox.centerX().toFloat() / imageWidth.coerceAtLeast(1).toFloat())
            .coerceIn(0.08f, 0.92f)
        return FaceTrackKeyFrame(
            timeMs = relTimeMs,
            centerXFraction = normX,
            speakerCount = faces.size
        )
    }

    /**
     * Computes half the normalized width a 9:16 vertical window covers inside a horizontal/wide source.
     */
    fun computeNineSixteenHalfSpan(sourceWidth: Int, sourceHeight: Int): Float {
        val w = sourceWidth.coerceAtLeast(2).toFloat()
        val h = sourceHeight.coerceAtLeast(2).toFloat()
        val targetCropWidthOnSource = h * (9f / 16f)
        val widthFraction = (targetCropWidthOnSource / w).coerceIn(0.18f, 1f)
        return (widthFraction / 2f).coerceIn(0.09f, 0.5f)
    }

    /**
     * Smooths raw face-detection centers using EMA + deadzone hysteresis so 9:16 tracking glides
     * like a human cameraman without jitter or clipping outside `[halfSpan, 1 - halfSpan]`.
     */
    fun smoothCenterTrack(
        rawSamples: List<FaceTrackKeyFrame>,
        halfCropSpan: Float,
        alpha: Float = 0.24f,
        deadzone: Float = 0.03f
    ): List<FaceTrackKeyFrame> {
        if (rawSamples.isEmpty()) {
            return listOf(FaceTrackKeyFrame(0L, 0.5f, 0))
        }
        val minCenter = halfCropSpan.coerceIn(0.05f, 0.5f)
        val maxCenter = (1f - halfCropSpan).coerceIn(0.5f, 0.95f)
        var current = rawSamples.first().centerXFraction.coerceIn(minCenter, maxCenter)

        return rawSamples.mapIndexed { idx, sample ->
            val target = if (sample.speakerCount == 0) current else sample.centerXFraction.coerceIn(minCenter, maxCenter)
            if (idx > 0 && abs(target - current) > deadzone) {
                current = (current + alpha * (target - current)).coerceIn(minCenter, maxCenter)
            }
            sample.copy(centerXFraction = current)
        }
    }

    fun interpolateCenterX(keyframes: List<FaceTrackKeyFrame>, timeMs: Long): Float {
        if (keyframes.isEmpty()) return 0.5f
        if (timeMs <= keyframes.first().timeMs) return keyframes.first().centerXFraction
        if (timeMs >= keyframes.last().timeMs) return keyframes.last().centerXFraction

        for (i in 0 until keyframes.size - 1) {
            val a = keyframes[i]
            val b = keyframes[i + 1]
            if (timeMs in a.timeMs..b.timeMs) {
                val span = (b.timeMs - a.timeMs).coerceAtLeast(1L).toFloat()
                val t = ((timeMs - a.timeMs).toFloat() / span).coerceIn(0f, 1f)
                return a.centerXFraction + t * (b.centerXFraction - a.centerXFraction)
            }
        }
        return keyframes.last().centerXFraction
    }
}
