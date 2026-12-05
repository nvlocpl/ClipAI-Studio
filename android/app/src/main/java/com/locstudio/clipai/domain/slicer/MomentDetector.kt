package com.locstudio.clipai.domain.slicer

import com.locstudio.clipai.data.model.CaptionSegment
import com.locstudio.clipai.data.model.ClipSuggestion
import com.locstudio.clipai.data.model.HeatmapMarker
import com.locstudio.clipai.data.model.ReframeMode
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure Kotlin viral-clip detector combining YouTube "Most Replayed" heatmap peaks with caption
 * hook heuristics and sentence-boundary snapping (25s..58s targets).
 */
object MomentDetector {

    private const val TARGET_CLIP_DURATION_MS = 44_000L
    private const val MIN_CLIP_DURATION_MS = 22_000L
    private const val MAX_CLIP_DURATION_MS = 58_000L
    private const val MIN_PEAK_SEPARATION_MS = 45_000L

    private val HOOK_KEYWORDS = listOf(
        "sai lầm", "bí mật", "tại sao", "không ngờ", "cách", "đừng", "sự thật", "mẹo",
        "secret", "mistake", "why", "never", "stop", "truth", "hack", "how to", "?", "!"
    )

    fun detectViralMoments(
        durationMs: Long,
        heatmap: List<HeatmapMarker>,
        captions: List<CaptionSegment>,
        fallbackTitle: String = "Khoảnh khắc nổi bật",
        maxClips: Int = 5
    ): List<ClipSuggestion> {
        val safeDuration = durationMs.coerceAtLeast(
            captions.maxOfOrNull { it.endMs } ?: TARGET_CLIP_DURATION_MS
        )

        if (safeDuration <= MAX_CLIP_DURATION_MS) {
            val endMs = safeDuration.coerceAtLeast(5_000L)
            return listOf(
                buildSuggestion(
                    index = 0,
                    startMs = 0L,
                    endMs = endMs,
                    score = 92,
                    reason = "Video gọn sẵn chuẩn Shorts (< 60s)",
                    captions = captions,
                    fallbackTitle = fallbackTitle
                )
            )
        }

        val candidates = mutableListOf<Triple<Long, Int, String>>()

        // 1. Primary signal: YouTube Most Replayed Heatmap local peaks
        if (heatmap.isNotEmpty()) {
            val sortedPeaks = heatmap.sortedByDescending { it.intensity }
            for (marker in sortedPeaks) {
                val center = marker.startMs + (marker.durationMs / 2L)
                if (candidates.none { abs(it.first - center) < MIN_PEAK_SEPARATION_MS }) {
                    val baseScore = (70 + (marker.intensity * 28f)).roundToInt().coerceIn(72, 99)
                    val pct = (marker.intensity * 100f).roundToInt().coerceIn(1, 100)
                    candidates += Triple(center, baseScore, "Đỉnh Heatmap YouTube ($pct% tua lại)")
                }
                if (candidates.size >= maxClips) break
            }
        }

        // 2. Secondary signal: Hook keywords in transcript or evenly distributed smart windows
        if (candidates.size < maxClips && captions.isNotEmpty()) {
            val hookScored = captions.mapNotNull { seg ->
                val lower = seg.originalText.lowercase()
                val hits = HOOK_KEYWORDS.count { lower.contains(it) }
                if (hits > 0) {
                    val center = (seg.startMs + TARGET_CLIP_DURATION_MS / 3L).coerceAtMost(safeDuration - MIN_CLIP_DURATION_MS / 2L)
                    Triple(center, (78 + hits * 6).coerceAtMost(95), "Câu mở đầu thu hút (Hook)")
                } else {
                    null
                }
            }.sortedByDescending { it.second }

            for (cand in hookScored) {
                if (candidates.none { abs(it.first - cand.first) < MIN_PEAK_SEPARATION_MS }) {
                    candidates += cand
                }
                if (candidates.size >= maxClips) break
            }
        }

        // 3. Fallback uniform sampling if video has neither heatmap nor captions (e.g. raw local MP4)
        if (candidates.isEmpty()) {
            val fractions = listOf(0.14f, 0.38f, 0.62f, 0.84f).take(maxClips)
            fractions.forEachIndexed { idx, frac ->
                val center = (safeDuration * frac).toLong()
                val score = (88 - idx * 4).coerceAtLeast(74)
                candidates += Triple(center, score, "Đoạn cao trào phân bố tự động")
            }
        }

        return candidates.take(maxClips).mapIndexed { idx, (centerMs, score, reason) ->
            val rawStart = (centerMs - TARGET_CLIP_DURATION_MS / 2L).coerceAtLeast(0L)
            val rawEnd = (rawStart + TARGET_CLIP_DURATION_MS).coerceAtMost(safeDuration)
            val (snappedStart, snappedEnd) = snapToSentenceBoundaries(
                rawStart = rawStart,
                rawEnd = rawEnd,
                durationMs = safeDuration,
                captions = captions
            )
            buildSuggestion(
                index = idx,
                startMs = snappedStart,
                endMs = snappedEnd,
                score = score,
                reason = reason,
                captions = captions,
                fallbackTitle = fallbackTitle
            )
        }.sortedByDescending { it.score }
    }

