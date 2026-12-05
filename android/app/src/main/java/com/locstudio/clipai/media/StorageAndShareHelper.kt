package com.locstudio.clipai.media

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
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
        onProgress: (Int) -> Unit
    ): File {
        val dir = File(context.cacheDir, "downloads").apply {
            mkdirs()
            listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
        }
        val dest = File(dir, targetName)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0.0.0 Mobile Safari/537.36")
            .get()
            .build()

        downloadClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("Tải video thất bại (HTTP ${res.code})")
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
        }
        onProgress(100)
        return dest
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
