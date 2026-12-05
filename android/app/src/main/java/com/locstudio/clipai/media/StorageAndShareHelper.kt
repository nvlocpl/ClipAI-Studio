package com.locstudio.clipai.media

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

data class VideoMetrics(
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val bitrateBps: Int,
    val frameRate: Float
)

enum class ExportTarget(val label: String) {
    YOUTUBE_SHORTS("YouTube Shorts"),
    TIKTOK("TikTok"),
    SYSTEM_SHARE("Chia sẻ khác")
}

object StorageAndShareHelper {

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun getShareUri(context: Context, file: File): Uri {
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    fun getExportsDir(context: Context): File = File(context.cacheDir, "exports").apply { mkdirs() }

    fun getDubTempDir(context: Context): File = File(context.cacheDir, "dub_tts").apply { mkdirs() }

    fun copyContentUriToCache(context: Context, sourceUri: Uri, targetName: String): File {
        val dir = File(context.cacheDir, "downloads").apply {
            mkdirs()
            listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
        }
        val dest = File(dir, targetName)
        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: throw IllegalStateException("Không đọc được file video đã chọn")
        return dest
    }

    fun downloadRemoteMp4ToCache(
        context: Context,
        url: String,
        targetName: String,
        userAgent: String = "com.google.android.youtube/20.10.38 (Linux; U; Android 14; en_US) gzip",
        onProgress: (Int) -> Unit
    ): File {
        val dir = File(context.cacheDir, "downloads").apply {
            mkdirs()
            listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
        }
        val dest = File(dir, targetName)
        downloadUrlToFile(url, dest, userAgent, onProgress)
        return dest
    }

    fun downloadAndMuxHdMp4ToCache(
        context: Context,
        videoUrl: String,
        audioUrl: String,
        targetName: String,
        userAgent: String = "com.google.android.youtube/20.10.38 (Linux; U; Android 14; en_US) gzip",
        onProgress: (Int) -> Unit
    ): File {
        val dir = File(context.cacheDir, "downloads").apply {
            mkdirs()
            listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
        }
        val vTmp = File(dir, "tmp_${System.currentTimeMillis()}_v.mp4")
        val aTmp = File(dir, "tmp_${System.currentTimeMillis()}_a.m4a")
        val dest = File(dir, targetName)
        try {
            downloadUrlToFile(videoUrl, vTmp, userAgent) { pct -> onProgress((pct * 0.55f).toInt()) }
            downloadUrlToFile(audioUrl, aTmp, userAgent) { pct -> onProgress(55 + (pct * 0.30f).toInt()) }
            onProgress(88)
            muxVideoAndAudioToMp4(vTmp, aTmp, dest)
            onProgress(100)
            return dest
        } finally {
            vTmp.delete()
            aTmp.delete()
        }
    }

    private fun downloadUrlToFile(
        url: String,
        dest: File,
        userAgent: String,
        onProgress: (Int) -> Unit
    ) {
        val uas = listOf(
            userAgent,
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
        ).distinct()
        var lastError = "Tải video thất bại"
        for (ua in uas) {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", ua)
                .get()
                .build()
            val ok = downloadClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    lastError = "Tải video thất bại (HTTP ${res.code})"
                    return@use false
                }
                val body = res.body ?: throw IllegalStateException("Không có dữ liệu video")
                val total = body.contentLength()
                var loaded = 0L
                val buf = ByteArray(64 * 1024)
                body.byteStream().use { input ->
                    FileOutputStream(dest).use { output ->
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                            loaded += read
                            if (total > 0L) {
                                onProgress(((loaded * 100L) / total).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                }
                true
            }
            if (ok && dest.exists() && dest.length() > 1024L) {
                onProgress(100)
                return
            }
        }
        throw IllegalStateException(lastError)
    }

    private fun muxVideoAndAudioToMp4(videoFile: File, audioFile: File, outFile: File) {
        if (outFile.exists()) outFile.delete()
        val videoExt = MediaExtractor()
        val audioExt = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            videoExt.setDataSource(videoFile.absolutePath)
            var vTrack = -1
            var vFmt: MediaFormat? = null
            for (i in 0 until videoExt.trackCount) {
                val fmt = videoExt.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    vTrack = i
                    vFmt = fmt
                    break
                }
            }
            require(vTrack >= 0 && vFmt != null) { "Không tìm thấy track video" }
            videoExt.selectTrack(vTrack)

            audioExt.setDataSource(audioFile.absolutePath)
            var aTrack = -1
            var aFmt: MediaFormat? = null
            for (i in 0 until audioExt.trackCount) {
                val fmt = audioExt.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/mp4") || mime.startsWith("audio/aac") || mime == "audio/mpeg") {
                    aTrack = i
                    aFmt = fmt
                    break
                }
            }
            require(aTrack >= 0 && aFmt != null) { "Track audio không hỗ trợ mux MP4" }
            audioExt.selectTrack(aTrack)

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outV = muxer.addTrack(vFmt)
            val outA = muxer.addTrack(aFmt)
            muxer.start()

            val maxV = runCatching { vFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(1024 * 1024)
            val maxA = runCatching { aFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }.getOrDefault(256 * 1024)
            val buf = ByteBuffer.allocateDirect(maxOf(maxV, maxA, 1024 * 1024))
            val info = MediaCodec.BufferInfo()

            fun copyTrack(ext: MediaExtractor, targetTrack: Int) {
                while (true) {
                    buf.clear()
                    val size = ext.readSampleData(buf, 0)
                    if (size < 0) break
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = ext.sampleTime.coerceAtLeast(0L)
                    @Suppress("DEPRECATION")
                    info.flags = ext.sampleFlags
                    muxer.writeSampleData(targetTrack, buf, info)
                    ext.advance()
                }
            }

            copyTrack(videoExt, outV)
            copyTrack(audioExt, outA)
        } finally {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { videoExt.release() }
            runCatching { audioExt.release() }
        }
    }

