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
    val captionLanguage: String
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

            val watchHtml = fetchWatchHtml(videoId)
            val heatmap = parseHeatmapFromHtml(watchHtml)
            val playerJson = fetchInnerTubePlayer(videoId)

            val videoDetails = playerJson.optJSONObject("videoDetails") ?: JSONObject()
            val title = videoDetails.optString("title", "Video YouTube #$videoId")
            val author = videoDetails.optString("author", "")
            val lengthSec = videoDetails.optString("lengthSeconds", "0").toLongOrNull() ?: 0L
            val durationMs = (lengthSec * 1000L).coerceAtLeast(0L)

            val streamingData = playerJson.optJSONObject("streamingData") ?: JSONObject()
            val streamUrl = pickBestProgressiveMp4(streamingData)
            val audioOnlyUrl = pickBestAudioStream(streamingData)

            val captionTrack = pickBestCaptionTrack(playerJson)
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
                streamUrl = streamUrl,
                audioOnlyUrl = audioOnlyUrl,
                heatmap = heatmap,
                captions = captions,
                captionLanguage = captionTrack?.second ?: "unknown"
            )
        }
    }

    private fun fetchWatchHtml(videoId: String): String {
        val req = Request.Builder()
            .url("https://www.youtube.com/watch?v=$videoId&hl=vi")
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept-Language", "vi-VN,vi;q=0.9,en-US;q=0.8")
            .get()
            .build()
        return client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) "" else res.body?.string().orEmpty()
        }
    }

    private fun fetchInnerTubePlayer(videoId: String): JSONObject {
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "ANDROID")
                    put("clientVersion", "19.29.37")
                    put("androidSdkVersion", 34)
                    put("hl", "vi")
                    put("gl", "VN")
                })
            })
        }
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .header("User-Agent", ANDROID_USER_AGENT)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) {
                throw IllegalStateException("Không truy cập được thông tin YouTube (HTTP ${res.code})")
            }
            JSONObject(res.body?.string().orEmpty().ifBlank { "{}" })
        }
    }

    private fun pickBestProgressiveMp4(streamingData: JSONObject): String? {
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

    private fun pickBestAudioStream(streamingData: JSONObject): String? {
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

    private fun fetchAndParseCaptions(baseUrl: String): List<CaptionSegment> {
        val json3Url = if (baseUrl.contains("fmt=")) baseUrl else "$baseUrl&fmt=json3"
        val req = Request.Builder()
            .url(json3Url)
            .header("User-Agent", WEB_USER_AGENT)
            .get()
            .build()
        val body = client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return emptyList()
            res.body?.string().orEmpty()
        }
        return parseJson3Captions(body)
    }

    companion object {
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        private const val ANDROID_USER_AGENT =
            "com.google.android.youtube/19.29.37 (Linux; U; Android 14) gzip"

        private val YT_ID_REGEX = Regex(
            "(?:youtube\\.com/(?:watch\\?v=|shorts/|live/|embed/)|youtu\\.be/)([A-Za-z0-9_-]{11})"
        )
        private val V_PARAM_REGEX = Regex("[?&]v=([A-Za-z0-9_-]{11})")
        private val HEATMAP_MARKERS_REGEX = Regex(""""markers"\s*:\s*(\[\s*\{[^\]]*"intensityScoreNormalized"[^\]]*\])""")
        private val BRACKET_TAG_REGEX = Regex("\\[[^\\]]{1,24}\\]")

        fun extractYouTubeVideoId(rawInput: String): String? {
            val trimmed = rawInput.trim()
            if (trimmed.matches(Regex("^[A-Za-z0-9_-]{11}$"))) return trimmed
            YT_ID_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
            V_PARAM_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
            return null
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
         * 1.5–4.5s spoken segments suitable for moment snapping, translation, and Edge-TTS dubbing.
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
                val clean = sb.toString()
                    .replace('\n', ' ')
                    .replace(BRACKET_TAG_REGEX, " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (clean.isNotBlank()) {
                    rawItems += Triple(startMs, startMs + durMs, clean)
                }
            }
            if (rawItems.isEmpty()) return emptyList()

            // Merge tiny fragments into natural readable spoken phrases (<= 4.2s / <= 68 chars)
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
