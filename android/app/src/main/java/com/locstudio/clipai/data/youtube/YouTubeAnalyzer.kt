package com.locstudio.clipai.data.youtube

import com.locstudio.clipai.data.model.CaptionSegment
import com.locstudio.clipai.data.model.HeatmapMarker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class YouTubeVideoMetadata(
    val videoId: String,
    val title: String,
    val author: String,
    val durationMs: Long,
    val streamUrl: String?,
    val audioOnlyUrl: String?,
    val heatmap: List<HeatmapMarker>,
    val captions: List<CaptionSegment>,
    val captionLanguage: String,
    val hdVideoUrl: String? = null,
    val streamUserAgent: String = YouTubeAnalyzer.ANDROID_USER_AGENT
)

private data class WatchPageContext(
    val html: String,
    val apiKey: String,
    val visitorData: String,
    val fallbackPlayerJson: JSONObject?
)

private data class InnerTubeClientSpec(
    val name: String,
    val version: String,
    val headerClientId: String,
    val userAgent: String,
    val androidSdkVersion: Int? = null,
    val deviceMake: String? = null,
    val deviceModel: String? = null,
    val osName: String? = null,
    val osVersion: String? = null
)

class YouTubeAnalyzer(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {

    suspend fun analyzeVideoUrl(rawInput: String): Result<YouTubeVideoMetadata> = withContext(Dispatchers.IO) {
        runCatching {
            val videoId = extractYouTubeVideoId(rawInput)
                ?: throw IllegalArgumentException("Link YouTube không hợp lệ")

            val watchCtx = fetchWatchPageContext(videoId)
            val heatmap = parseHeatmapFromHtml(watchCtx.html)
            val (playerJson, streamUa) = fetchPlayablePlayerJson(videoId, watchCtx)

            val videoDetails = playerJson.optJSONObject("videoDetails") ?: JSONObject()
            val title = videoDetails.optString("title", "Video YouTube #$videoId")
            val author = videoDetails.optString("author", "")
            val lengthSec = videoDetails.optString("lengthSeconds", "0").toLongOrNull() ?: 0L
            val durationMs = (lengthSec * 1000L).coerceAtLeast(0L)

            val streamingData = playerJson.optJSONObject("streamingData") ?: JSONObject()
            val progressiveUrl = pickBestProgressiveMp4(streamingData)
            val hdVideoUrl = pickBestHdVideoStream(streamingData)
            val audioOnlyUrl = pickBestM4aAudioStream(streamingData) ?: pickBestAudioStream(streamingData)

            val captionTrack = pickBestCaptionTrack(playerJson)
                ?: watchCtx.fallbackPlayerJson?.let { pickBestCaptionTrack(it) }
            val captions = if (captionTrack != null) {
                fetchAndParseCaptions(captionTrack.first)
            } else {
                emptyList()
            }

            YouTubeVideoMetadata(
                videoId = videoId,
                title = title,
                author = author,
                durationMs = durationMs,
                streamUrl = progressiveUrl ?: hdVideoUrl,
                audioOnlyUrl = audioOnlyUrl,
                heatmap = heatmap,
                captions = captions,
                captionLanguage = captionTrack?.second ?: "unknown",
                hdVideoUrl = hdVideoUrl,
                streamUserAgent = streamUa
            )
        }
    }

    private fun fetchWatchPageContext(videoId: String): WatchPageContext {
        val urls = listOf(
            "https://www.youtube.com/watch?v=$videoId&hl=vi",
            "https://www.youtube.com/embed/$videoId?hl=vi"
        )
        for (url in urls) {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", WEB_USER_AGENT)
                .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8")
                .get()
                .build()
            val html = runCatching {
                client.newCall(req).execute().use { res ->
                    if (res.isSuccessful) res.body?.string().orEmpty() else ""
                }
            }.getOrDefault("")
            if (html.isNotBlank()) {
                val cfg = extractInnerTubeConfig(html)
                val fallbackPlayer = extractInitialPlayerResponse(html)
                if (cfg.first.isNotBlank() || fallbackPlayer != null) {
                    return WatchPageContext(
                        html = html,
                        apiKey = cfg.first,
                        visitorData = cfg.second,
                        fallbackPlayerJson = fallbackPlayer
                    )
                }
            }
        }
        return WatchPageContext("", "", "", null)
    }

    private fun fetchPlayablePlayerJson(videoId: String, watchCtx: WatchPageContext): Pair<JSONObject, String> {
        var lastError = "Không truy cập được thông tin YouTube"
        val apiKey = watchCtx.apiKey

        for (spec in CLIENT_SPECS) {
            val clientObj = JSONObject().apply {
                put("clientName", spec.name)
                put("clientVersion", spec.version)
                put("hl", "vi")
                put("gl", "VN")
                spec.androidSdkVersion?.let { put("androidSdkVersion", it) }
                spec.deviceMake?.let { put("deviceMake", it) }
                spec.deviceModel?.let { put("deviceModel", it) }
                spec.osName?.let { put("osName", it) }
                spec.osVersion?.let { put("osVersion", it) }
                if (watchCtx.visitorData.isNotBlank()) {
                    put("visitorData", watchCtx.visitorData)
                }
            }
            val payload = JSONObject().apply {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("context", JSONObject().put("client", clientObj))
            }

            val query = if (apiKey.isNotBlank()) "?key=$apiKey&prettyPrint=false" else "?prettyPrint=false"
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/player$query")
                .header("User-Agent", spec.userAgent)
                .header("Content-Type", "application/json")
                .header("Origin", "https://www.youtube.com")
                .header("X-YouTube-Client-Name", spec.headerClientId)
                .header("X-YouTube-Client-Version", spec.version)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val attempt = runCatching {
                client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) {
                        lastError = "Không truy cập được thông tin YouTube (HTTP ${res.code})"
                        return@use null
                    }
                    val json = JSONObject(res.body?.string().orEmpty().ifBlank { "{}" })
                    if (isPlayablePlayerJson(json)) {
                        return@use json
                    }
                    val reason = json.optJSONObject("playabilityStatus")?.optString("reason", "").orEmpty()
                    if (reason.isNotBlank()) {
                        lastError = reason
                    }
                    null
                }
            }.onFailure { err ->
                lastError = err.message ?: lastError
            }.getOrNull()

            if (attempt != null) {
                return attempt to spec.userAgent
            }
        }

        val fallback = watchCtx.fallbackPlayerJson
        if (fallback != null && isPlayablePlayerJson(fallback)) {
            return fallback to WEB_USER_AGENT
        }
        throw IllegalStateException(lastError)
    }

    private fun fetchAndParseCaptions(baseUrl: String): List<CaptionSegment> {
        val urlsToTry = listOf(normalizeCaptionUrl(baseUrl, "json3"), baseUrl).distinct()
        for (targetUrl in urlsToTry) {
            val req = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", WEB_USER_AGENT)
                .get()
                .build()
            val body = runCatching {
                client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) "" else res.body?.string().orEmpty()
                }
            }.getOrDefault("")
            val parsed = parseCaptionsPayload(body)
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    companion object {
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val ANDROID_USER_AGENT =
            "com.google.android.youtube/20.10.38 (Linux; U; Android 14; en_US) gzip"
        private const val IOS_USER_AGENT =
            "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        private const val ANDROID_VR_USER_AGENT =
            "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

        private val CLIENT_SPECS = listOf(
            InnerTubeClientSpec(
                name = "ANDROID",
                version = "20.10.38",
                headerClientId = "3",
                userAgent = ANDROID_USER_AGENT,
                androidSdkVersion = 34
            ),
            InnerTubeClientSpec(
                name = "IOS",
                version = "20.10.4",
                headerClientId = "5",
                userAgent = IOS_USER_AGENT,
                deviceMake = "Apple",
                deviceModel = "iPhone16,2",
                osName = "iPhone",
                osVersion = "18.3.2.22D82"
            ),
            InnerTubeClientSpec(
                name = "ANDROID_VR",
                version = "1.60.19",
                headerClientId = "28",
                userAgent = ANDROID_VR_USER_AGENT,
                androidSdkVersion = 32,
                deviceMake = "Oculus",
                deviceModel = "Quest 3"
            )
        )

        private val YT_ID_REGEX = Regex(
            "(?:youtube\\.com/(?:watch\\?v=|shorts/|live/|embed/)|youtu\\.be/)([A-Za-z0-9_-]{11})"
        )
        private val V_PARAM_REGEX = Regex("[?&]v=([A-Za-z0-9_-]{11})")
        private val API_KEY_REGEX = Regex(""""INNERTUBE_API_KEY"\s*:\s*"([^"]+)"""")
        private val VISITOR_DATA_REGEX = Regex(""""VISITOR_DATA"\s*:\s*"([^"]+)"""")
        private val FMT_PARAM_REGEX = Regex("([?&])fmt=[^&]*")
        private val HEATMAP_MARKERS_REGEX = Regex(""""markers"\s*:\s*(\[\s*\{[^\]]*"intensityScoreNormalized"[^\]]*\])""")
        private val BRACKET_TAG_REGEX = Regex("\\[[^\\]]{1,24}\\]")
        private val XML_P_REGEX = Regex("""<p\b([^>]*)>(.*?)</p>""", setOf(RegexOption.DOT_MATCHES_ALL))
        private val XML_TEXT_REGEX = Regex("""<text\b([^>]*)>(.*?)</text>""", setOf(RegexOption.DOT_MATCHES_ALL))
        private val XML_TAG_STRIP_REGEX = Regex("<[^>]+>")

        fun extractYouTubeVideoId(rawInput: String): String? {
            val trimmed = rawInput.trim()
            if (trimmed.matches(Regex("^[A-Za-z0-9_-]{11}$"))) return trimmed
            YT_ID_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
            V_PARAM_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
            return null
        }

        fun extractInnerTubeConfig(html: String): Pair<String, String> {
            if (html.isBlank()) return "" to ""
            val key = API_KEY_REGEX.find(html)?.groupValues?.getOrNull(1).orEmpty()
            val visitor = VISITOR_DATA_REGEX.find(html)?.groupValues?.getOrNull(1).orEmpty()
            return key to visitor
        }

        fun extractInitialPlayerResponse(html: String): JSONObject? {
            val marker = "var ytInitialPlayerResponse = {"
            val idx = html.indexOf(marker)
            if (idx < 0) return null
            val start = html.indexOf('{', idx)
            if (start < 0) return null
            var depth = 0
            var inString = false
            var escaped = false
            val limit = (start + 900_000).coerceAtMost(html.length)
            for (i in start until limit) {
                val c = html[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (c == '\\' && inString) {
                    escaped = true
                    continue
                }
                if (c == '"') {
                    inString = !inString
                    continue
                }
                if (!inString) {
                    if (c == '{') depth++
                    else if (c == '}') {
                        depth--
                        if (depth == 0) {
                            return runCatching { JSONObject(html.substring(start, i + 1)) }.getOrNull()
                        }
                    }
                }
            }
            return null
        }

        fun isPlayablePlayerJson(playerJson: JSONObject): Boolean {
            val streaming = playerJson.optJSONObject("streamingData") ?: return false
            val prog = pickBestProgressiveMp4(streaming)
            val hd = pickBestHdVideoStream(streaming)
            val aud = pickBestAudioStream(streaming)
            if (prog != null || (hd != null && aud != null)) return true
            val status = playerJson.optJSONObject("playabilityStatus")?.optString("status", "").orEmpty()
            return status.equals("OK", ignoreCase = true) && hd != null
        }

        fun pickBestProgressiveMp4(streamingData: JSONObject): String? {
            val formats = streamingData.optJSONArray("formats") ?: return null
            var bestUrl: String? = null
            var bestHeight = -1
            for (i in 0 until formats.length()) {
                val item = formats.optJSONObject(i) ?: continue
                val mime = item.optString("mimeType", "")
                val url = item.optString("url", "")
                if (url.isNotBlank() && mime.contains("video/mp4", ignoreCase = true)) {
                    val h = item.optInt("height", 0)
                    if (h > bestHeight) {
                        bestHeight = h
                        bestUrl = url
                    }
                }
            }
            return bestUrl
        }

        fun pickBestHdVideoStream(streamingData: JSONObject, maxHeight: Int = 1080): String? {
            val adaptive = streamingData.optJSONArray("adaptiveFormats") ?: return null
            var bestAvcUnderCap: String? = null
            var bestAvcHeight = -1
            var bestAnyMp4UnderCap: String? = null
            var bestAnyHeight = -1
            for (i in 0 until adaptive.length()) {
                val item = adaptive.optJSONObject(i) ?: continue
                val mime = item.optString("mimeType", "")
                val url = item.optString("url", "")
                val h = item.optInt("height", 0)
                if (url.isBlank() || h <= 0 || h > maxHeight || !mime.contains("video/mp4", ignoreCase = true)) {
                    continue
                }
                if (mime.contains("avc1", ignoreCase = true) && h > bestAvcHeight) {
                    bestAvcHeight = h
                    bestAvcUnderCap = url
                }
                if (h > bestAnyHeight) {
                    bestAnyHeight = h
                    bestAnyMp4UnderCap = url
                }
            }
            return bestAvcUnderCap ?: bestAnyMp4UnderCap
        }

        fun pickBestM4aAudioStream(streamingData: JSONObject): String? {
            val adaptive = streamingData.optJSONArray("adaptiveFormats") ?: return null
            var bestUrl: String? = null
            var bestBitrate = -1
            for (i in 0 until adaptive.length()) {
                val item = adaptive.optJSONObject(i) ?: continue
                val mime = item.optString("mimeType", "")
                val url = item.optString("url", "")
                if (url.isNotBlank() && mime.contains("audio/mp4", ignoreCase = true)) {
                    val br = item.optInt("bitrate", 0)
                    if (br > bestBitrate) {
                        bestBitrate = br
                        bestUrl = url
                    }
                }
            }
            return bestUrl
        }

        fun pickBestAudioStream(streamingData: JSONObject): String? {
            val adaptive = streamingData.optJSONArray("adaptiveFormats") ?: return null
            var bestUrl: String? = null
            var bestBitrate = -1
            for (i in 0 until adaptive.length()) {
                val item = adaptive.optJSONObject(i) ?: continue
                val mime = item.optString("mimeType", "")
                val url = item.optString("url", "")
                if (url.isNotBlank() && mime.contains("audio/", ignoreCase = true)) {
                    val br = item.optInt("bitrate", 0)
                    if (br > bestBitrate) {
                        bestBitrate = br
                        bestUrl = url
                    }
                }
            }
            return bestUrl
        }

        private fun pickBestCaptionTrack(playerJson: JSONObject): Pair<String, String>? {
            val tracks = playerJson
                .optJSONObject("captions")
                ?.optJSONObject("playerCaptionsTracklistRenderer")
                ?.optJSONArray("captionTracks") ?: return null

            var fallback: Pair<String, String>? = null
            var english: Pair<String, String>? = null
            for (i in 0 until tracks.length()) {
                val tr = tracks.optJSONObject(i) ?: continue
                val baseUrl = tr.optString("baseUrl", "")
                val lang = tr.optString("languageCode", "")
                if (baseUrl.isBlank()) continue
                if (lang.startsWith("vi")) return baseUrl to lang
                if (lang.startsWith("en") && english == null) english = baseUrl to lang
                if (fallback == null) fallback = baseUrl to lang
            }
            return english ?: fallback
        }

        fun normalizeCaptionUrl(baseUrl: String, fmt: String = "json3"): String {
            if (baseUrl.isBlank()) return ""
            return if (FMT_PARAM_REGEX.containsMatchIn(baseUrl)) {
                FMT_PARAM_REGEX.replace(baseUrl, "$1fmt=$fmt")
            } else {
                val sep = if (baseUrl.contains('?')) '&' else '?'
                "$baseUrl${sep}fmt=$fmt"
            }
        }

        fun parseCaptionsPayload(rawBody: String): List<CaptionSegment> {
            val trimmed = rawBody.trim()
            if (trimmed.isBlank()) return emptyList()
            return if (trimmed.startsWith("{")) {
                parseJson3Captions(trimmed)
            } else {
                parseTimedTextXml(trimmed)
            }
        }

        /**
         * Parses YouTube public "Most Replayed" heatmap markers from watch HTML `ytInitialData`.
         */
        fun parseHeatmapFromHtml(html: String): List<HeatmapMarker> {
            if (html.isBlank()) return emptyList()
            val match = HEATMAP_MARKERS_REGEX.find(html) ?: return emptyList()
            return runCatching {
                val array = JSONArray(match.groupValues[1])
                buildList {
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        val startMs = obj.optString("startMillis", "-1").toLongOrNull()
                            ?: obj.optLong("startMillis", -1L)
                        val durMs = obj.optString("durationMillis", "0").toLongOrNull()
                            ?: obj.optLong("durationMillis", 0L)
                        val intensity = obj.optDouble("intensityScoreNormalized", -1.0).toFloat()
                        if (startMs >= 0L && durMs > 0L && intensity >= 0f) {
                            add(
                                HeatmapMarker(
                                    startMs = startMs,
                                    durationMs = durMs,
                                    intensity = intensity.coerceIn(0f, 1f)
                                )
                            )
                        }
                    }
                }
            }.getOrDefault(emptyList())
        }

        /**
         * Parses YouTube `fmt=json3` timed text events and groups raw token chunks into clean
         * 1.5–4.5s spoken segments suitable for moment snapping, translation, and dubbing.
         */
        fun parseJson3Captions(json3Text: String): List<CaptionSegment> {
            if (json3Text.isBlank()) return emptyList()
            val events = runCatching { JSONObject(json3Text).optJSONArray("events") }.getOrNull()
                ?: return emptyList()

            val rawItems = mutableListOf<Triple<Long, Long, String>>()
            for (i in 0 until events.length()) {
                val ev = events.optJSONObject(i) ?: continue
                val startMs = ev.optLong("tStartMs", -1L)
                if (startMs < 0L) continue
                val durMs = ev.optLong("dDurationMs", 2500L).coerceAtLeast(400L)
                val segs = ev.optJSONArray("segs") ?: continue
                val sb = StringBuilder()
                for (j in 0 until segs.length()) {
                    val utf8 = segs.optJSONObject(j)?.optString("utf8", "").orEmpty()
                    sb.append(utf8)
                }
                val clean = cleanCaptionLine(sb.toString())
                if (clean.isNotBlank()) {
                    rawItems += Triple(startMs, startMs + durMs, clean)
                }
            }
            return groupCaptionChunks(rawItems)
        }

        /**
         * Parses YouTube TimedText XML (`<timedtext format="3"><p t=".." d="..">` or `<text start=".." dur="..">`).
         */
        fun parseTimedTextXml(xmlText: String): List<CaptionSegment> {
            if (xmlText.isBlank()) return emptyList()
            val rawItems = mutableListOf<Triple<Long, Long, String>>()
            val pMatches = XML_P_REGEX.findAll(xmlText).toList()
            if (pMatches.isNotEmpty()) {
                for (m in pMatches) {
                    val attrs = m.groupValues[1]
                    val startMs = extractXmlAttr(attrs, "t")?.toLongOrNull() ?: continue
                    val durMs = (extractXmlAttr(attrs, "d")?.toLongOrNull() ?: 2500L).coerceAtLeast(400L)
                    val clean = cleanCaptionLine(unescapeHtml(XML_TAG_STRIP_REGEX.replace(m.groupValues[2], " ")))
                    if (clean.isNotBlank()) rawItems += Triple(startMs, startMs + durMs, clean)
                }
            } else {
                for (m in XML_TEXT_REGEX.findAll(xmlText)) {
                    val attrs = m.groupValues[1]
                    val startSec = extractXmlAttr(attrs, "start")?.toDoubleOrNull() ?: continue
                    val durSec = (extractXmlAttr(attrs, "dur")?.toDoubleOrNull() ?: 2.5).coerceAtLeast(0.4)
                    val startMs = (startSec * 1000.0).toLong()
                    val durMs = (durSec * 1000.0).toLong()
                    val clean = cleanCaptionLine(unescapeHtml(XML_TAG_STRIP_REGEX.replace(m.groupValues[2], " ")))
                    if (clean.isNotBlank()) rawItems += Triple(startMs, startMs + durMs, clean)
                }
            }
            return groupCaptionChunks(rawItems)
        }

        private fun extractXmlAttr(attrs: String, key: String): String? {
            val regex = Regex("""\b$key="([^"]+)"""")
            return regex.find(attrs)?.groupValues?.getOrNull(1)
        }

        private fun unescapeHtml(raw: String): String = raw
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")

        private fun cleanCaptionLine(raw: String): String = raw
            .replace('\n', ' ')
            .replace("♪", " ")
            .replace(BRACKET_TAG_REGEX, " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        private fun groupCaptionChunks(rawItems: List<Triple<Long, Long, String>>): List<CaptionSegment> {
            if (rawItems.isEmpty()) return emptyList()
            val merged = mutableListOf<CaptionSegment>()
            var curStart = rawItems[0].first
            var curEnd = rawItems[0].second
            val curBuf = StringBuilder(rawItems[0].third)

            fun flush() {
                val text = curBuf.toString().trim()
                if (text.isNotBlank()) {
                    val safeEnd = curEnd.coerceAtLeast(curStart + 700L)
                    merged += CaptionSegment(
                        id = "cap_${merged.size}",
                        startMs = curStart,
                        endMs = safeEnd,
                        originalText = text
                    )
                }
                curBuf.clear()
            }

            for (i in 1 until rawItems.size) {
                val (s, e, text) = rawItems[i]
                val gap = s - curEnd
                val endsSentence = curBuf.isNotEmpty() && curBuf.last() in charArrayOf('.', '?', '!', '。', '？', '！')
                val tooLong = (e - curStart) > 4200L || (curBuf.length + text.length + 1) > 72
                if (gap > 750L || endsSentence || tooLong) {
                    flush()
                    curStart = s
                    curEnd = e
                    curBuf.append(text)
                } else {
                    curBuf.append(' ').append(text)
                    curEnd = maxOf(curEnd, e)
                }
            }
            flush()
            return merged
        }
    }
}