    fun inspectVideoMetrics(file: File): VideoMetrics {
        val retriever = MediaMetadataRetriever()
        var w = 1080
        var h = 1920
        var dur = 0L
        try {
            retriever.setDataSource(file.absolutePath)
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1080
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1920
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) {
                w = rawH
                h = rawW
            } else {
                w = rawW
                h = rawH
            }
            dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
        } finally {
            runCatching { retriever.release() }
        }

        val extractor = MediaExtractor()
        var bitrate = 0
        var fps = 30f
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        bitrate = runCatching { fmt.getInteger(MediaFormat.KEY_BIT_RATE) }.getOrDefault(0)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        fps = runCatching { fmt.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
                            ?: runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrNull()
                            ?: 30f
                    }
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { extractor.release() }
        }

        if (bitrate <= 0 && dur > 0L && file.length() > 0L) {
            bitrate = ((file.length() * 8_000L) / dur).coerceIn(0L, 40_000_000L).toInt()
        }
        return VideoMetrics(w, h, dur, bitrate, fps.coerceIn(15f, 120f))
    }

    fun saveVideoToPublicDownloads(context: Context, sourceFile: File): Boolean {
        if (!sourceFile.exists()) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, sourceFile.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ClipAI")
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { it.copyTo(out) }
                } ?: return false
                true
            } else {
                @Suppress("DEPRECATION")
                val pubDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ClipAI")
                pubDir.mkdirs()
                sourceFile.copyTo(File(pubDir, sourceFile.name), overwrite = true)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun copyToClipboard(context: Context, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("ClipAI Caption", text))
    }

    fun shareVideoToTarget(
        context: Context,
        videoUri: Uri,
        captionText: String,
        target: ExportTarget
    ): String {
        copyToClipboard(context, captionText)
        val baseIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, videoUri)
            putExtra(Intent.EXTRA_TEXT, captionText)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val candidates = when (target) {
            ExportTarget.YOUTUBE_SHORTS -> listOf("com.google.android.youtube")
            ExportTarget.TIKTOK -> listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically")
            ExportTarget.SYSTEM_SHARE -> emptyList()
        }

        for (pkg in candidates) {
            val targeted = Intent(baseIntent).setPackage(pkg)
            if (targeted.resolveActivity(context.packageManager) != null) {
                context.startActivity(targeted)
                return "Đã mở ${target.label} & copy tiêu đề!"
            }
        }

        val chooser = Intent.createChooser(baseIntent, "Đăng video lên ${target.label}").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(chooser)
            "Đã copy tiêu đề — chọn ứng dụng để đăng!"
        }.getOrElse { "Không mở được trình chia sẻ: ${it.message}" }
    }
}
