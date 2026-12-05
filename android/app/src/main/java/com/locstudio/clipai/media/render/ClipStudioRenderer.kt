package com.locstudio.clipai.media.render

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.locstudio.clipai.data.model.CaptionSegment
import com.locstudio.clipai.data.model.FaceTrackKeyFrame
import com.locstudio.clipai.data.model.ReframeMode
import com.locstudio.clipai.data.model.StudioSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

data class ClipRenderRequest(
    val sourceUri: Uri,
    val clipStartMs: Long,
    val clipEndMs: Long,
    val reframeMode: ReframeMode,
    val faceTrack: List<FaceTrackKeyFrame>,
    val captions: List<CaptionSegment>,
    val headlineHook: String,
    val dubSlots: List<DubAudioSlot>,
    val settings: StudioSettings
)

class ClipStudioRenderer(private val context: Context) {

    @OptIn(UnstableApi::class)
    suspend fun renderClip(
        request: ClipRenderRequest,
        outputFile: File,
        sourceBitrateBps: Int = 0,
        sourceFps: Float = 30f,
        onProgress: (Int) -> Unit
    ): Result<File> = runCatching {
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        val targetBitrate = StudioShaderMath.computeTargetBitrateBps(sourceBitrateBps, sourceFps)
        val hdrMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        } else {
            Composition.HDR_MODE_EXPERIMENTAL_FORCE_INTERPRET_HDR_AS_SDR
        }

        val hasMainAudio = withContext(Dispatchers.IO) { hasAudioTrack(request.sourceUri) }
        val primaryComp = buildComposition(request, hasMainAudio = hasMainAudio, useCustomShaders = true, hdrMode = hdrMode)
        val primaryAttempt = runCatching {
            withContext(Dispatchers.Main) {
                runTransformer(primaryComp, outputFile, targetBitrate, highQuality = true, onProgress = onProgress)
            }
        }

        if (primaryAttempt.isFailure) {
            val err = primaryAttempt.exceptionOrNull()
            if (err is CancellationException) throw err
            if (outputFile.exists()) outputFile.delete()
            onProgress(5)

            val compatComp = buildComposition(
                request = request,
                hasMainAudio = hasMainAudio,
                useCustomShaders = false,
                hdrMode = Composition.HDR_MODE_EXPERIMENTAL_FORCE_INTERPRET_HDR_AS_SDR
            )
            withContext(Dispatchers.Main) {
                runTransformer(compatComp, outputFile, targetBitrate, highQuality = false, onProgress = onProgress)
            }
        }