    private fun snapToSentenceBoundaries(
        rawStart: Long,
        rawEnd: Long,
        durationMs: Long,
        captions: List<CaptionSegment>
    ): Pair<Long, Long> {
        if (captions.isEmpty()) {
            val end = rawEnd.coerceAtMost(durationMs)
            val start = rawStart.coerceAtMost((end - MIN_CLIP_DURATION_MS).coerceAtLeast(0L))
            return start to end
        }

        val nearestStart = captions
            .minByOrNull { abs(it.startMs - rawStart) }
            ?.takeIf { abs(it.startMs - rawStart) <= 6_000L }
            ?.startMs ?: rawStart

        val targetMaxEnd = (nearestStart + MAX_CLIP_DURATION_MS).coerceAtMost(durationMs)
        val targetMinEnd = (nearestStart + MIN_CLIP_DURATION_MS).coerceAtMost(durationMs)

        val snappedEnd = captions
            .filter { it.endMs in targetMinEnd..targetMaxEnd }
            .minByOrNull { abs(it.endMs - rawEnd) }
            ?.endMs ?: rawEnd.coerceIn(targetMinEnd, targetMaxEnd)

        return nearestStart to snappedEnd.coerceAtLeast((nearestStart + 5_000L).coerceAtMost(durationMs))
    }

    private fun buildSuggestion(
        index: Int,
        startMs: Long,
        endMs: Long,
        score: Int,
        reason: String,
        captions: List<CaptionSegment>,
        fallbackTitle: String
    ): ClipSuggestion {
        val sliceCaptions = captions
            .filter { it.endMs > startMs && it.startMs < endMs }
            .map { seg ->
                seg.copy(
                    startMs = (seg.startMs - startMs).coerceAtLeast(0L),
                    endMs = (seg.endMs - startMs).coerceAtLeast(400L)
                )
            }

        val openerText = sliceCaptions.firstOrNull { it.activeText.length >= 10 }?.activeText
            ?.take(62)
            ?.trimEnd('.', ',', ';')
            ?: fallbackTitle

        val suggestedReframe = if (index % 2 == 0) ReframeMode.AUTO_FACE_TRACK else ReframeMode.SPLIT_TWO_SPEAKERS
        return ClipSuggestion(
            id = "clip_${index + 1}_${startMs}",
            titleHook = openerText,
            startMs = startMs,
            endMs = endMs,
            score = score,
            reason = reason,
            suggestedReframe = suggestedReframe,
            captions = sliceCaptions
        )
    }
}
