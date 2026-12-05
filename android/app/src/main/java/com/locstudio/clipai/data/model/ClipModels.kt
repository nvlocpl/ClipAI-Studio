package com.locstudio.clipai.data.model

enum class AppTab(val label: String) {
    SLICER("Cắt Shorts"),
    DUBBING("Lồng tiếng")
}

enum class ReframeMode(val label: String) {
    AUTO_FACE_TRACK("Bám mặt 9:16"),
    SPLIT_TWO_SPEAKERS("Chia đôi 2 người"),
    AMBIENT_BLUR("Nền mờ 9:16")
}

enum class DubVoice(
    val label: String,
    val edgeVoiceName: String,
    val description: String
) {
    NAM_MINH("Nam Minh", "vi-VN-NamMinhNeural", "Giọng nam trầm ấm"),
    HOAI_MY("Hoài My", "vi-VN-HoaiMyNeural", "Giọng nữ tự nhiên")
}

enum class SubtitleStyle(val label: String) {
    CAPCUT_YELLOW("CapCut Vàng"),
    PILL_DARK("Nền Tối"),
    CLEAN_WHITE("Trắng Sạch")
}

data class HeatmapMarker(
    val startMs: Long,
    val durationMs: Long,
    val intensity: Float
)

data class CaptionSegment(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val originalText: String,
    val translatedText: String = ""
) {
    val activeText: String
        get() = translatedText.ifBlank { originalText }
}

data class ClipSuggestion(
    val id: String,
    val titleHook: String,
    val startMs: Long,
    val endMs: Long,
    val score: Int,
    val reason: String,
    val suggestedReframe: ReframeMode,
    val captions: List<CaptionSegment>
) {
    val durationSec: Int
        get() = ((endMs - startMs).coerceAtLeast(1000L) / 1000L).toInt()
}

data class FaceTrackKeyFrame(
    val timeMs: Long,
    val centerXFraction: Float,
    val speakerCount: Int
)

data class StudioSettings(
    val defaultVoice: DubVoice = DubVoice.NAM_MINH,
    val voiceSpeed: Float = 1.15f,
    val bgmDuckPercent: Int = 25,
    val subtitleStyle: SubtitleStyle = SubtitleStyle.CAPCUT_YELLOW,
    val watermarkText: String = "@LocShorts",
    val topHeadlineEnabled: Boolean = true,
    val showSafeGuide: Boolean = false,
    val preferCasSharpen: Boolean = true,
    val geminiFreeKey: String = "",
    val groqFreeKey: String = ""
)

data class RenderSummary(
    val outputPath: String,
    val shareUriString: String,
    val titleCaption: String,
    val hashtags: String,
    val width: Int,
    val height: Int,
    val fileSizeBytes: Long,
    val durationSec: Int,
    val savedToDevice: Boolean = false
)