        outputFile
    }

    @OptIn(UnstableApi::class)
    private fun buildComposition(
        request: ClipRenderRequest,
        hasMainAudio: Boolean,
        useCustomShaders: Boolean,
        hdrMode: Int
    ): Composition {
        val mediaBuilder = MediaItem.Builder().setUri(request.sourceUri)
        if (request.clipEndMs > request.clipStartMs) {
            mediaBuilder.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(request.clipStartMs.coerceAtLeast(0L))
                    .setEndPositionMs(request.clipEndMs)
                    .build()
            )
        }

        val sharpen = if (request.settings.preferCasSharpen) 0.52f else 0f
        val videoEffects = buildList<Effect> {
            if (useCustomShaders) {
                when (request.reframeMode) {
                    ReframeMode.AUTO_FACE_TRACK -> add(
                        DynamicFaceReframeEffect(
                            keyframes = request.faceTrack,
                            sharpenStrength = sharpen
                        )
                    )
                    ReframeMode.SPLIT_TWO_SPEAKERS -> add(
                        SplitTwoSpeakersEffect(sharpenStrength = sharpen)
                    )
                    ReframeMode.AMBIENT_BLUR -> add(
                        AmbientBlurSharpenEffect(sharpenStrength = sharpen)
                    )
                }
            } else {
                add(
                    Presentation.createForWidthAndHeight(
                        StudioShaderMath.OUTPUT_WIDTH,
                        StudioShaderMath.OUTPUT_HEIGHT,
                        Presentation.LAYOUT_SCALE_TO_FIT
                    )
                )
            }

            if (request.captions.isNotEmpty() || request.headlineHook.isNotBlank() || request.settings.watermarkText.isNotBlank()) {
                val overlay = DynamicSubtitleOverlay(
                    captions = request.captions,
                    style = request.settings.subtitleStyle,
                    headlineText = if (request.settings.topHeadlineEnabled) request.headlineHook else "",
                    watermarkText = request.settings.watermarkText
                )
                add(OverlayEffect(listOf(overlay)))
            }
        }

        val audioProcessors = buildList<AudioProcessor> {
            if (request.dubSlots.isNotEmpty()) {
                val duckGain = (request.settings.bgmDuckPercent.coerceIn(0, 100) / 100f)
                add(GainProcessor(object : GainProcessor.GainProvider {
                    override fun getGainFactorAtSamplePosition(samplePosition: Long, sampleRate: Int): Float = duckGain
                    override fun isUnityUntil(samplePosition: Long, sampleRate: Int): Long =
                        if (duckGain >= 0.999f) C.TIME_END_OF_SOURCE else C.TIME_UNSET
                }))
            }
        }

        val mainEditedItem = EditedMediaItem.Builder(mediaBuilder.build())
            .setEffects(Effects(audioProcessors, videoEffects))
            .build()

        val mainTrackTypes = if (hasMainAudio) {
            setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
        } else {
            setOf(C.TRACK_TYPE_VIDEO)
        }
        val mainSequence = EditedMediaItemSequence.Builder(mainTrackTypes)
            .addItem(mainEditedItem)
            .build()

        val sequences = mutableListOf(mainSequence)

        // Add synced Vietnamese Edge-TTS voiceover track if dubbed audio exists
        val trackPlan = ClipAudioTimelineBuilder.buildSequentialAudioTrack(request.dubSlots)
        if (trackPlan.isNotEmpty()) {
            val dubSeqBuilder = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            for (slot in trackPlan) {
                if (slot.gapBeforeMs > 0L) {
                    dubSeqBuilder.addGap(slot.gapBeforeMs * 1000L)
                }
                val voiceFile = slot.audioFile
                if (voiceFile != null && voiceFile.exists()) {
                    val voiceItem = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(voiceFile))).build()
                    dubSeqBuilder.addItem(voiceItem)
                }
            }
            sequences += dubSeqBuilder.build()
        }

        return Composition.Builder(sequences)
            .setHdrMode(hdrMode)
            .build()
    }

    @OptIn(UnstableApi::class)
    private suspend fun runTransformer(
        composition: Composition,
        outputFile: File,
        targetBitrate: Int,
        highQuality: Boolean,
        onProgress: (Int) -> Unit
    ) = suspendCancellableCoroutine<Unit> { cont ->
        val progressScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        val encoderFactory = if (highQuality) {
            val videoSettings = VideoEncoderSettings.Builder()
                .setBitrate(targetBitrate)
                .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                .setiFrameIntervalSeconds(1.0f)
                .build()
            val audioSettings = AudioEncoderSettings.Builder()
                .setBitrate(192_000)
                .build()
            DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(videoSettings)
                .setRequestedAudioEncoderSettings(audioSettings)
                .setEnableFallback(true)
                .build()
        } else {
            DefaultEncoderFactory.Builder(context)
                .setEnableFallback(true)
                .build()
        }

        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    progressScope.cancel()
                    onProgress(100)
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    progressScope.cancel()
                    if (cont.isActive) {
                        cont.resumeWith(
                            Result.failure(
                                IllegalStateException(
                                    exportException.message ?: "Lỗi render video (${exportException.errorCodeName})",
                                    exportException
                                )
                            )
                        )
                    }
                }
            })
            .build()

        transformer.start(composition, outputFile.absolutePath)

        val holder = ProgressHolder()
        progressScope.launch {
            var lastPct = -1
            while (isActive && cont.isActive) {
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    val pct = holder.progress.coerceIn(0, 99)
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress(pct)
                    }
                }
                delay(300)
            }
        }

        cont.invokeOnCancellation {
            progressScope.cancel()
            transformer.cancel()
        }
    }

    private fun hasAudioTrack(uri: Uri): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            (0 until extractor.trackCount).any { idx ->
                extractor.getTrackFormat(idx).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
        } catch (_: Exception) {
            true
        } finally {
            runCatching { extractor.release() }
        }
    }

    companion object {
        fun readAudioDurationMs(file: File): Long {
            val extractor = MediaExtractor()
            return try {
                extractor.setDataSource(file.absolutePath)
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/") && fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        return (fmt.getLong(MediaFormat.KEY_DURATION) / 1000L).coerceAtLeast(300L)
                    }
                }
                1500L
            } catch (_: Exception) {
                1500L
            } finally {
                runCatching { extractor.release() }
            }
        }
    }
}
