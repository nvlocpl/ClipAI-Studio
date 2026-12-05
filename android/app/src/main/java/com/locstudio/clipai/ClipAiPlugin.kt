package com.locstudio.clipai

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResult
import com.getcapacitor.Bridge
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import com.locstudio.clipai.data.dubbing.EdgeTtsClient
import com.locstudio.clipai.data.dubbing.FreeTranslator
import com.locstudio.clipai.data.model.AppTab
import com.locstudio.clipai.data.model.CaptionSegment
import com.locstudio.clipai.data.model.ClipSuggestion
import com.locstudio.clipai.data.model.DubVoice
import com.locstudio.clipai.data.model.ReframeMode
import com.locstudio.clipai.data.model.StudioSettings
import com.locstudio.clipai.data.model.SubtitleStyle
import com.locstudio.clipai.data.youtube.YouTubeAnalyzer
import com.locstudio.clipai.data.youtube.YouTubeVideoMetadata
import com.locstudio.clipai.domain.slicer.MomentDetector
import com.locstudio.clipai.media.ExportTarget
import com.locstudio.clipai.media.StorageAndShareHelper
import com.locstudio.clipai.media.render.ClipRenderRequest
import com.locstudio.clipai.media.render.ClipStudioRenderer
import com.locstudio.clipai.media.render.DubAudioSlot
import com.locstudio.clipai.media.render.StudioShaderMath
import com.locstudio.clipai.media.tracking.FaceTrackPlanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@CapacitorPlugin(name = "ClipAi")
class ClipAiPlugin : Plugin() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val analyzedMetaById = ConcurrentHashMap<String, YouTubeVideoMetadata>()
    private lateinit var youtubeAnalyzer: YouTubeAnalyzer
    private lateinit var freeTranslator: FreeTranslator
    private lateinit var edgeTtsClient: EdgeTtsClient
    private lateinit var renderer: ClipStudioRenderer

    override fun load() {
        youtubeAnalyzer = YouTubeAnalyzer()
        freeTranslator = FreeTranslator()
        edgeTtsClient = EdgeTtsClient(context.applicationContext)
        renderer = ClipStudioRenderer(context.applicationContext)
    }

    override fun handleOnDestroy() {
        scope.cancel()
        super.handleOnDestroy()
    }

    @PluginMethod
    fun getPendingSharedUrl(call: PluginCall) {
        val out = JSObject()
        out.put("url", pendingSharedUrl)
        pendingSharedUrl = null
        call.resolve(out)
    }

    @PluginMethod
    fun analyzeYouTube(call: PluginCall) {
        val rawUrl = call.getString("url").orEmpty()
        if (rawUrl.isBlank()) {
            call.reject("Thiếu link YouTube")
            return
        }
        scope.launch {
            youtubeAnalyzer.analyzeVideoUrl(rawUrl)
                .onSuccess { meta ->
                    analyzedMetaById[meta.videoId] = meta
                    val moments = MomentDetector.detectViralMoments(
                        durationMs = meta.durationMs,
                        heatmap = meta.heatmap,
                        captions = meta.captions,
                        fallbackTitle = meta.title
                    )
                    val out = JSObject().apply {
                        put("sourceKind", "youtube")
                        put("videoId", meta.videoId)
                        put("streamUrl", meta.streamUrl ?: "")
                        put("hdVideoUrl", meta.hdVideoUrl ?: "")
                        put("audioOnlyUrl", meta.audioOnlyUrl ?: "")
                        put("streamUserAgent", meta.streamUserAgent)
                        put("title", meta.title)
                        put("durationMs", meta.durationMs)
                        put("width", 1920)
                        put("height", 1080)
                        put("bitrateBps", 0)
                        put("frameRate", 30.0)
                        put("heatmap", JSArray().apply {
                            meta.heatmap.forEach { m ->
                                put(JSObject().apply {
                                    put("startMs", m.startMs)
                                    put("durationMs", m.durationMs)
                                    put("intensity", m.intensity.toDouble())
                                })
                            }
                        })
                        put("captions", captionsToJsArray(meta.captions))
                        put("suggestions", suggestionsToJsArray(moments))
                    }
                    call.resolve(out)
                }
                .onFailure { err ->
                    call.reject(err.message ?: "Không phân tích được YouTube")
                }
        }
    }

    @PluginMethod
    fun pickLocalVideo(call: PluginCall) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "video/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(call, intent, "handleLocalVideoPicked")
    }

    @ActivityCallback
    private fun handleLocalVideoPicked(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        if (result.resultCode != Activity.RESULT_OK || result.data?.data == null) {
            call.reject("Đã hủy chọn video")
            return
        }
        val uri = result.data!!.data!!
        val groqKey = call.getString("groqFreeKey").orEmpty()

        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val file = StorageAndShareHelper.copyContentUriToCache(
                        context,
                        uri,
                        "local_${System.currentTimeMillis()}.mp4"
                    )
                    val metrics = StorageAndShareHelper.inspectVideoMetrics(file)
                    val stt = if (groqKey.isNotBlank()) {
                        freeTranslator.transcribeWithGroqFree(file, groqKey).getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                    Triple(file, metrics, stt)
                }
            }.onSuccess { (file, metrics, sttCaptions) ->
                val defaultLines = sttCaptions.ifEmpty {
                    listOf(
                        CaptionSegment("l0", 0L, 4000L, "Mẹo cực hay bạn nên biết", "Mẹo cực hay bạn nên biết"),
                        CaptionSegment("l1", 4000L, 8000L, "Xem hết video nhé", "Xem hết video nhé")
                    )
                }
                val moments = MomentDetector.detectViralMoments(
                    durationMs = metrics.durationMs,
                    heatmap = emptyList(),
                    captions = defaultLines,
                    fallbackTitle = "Video nổi bật"
                )
                val out = JSObject().apply {
                    put("sourceKind", "local")
                    put("localVideoPath", file.absolutePath)
                    put("title", "Video từ máy")
                    put("durationMs", metrics.durationMs)
                    put("width", metrics.width)
                    put("height", metrics.height)
                    put("bitrateBps", metrics.bitrateBps)
                    put("frameRate", metrics.frameRate.toDouble())
                    put("heatmap", JSArray())
                    put("captions", captionsToJsArray(defaultLines))
                    put("suggestions", suggestionsToJsArray(moments))
                }
                call.resolve(out)
            }.onFailure { err ->
                call.reject(err.message ?: "Không đọc được file video")
            }
        }
    }

    @PluginMethod
    fun translateScript(call: PluginCall) {
        val rawArr = call.getArray("segments") ?: JSONArray()
        val geminiKey = call.getString("geminiFreeKey").orEmpty()
        val segments = parseCaptions(rawArr)

        scope.launch {
            freeTranslator.translateSegments(segments, geminiKey)
                .onSuccess { translated ->
                    call.resolve(JSObject().put("segments", captionsToJsArray(translated)))
                }
                .onFailure { err ->
                    call.reject(err.message ?: "Dịch thất bại")
                }
        }
    }

    @PluginMethod
    fun renderClip(call: PluginCall) {
        val localPath = call.getString("localVideoPath").orEmpty()
        val videoId = call.getString("videoId").orEmpty()
        val cachedMeta = if (videoId.isNotBlank()) analyzedMetaById[videoId] else null
        val streamUrl = call.getString("streamUrl").orEmpty().ifBlank { cachedMeta?.streamUrl.orEmpty() }
        val hdVideoUrl = call.getString("hdVideoUrl").orEmpty().ifBlank { cachedMeta?.hdVideoUrl.orEmpty() }
        val audioOnlyUrl = call.getString("audioOnlyUrl").orEmpty().ifBlank { cachedMeta?.audioOnlyUrl.orEmpty() }
        val streamUa = call.getString("streamUserAgent").orEmpty()
            .ifBlank { cachedMeta?.streamUserAgent ?: YouTubeAnalyzer.ANDROID_USER_AGENT }
        val clipStartMs = call.getLong("clipStartMs", 0L) ?: 0L
        val clipEndMs = call.getLong("clipEndMs", 0L) ?: 0L
        val reframeStr = call.getString("reframeMode") ?: "AUTO_FACE_TRACK"
        val reframeMode = runCatching { ReframeMode.valueOf(reframeStr) }.getOrDefault(ReframeMode.AUTO_FACE_TRACK)
        val rawCaptions = parseCaptions(call.getArray("captions") ?: JSONArray()).filter { it.activeText.isNotBlank() }
        val headlineHook = call.getString("headlineHook").orEmpty()
        val includeDub = call.getBoolean("includeDubVoice", false) ?: false
        val tabStr = call.getString("activeTab") ?: "SLICER"
        val activeTab = runCatching { AppTab.valueOf(tabStr) }.getOrDefault(AppTab.SLICER)
        val settingsObj = call.getObject("settings") ?: JSObject()
        val settings = parseSettings(settingsObj)

        scope.launch {
            runCatching {
                emitProgress(4, "Đang chuẩn bị video nguồn...")
                val sourceFile = if (localPath.isNotBlank() && File(localPath).exists()) {
                    File(localPath)
                } else {
                    val hasAnyUrl = streamUrl.isNotBlank() || (hdVideoUrl.isNotBlank() && audioOnlyUrl.isNotBlank())
                    require(hasAnyUrl) { "Không có link stream YouTube hợp lệ" }
                    val cacheKey = videoId.ifBlank { System.currentTimeMillis().toString() }
                    withContext(Dispatchers.IO) {
                        val hdAttempt = if (hdVideoUrl.isNotBlank() && audioOnlyUrl.isNotBlank()) {
                            runCatching {
                                StorageAndShareHelper.downloadAndMuxHdMp4ToCache(
                                    context = context,
                                    videoUrl = hdVideoUrl,
                                    audioUrl = audioOnlyUrl,
                                    targetName = "yt_${cacheKey}_hd.mp4",
                                    userAgent = streamUa,
                                    onProgress = { pct ->
                                        emitProgress((pct * 0.35f).toInt(), "Đang tải video HD 1080p ($pct%)...")
                                    }
                                )
                            }
                        } else {
                            Result.failure(IllegalStateException("No HD adaptive stream"))
                        }
                        hdAttempt.getOrElse {
                            val fallbackUrl = streamUrl.ifBlank { hdVideoUrl }
                            StorageAndShareHelper.downloadRemoteMp4ToCache(
                                context = context,
                                url = fallbackUrl,
                                targetName = "yt_${cacheKey}.mp4",
                                userAgent = streamUa,
                                onProgress = { pct ->
                                    emitProgress((pct * 0.35f).toInt(), "Đang tải video nguồn ($pct%)...")
                                }
                            )
                        }
                    }
                }

                val metrics = withContext(Dispatchers.IO) {
                    StorageAndShareHelper.inspectVideoMetrics(sourceFile)
                }
                val safeEnd = if (clipEndMs > clipStartMs) clipEndMs.coerceAtMost(metrics.durationMs) else metrics.durationMs
                val clipCaptions = rebaseCaptionsToClip(rawCaptions, clipStartMs, safeEnd)

                val faceTrack = if (reframeMode == ReframeMode.AUTO_FACE_TRACK) {
                    emitProgress(40, "Đang bám khuôn mặt 9:16 (ML Kit)...")
                    FaceTrackPlanner.analyzeClipTrack(sourceFile, clipStartMs, safeEnd).keyframes
                } else {
                    emptyList()
                }

                val dubSlots = mutableListOf<DubAudioSlot>()
                if (includeDub && activeTab == AppTab.DUBBING && clipCaptions.isNotEmpty()) {
                    val ttsDir = StorageAndShareHelper.getDubTempDir(context).apply {
                        listFiles()?.forEach { it.delete() }
                    }
                    clipCaptions.forEachIndexed { idx, seg ->
                        val p = 44 + ((idx + 1) * 20 / clipCaptions.size.coerceAtLeast(1))
                        emitProgress(p, "Đang tạo giọng AI (${idx + 1}/${clipCaptions.size})...")
                        val outTts = File(ttsDir, "dub_$idx.mp3")
                        edgeTtsClient.synthesizeSpeech(
                            text = seg.activeText,
                            voice = settings.defaultVoice,
                            speedMultiplier = settings.voiceSpeed,
                            outputFile = outTts
                        ).getOrNull()?.let { f ->
                            val d = withContext(Dispatchers.IO) { ClipStudioRenderer.readAudioDurationMs(f) }
                            dubSlots += DubAudioSlot(seg.startMs, f, d)
                        }
                    }
                }

                emitProgress(68, "Đang render 1080x1920 CAS + 24Mbps...")
                val outFile = File(StorageAndShareHelper.getExportsDir(context), "clipai_${System.currentTimeMillis()}.mp4")
                val req = ClipRenderRequest(
                    sourceUri = Uri.fromFile(sourceFile),
                    clipStartMs = clipStartMs,
                    clipEndMs = safeEnd,
                    reframeMode = reframeMode,
                    faceTrack = faceTrack,
                    captions = clipCaptions,
                    headlineHook = headlineHook,
                    dubSlots = dubSlots,
                    settings = settings
                )
                renderer.renderClip(
                    request = req,
                    outputFile = outFile,
                    sourceBitrateBps = metrics.bitrateBps,
                    sourceFps = metrics.frameRate,
                    onProgress = { rp ->
                        emitProgress((68 + (rp * 0.32f).toInt()).coerceIn(68, 100), "Đang xuất video ($rp%)...")
                    }
                ).getOrThrow()

                val titleCaption = "${headlineHook.ifBlank { "Shorts nổi bật" }}\n#shorts #tiktok #xuhuong"
                StorageAndShareHelper.copyToClipboard(context, titleCaption)
                val shareUri = StorageAndShareHelper.getShareUri(context, outFile)

                JSObject().apply {
                    put("outputPath", outFile.absolutePath)
                    put("shareUriString", shareUri.toString())
                    put("titleCaption", titleCaption)
                    put("width", StudioShaderMath.OUTPUT_WIDTH)
                    put("height", StudioShaderMath.OUTPUT_HEIGHT)
                    put("fileSizeBytes", outFile.length())
                    put("durationSec", ((safeEnd - clipStartMs).coerceAtLeast(1000L) / 1000L).toInt())
                    put("savedToDevice", false)
                }
            }.onSuccess { resultObj ->
                call.resolve(resultObj)
            }.onFailure { err ->
                call.reject(err.message ?: "Render thất bại")
            }
        }
    }

    @PluginMethod
    fun saveToDownloads(call: PluginCall) {
        val path = call.getString("outputPath").orEmpty()
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                StorageAndShareHelper.saveVideoToPublicDownloads(context, File(path))
            }
            call.resolve(JSObject().apply {
                put("saved", ok)
                put("message", if (ok) "✓ Đã lưu vào Download/ClipAI" else "✕ Lưu máy thất bại")
            })
        }
    }

    @PluginMethod
    fun publishTo(call: PluginCall) {
        val uriStr = call.getString("shareUri").orEmpty()
        val caption = call.getString("captionText").orEmpty()
        val targetStr = call.getString("target") ?: "SYSTEM_SHARE"
        val target = runCatching { ExportTarget.valueOf(targetStr) }.getOrDefault(ExportTarget.SYSTEM_SHARE)
        val msg = StorageAndShareHelper.shareVideoToTarget(context, Uri.parse(uriStr), caption, target)
        call.resolve(JSObject().put("message", msg))
    }

    internal fun hasSharedUrlListener(): Boolean = hasListeners("sharedUrlAction")

    internal fun emitSharedUrl(url: String) {
        notifyListeners("sharedUrlAction", JSObject().put("url", url), false)
    }

    private fun emitProgress(progress: Int, message: String) {
        val ev = JSObject().apply {
            put("progress", progress)
            put("message", message)
        }
        notifyListeners("clipProgress", ev, false)
    }

    private fun parseSettings(obj: JSONObject): StudioSettings {
        val voice = runCatching { DubVoice.valueOf(obj.optString("defaultVoice", "NAM_MINH")) }
            .getOrDefault(DubVoice.NAM_MINH)
        val subStyle = runCatching { SubtitleStyle.valueOf(obj.optString("subtitleStyle", "CAPCUT_YELLOW")) }
            .getOrDefault(SubtitleStyle.CAPCUT_YELLOW)
        return StudioSettings(
            defaultVoice = voice,
            voiceSpeed = obj.optDouble("voiceSpeed", 1.15).toFloat(),
            bgmDuckPercent = obj.optInt("bgmDuckPercent", 25),
            subtitleStyle = subStyle,
            watermarkText = obj.optString("watermarkText", "@LocShorts"),
            topHeadlineEnabled = obj.optBoolean("topHeadlineEnabled", true),
            preferCasSharpen = obj.optBoolean("preferCasSharpen", true),
            geminiFreeKey = obj.optString("geminiFreeKey", ""),
            groqFreeKey = obj.optString("groqFreeKey", "")
        )
    }

    private fun parseCaptions(arr: JSONArray): List<CaptionSegment> = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            add(
                CaptionSegment(
                    id = o.optString("id", "s_$i"),
                    startMs = o.optLong("startMs", 0L),
                    endMs = o.optLong("endMs", 3000L),
                    originalText = o.optString("originalText", ""),
                    translatedText = o.optString("translatedText", "")
                )
            )
        }
    }

    private fun captionsToJsArray(list: List<CaptionSegment>): JSArray = JSArray().apply {
        list.forEach { c ->
            put(JSObject().apply {
                put("id", c.id)
                put("startMs", c.startMs)
                put("endMs", c.endMs)
                put("originalText", c.originalText)
                put("translatedText", c.translatedText)
            })
        }
    }

    private fun suggestionsToJsArray(list: List<ClipSuggestion>): JSArray = JSArray().apply {
        list.forEach { s ->
            put(JSObject().apply {
                put("id", s.id)
                put("titleHook", s.titleHook)
                put("startMs", s.startMs)
                put("endMs", s.endMs)
                put("score", s.score)
                put("reason", s.reason)
                put("suggestedReframe", s.suggestedReframe.name)
                put("captions", captionsToJsArray(s.captions))
            })
        }
    }

    companion object {
        @Volatile
        private var pendingSharedUrl: String? = null

        /**
         * Ensures captions match Media3's clipped timeline `[0, safeEnd - clipStartMs]` whether the caller
         * passed full-video timestamps or already clip-relative MomentDetector captions.
         */
        fun rebaseCaptionsToClip(
            captions: List<CaptionSegment>,
            clipStartMs: Long,
            clipEndMs: Long
        ): List<CaptionSegment> {
            if (captions.isEmpty()) return emptyList()
            val clipDur = (clipEndMs - clipStartMs).coerceAtLeast(1_000L)
            if (clipStartMs <= 0L) {
                return captions
                    .filter { it.endMs > 0L && it.startMs < clipDur }
                    .map {
                        val s = it.startMs.coerceAtLeast(0L)
                        val e = it.endMs.coerceIn(s + 400L, clipDur)
                        it.copy(startMs = s, endMs = e)
                    }
            }
            val maxEnd = captions.maxOf { it.endMs }
            val alreadyClipRelative = captions.none { it.startMs >= clipStartMs } && maxEnd <= clipDur + 5_000L
            if (alreadyClipRelative) {
                return captions.map {
                    val s = it.startMs.coerceAtLeast(0L)
                    val e = it.endMs.coerceIn(s + 400L, clipDur)
                    it.copy(startMs = s, endMs = e)
                }
            }
            return captions
                .filter { it.endMs > clipStartMs && it.startMs < clipEndMs }
                .map {
                    val s = (it.startMs - clipStartMs).coerceAtLeast(0L)
                    val e = (it.endMs - clipStartMs).coerceIn(s + 400L, clipDur)
                    it.copy(startMs = s, endMs = e)
                }
        }

        @JvmStatic
        fun captureIntent(intent: Intent?) {
            if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
                val txt = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (!txt.isNullOrBlank()) pendingSharedUrl = txt
            }
        }

        @JvmStatic
        fun dispatchNewIntent(bridge: Bridge?, intent: Intent?) {
            if (bridge == null || intent?.action != Intent.ACTION_SEND) return
            val txt = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val handle = bridge.getPlugin("ClipAi")?.instance as? ClipAiPlugin
            if (handle != null && handle.hasSharedUrlListener()) {
                pendingSharedUrl = null
                handle.emitSharedUrl(txt)
            } else {
                pendingSharedUrl = txt
            }
        }
    }
}
