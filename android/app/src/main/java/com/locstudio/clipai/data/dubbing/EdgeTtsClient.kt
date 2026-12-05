package com.locstudio.clipai.data.dubbing

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.locstudio.clipai.data.model.DubVoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/**
 * 100% Free Vietnamese TTS synthesizer:
 * 1. Edge Read Aloud WebSocket neural voice
 * 2. Google Translate Free TTS MP3 stream (zero auth/DRM, always-available online fallback)
 * 3. Offline Android built-in TextToSpeech engine
 */
class EdgeTtsClient(
    private val context: Context,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
) {

    suspend fun synthesizeSpeech(
        text: String,
        voice: DubVoice,
        speedMultiplier: Float,
        outputFile: File
    ): Result<File> = withContext(Dispatchers.IO) {
        val cleanText = text.trim()
        if (cleanText.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Nội dung đọc trống"))
        }
        outputFile.parentFile?.mkdirs()

        val edgeAttempt = runCatching {
            withTimeout(5_500L) {
                synthesizeViaEdgeWebSocket(cleanText, voice, speedMultiplier, outputFile)
            }
        }
        if (edgeAttempt.isSuccess && outputFile.exists() && outputFile.length() > 128L) {
            return@withContext Result.success(outputFile)
        }

        // Fast, zero-DRM online fallback via Google Translate Free TTS (24kHz MP3)
        val googleAttempt = runCatching {
            withTimeout(15_000L) {
                synthesizeViaGoogleTts(cleanText, outputFile)
            }
        }
        if (googleAttempt.isSuccess && outputFile.exists() && outputFile.length() > 128L) {
            return@withContext Result.success(outputFile)
        }

        // Offline fallback using Android's built-in TTS engine (0đ, offline)
        val wavFallback = File(outputFile.parentFile, outputFile.nameWithoutExtension + ".wav")
        val androidAttempt = runCatching {
            withTimeout(20_000L) {
                synthesizeViaAndroidTts(cleanText, speedMultiplier, wavFallback)
            }
        }
        if (androidAttempt.isSuccess && wavFallback.exists() && wavFallback.length() > 128L) {
            return@withContext Result.success(wavFallback)
        }

        Result.failure(
            googleAttempt.exceptionOrNull()
                ?: androidAttempt.exceptionOrNull()
                ?: edgeAttempt.exceptionOrNull()
                ?: IllegalStateException("Không tạo được giọng đọc")
        )
    }

    private fun synthesizeViaGoogleTts(text: String, outputFile: File): File {
        val chunks = splitTtsChunks(text, maxChars = 175)
        val combined = ByteArrayOutputStream()
        for (chunk in chunks) {
            val encoded = URLEncoder.encode(chunk, "UTF-8")
            val url = "https://translate.google.com/translate_tts?ie=UTF-8&tl=vi&client=tw-ob&ttsspeed=1&q=$encoded"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .header("Referer", "https://translate.google.com/")
                .get()
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    throw IllegalStateException("Google TTS HTTP ${res.code}")
                }
                val bytes = res.body?.bytes() ?: ByteArray(0)
                if (bytes.isEmpty()) throw IllegalStateException("Google TTS trả về rỗng")
                combined.write(bytes)
            }
        }
        val finalBytes = combined.toByteArray()
        if (finalBytes.size <= 128) throw IllegalStateException("Google TTS audio quá ngắn")
        outputFile.writeBytes(finalBytes)
        return outputFile
    }

    private suspend fun synthesizeViaEdgeWebSocket(
        text: String,
        voice: DubVoice,
        speedMultiplier: Float,
        outputFile: File
    ): File = suspendCancellableCoroutine { cont ->
        val connId = UUID.randomUUID().toString().replace("-", "")
        val secMsGec = computeSecMsGec(System.currentTimeMillis() / 1000L)
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&Sec-MS-GEC=$secMsGec" +
            "&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION" +
            "&ConnectionId=$connId"

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", EDGE_USER_AGENT)
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .build()

        val audioStream = ByteArrayOutputStream()
        var completed = false

        val ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val configMsg = "X-Timestamp:${System.currentTimeMillis()}\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                webSocket.send(configMsg)

                val requestId = UUID.randomUUID().toString().replace("-", "")
                val ssml = buildSsml(text = text, voiceName = voice.edgeVoiceName, speedMultiplier = speedMultiplier)
                val ssmlMsg = "X-RequestId:$requestId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${System.currentTimeMillis()}\r\n" +
                    "Path:ssml\r\n\r\n$ssml"
                webSocket.send(ssmlMsg)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val raw = bytes.toByteArray()
                if (raw.size < 2) return
                val headerLen = ByteBuffer.wrap(raw, 0, 2).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF
                val payloadOffset = 2 + headerLen
                if (payloadOffset < raw.size) {
                    val headerText = String(raw, 2, headerLen.coerceAtMost(raw.size - 2), Charsets.UTF_8)
                    if (headerText.contains("Path:audio")) {
                        audioStream.write(raw, payloadOffset, raw.size - payloadOffset)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, textMsg: String) {
                if (textMsg.contains("Path:turn.end") && !completed) {
                    completed = true
                    runCatching {
                        outputFile.writeBytes(audioStream.toByteArray())
                    }.onSuccess {
                        webSocket.close(1000, "done")
                        if (cont.isActive) cont.resume(outputFile)
                    }.onFailure { err ->
                        webSocket.close(1001, "io_error")
                        if (cont.isActive) cont.resumeWithException(err)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!completed && cont.isActive) {
                    completed = true
                    cont.resumeWithException(t)
                }
            }
        })

        cont.invokeOnCancellation {
            ws.cancel()
        }
    }

    private suspend fun synthesizeViaAndroidTts(
        text: String,
        speedMultiplier: Float,
        outputFile: File
    ): File = suspendCancellableCoroutine { cont ->
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context.applicationContext) { status ->
            val tts = engine ?: return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                tts.shutdown()
                if (cont.isActive) cont.resumeWithException(IllegalStateException("Android TTS init failed"))
                return@TextToSpeech
            }
            tts.language = Locale("vi", "VN")
            tts.setSpeechRate(speedMultiplier.coerceIn(0.8f, 1.8f))
            val utteranceId = UUID.randomUUID().toString()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) {
                    tts.shutdown()
                    if (cont.isActive) cont.resume(outputFile)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    tts.shutdown()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Android TTS error"))
                }
            })
            val params = Bundle()
            tts.synthesizeToFile(text, params, outputFile, utteranceId)
        }

        cont.invokeOnCancellation {
            runCatching { engine?.shutdown() }
        }
    }

    companion object {
        const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val SEC_MS_GEC_VERSION = "1-130.0.2849.68"
        private const val EDGE_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0"

        fun formatProsodyRate(speedMultiplier: Float): String {
            val pct = ((speedMultiplier.coerceIn(0.75f, 1.75f) - 1f) * 100f).roundToInt()
            return if (pct >= 0) "+$pct%" else "$pct%"
        }

        fun splitTtsChunks(raw: String, maxChars: Int = 175): List<String> {
            val clean = raw.replace(Regex("\\s+"), " ").trim()
            if (clean.isBlank()) return emptyList()
            if (clean.length <= maxChars) return listOf(clean)
            val chunks = mutableListOf<String>()
            var remaining = clean
            while (remaining.length > maxChars) {
                val window = remaining.substring(0, maxChars)
                val splitAt = listOf('.', '!', '?', ',', ';', ' ')
                    .mapNotNull { ch -> window.lastIndexOf(ch).takeIf { it > maxChars / 3 } }
                    .maxOrNull() ?: maxChars
                val head = remaining.substring(0, splitAt).trim()
                if (head.isNotEmpty()) chunks += head
                remaining = remaining.substring(splitAt).trimStart(',', ';', '.', ' ')
            }
            if (remaining.isNotEmpty()) chunks += remaining
            return chunks
        }

        fun escapeXml(raw: String): String = raw
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

        fun buildSsml(text: String, voiceName: String, speedMultiplier: Float): String {
            val rate = formatProsodyRate(speedMultiplier)
            val escaped = escapeXml(text.trim())
            return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='vi-VN'>" +
                "<voice name='$voiceName'><prosody rate='$rate' pitch='+0Hz'>$escaped</prosody></voice></speak>"
        }

        /**
         * Computes Edge Read Aloud's 5-minute quantized Windows FileTime SHA-256 token.
         */
        fun computeSecMsGec(unixSeconds: Long): String {
            val winEpochOffsetSec = 11_644_473_600L
            val winSeconds = unixSeconds + winEpochOffsetSec
            val rounded = winSeconds - (winSeconds % 300L)
            val ticks = rounded * 10_000_000L
            val input = "${ticks}$TRUSTED_CLIENT_TOKEN"
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
            return digest.joinToString("") { "%02X".format(it) }
        }
    }
}
