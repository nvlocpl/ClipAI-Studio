package com.locstudio.clipai.data.dubbing

import com.locstudio.clipai.data.model.CaptionSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 100% Free script translator & optional Whisper transcriber:
 * - Default mode uses Google Translate public client endpoint (0đ, zero key required) + spoken cleanup.
 * - Optional Free Tier keys (Gemini AI Studio / Groq Whisper) upgrade storytelling hook & raw audio STT.
 */
class FreeTranslator(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()
) {

    suspend fun translateSegments(
        segments: List<CaptionSegment>,
        geminiFreeKey: String = ""
    ): Result<List<CaptionSegment>> = withContext(Dispatchers.IO) {
        if (segments.isEmpty()) return@withContext Result.success(emptyList())

        val key = geminiFreeKey.trim()
        if (key.isNotEmpty()) {
            val geminiResult = runCatching { translateWithGeminiFree(segments, key) }
            if (geminiResult.isSuccess) return@withContext geminiResult
        }

        runCatching { translateWithGoogleFree(segments) }
    }

    private fun translateWithGoogleFree(segments: List<CaptionSegment>): List<CaptionSegment> {
        val batchSize = 12
        val output = mutableListOf<CaptionSegment>()
        for (chunk in segments.chunked(batchSize)) {
            val joined = chunk.joinToString("\n$BATCH_SEPARATOR\n") { it.originalText.trim() }
            val encoded = URLEncoder.encode(joined, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=vi&dt=t&q=$encoded"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build()

            val responseText = client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    throw IllegalStateException("Dịch miễn phí lỗi HTTP ${res.code}")
                }
                res.body?.string().orEmpty()
            }

            val translatedBlock = parseGoogleTranslateResponse(responseText)
            val splitParts = translatedBlock.split(Regex("\\s*###\\s*"))
            chunk.forEachIndexed { idx, seg ->
                val vi = splitParts.getOrNull(idx)?.trim()?.takeIf { it.isNotBlank() }
                    ?: seg.originalText
                output += seg.copy(translatedText = cleanSpokenVietnamese(vi))
            }
        }
        return output
    }

    private fun translateWithGeminiFree(
        segments: List<CaptionSegment>,
        apiKey: String
    ): List<CaptionSegment> {
        val numberedLines = segments.mapIndexed { idx, seg -> "$idx|${seg.originalText}" }.joinToString("\n")
        val prompt = """
            Dịch và viết lại các câu thoại video ngắn sau sang tiếng Việt tự nhiên để đọc lồng tiếng Shorts/TikTok.
            Câu 0 phải thật cuốn (Hook giữ người xem). Giữ nguyên số lượng và đúng định dạng mỗi dòng `index|câu_dịch`:
            $numberedLines
        """.trimIndent()

        val bodyJson = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            ))
        }

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
            .header("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val rawJson = client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("Gemini HTTP ${res.code}")
            res.body?.string().orEmpty()
        }

        val replyText = JSONObject(rawJson)
            .optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?.optJSONObject(0)
            ?.optString("text", "")
            .orEmpty()

        val map = mutableMapOf<Int, String>()
        replyText.lines().forEach { line ->
            val sep = line.indexOf('|')
            if (sep > 0) {
                val idx = line.substring(0, sep).trim().toIntOrNull()
                val text = line.substring(sep + 1).trim()
                if (idx != null && text.isNotBlank()) {
                    map[idx] = cleanSpokenVietnamese(text)
                }
            }
        }
        if (map.isEmpty()) throw IllegalStateException("Gemini không trả đúng định dạng")
        return segments.mapIndexed { idx, seg ->
            seg.copy(translatedText = map[idx] ?: seg.originalText)
        }
    }

    /**
     * Optional Groq Whisper Free Tier audio-to-captions for local videos without embedded captions.
     */
    suspend fun transcribeWithGroqFree(
        mediaFile: File,
        groqApiKey: String
    ): Result<List<CaptionSegment>> = withContext(Dispatchers.IO) {
        runCatching {
            val key = groqApiKey.trim()
            require(key.isNotEmpty()) { "Cần Groq Free Key để tự nghe file không có sẵn phụ đề" }
            require(mediaFile.exists()) { "Không tìm thấy file âm thanh/video" }

            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    mediaFile.name,
                    mediaFile.asRequestBody("application/octet-stream".toMediaType())
                )
                .addFormDataPart("model", "whisper-large-v3-turbo")
                .addFormDataPart("response_format", "verbose_json")
                .build()

            val req = Request.Builder()
                .url("https://api.groq.com/openai/v1/audio/transcriptions")
                .header("Authorization", "Bearer $key")
                .post(body)
                .build()

            val raw = client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) throw IllegalStateException("Groq Whisper HTTP ${res.code}")
                res.body?.string().orEmpty()
            }
            parseWhisperSegments(raw)
        }
    }

    companion object {
        private const val BATCH_SEPARATOR = "###"

        fun parseGoogleTranslateResponse(rawResponse: String): String {
            if (rawResponse.isBlank()) return ""
            val root = JSONArray(rawResponse)
            val sentences = root.optJSONArray(0) ?: return ""
            val sb = StringBuilder()
            for (i in 0 until sentences.length()) {
                val part = sentences.optJSONArray(i)?.optString(0, "").orEmpty()
                sb.append(part)
            }
            return sb.toString().trim()
        }

        fun parseWhisperSegments(verboseJson: String): List<CaptionSegment> {
            val arr = JSONObject(verboseJson).optJSONArray("segments") ?: return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val startMs = (item.optDouble("start", 0.0) * 1000.0).toLong()
                    val endMs = (item.optDouble("end", 0.0) * 1000.0).toLong().coerceAtLeast(startMs + 500L)
                    val text = item.optString("text", "").trim()
                    if (text.isNotBlank()) {
                        add(CaptionSegment(id = "stt_$i", startMs = startMs, endMs = endMs, originalText = text))
                    }
                }
            }
        }

        fun cleanSpokenVietnamese(raw: String): String = raw
            .replace(Regex("\\s+"), " ")
            .replace(" ,", ",")
            .replace(" .", ".")
            .trim()
    }
}
