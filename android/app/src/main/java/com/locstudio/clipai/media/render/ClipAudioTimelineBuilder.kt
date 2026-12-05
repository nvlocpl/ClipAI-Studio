package com.locstudio.clipai.media.render

import java.io.File

data class DubAudioSlot(
    val startMs: Long,
    val audioFile: File,
    val durationMs: Long
)

data class SequentialAudioItem(
    val gapBeforeMs: Long,
    val audioFile: File?,
    val clipDurationMs: Long
)

/**
 * Pure timeline scheduler placing voiceover clips sequentially onto a Media3 audio track using
 * leading silence gaps without overlapping consecutive spoken lines.
 */
object ClipAudioTimelineBuilder {

    fun buildSequentialAudioTrack(slots: List<DubAudioSlot>): List<SequentialAudioItem> {
        if (slots.isEmpty()) return emptyList()
        val sorted = slots.sortedBy { it.startMs }
        val result = mutableListOf<SequentialAudioItem>()
        var cursorMs = 0L

        for (slot in sorted) {
            val desiredStart = slot.startMs.coerceAtLeast(0L)
            val gap = (desiredStart - cursorMs).coerceAtLeast(0L)
            val safeDur = slot.durationMs.coerceAtLeast(300L)
            result += SequentialAudioItem(
                gapBeforeMs = gap,
                audioFile = slot.audioFile,
                clipDurationMs = safeDur
            )
            cursorMs += gap + safeDur
        }
        return result
    }
}
