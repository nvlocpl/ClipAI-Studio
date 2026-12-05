package com.locstudio.clipai.media.render

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.CanvasOverlay
import com.locstudio.clipai.data.model.CaptionSegment
import com.locstudio.clipai.data.model.SubtitleStyle
import kotlin.math.floor

data class ActiveWordChunk(
    val words: List<String>,
    val highlightedIndex: Int
)

/**
 * Renders animated word-by-word kinetic subtitles, viral top hook headline, and brand watermark
 * directly over 1080x1920 frames synced strictly to `presentationTimeUs`.
 */
@OptIn(UnstableApi::class)
class DynamicSubtitleOverlay(
    private val captions: List<CaptionSegment>,
    private val style: SubtitleStyle,
    private val headlineText: String,
    private val watermarkText: String
) : CanvasOverlay(true) {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 10f
        strokeJoin = Paint.Join.ROUND
        textSize = 54f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        textSize = 54f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 15, 23, 42)
        style = Paint.Style.FILL
    }

    private val headlineFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FEF08A")
        style = Paint.Style.FILL
        textSize = 48f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val headlineStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 9f
        strokeJoin = Paint.Join.ROUND
        textSize = 48f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val brandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 255, 255)
        textSize = 34f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        val timeMs = presentationTimeUs / 1000L

        if (watermarkText.isNotBlank()) {
            val tagX = w * 0.06f
            val tagY = h * 0.065f
            canvas.drawText(watermarkText.trim(), tagX + 2f, tagY + 2f, strokePaint.apply { textSize = 34f; strokeWidth = 6f })
            canvas.drawText(watermarkText.trim(), tagX, tagY, brandPaint)
        }

        if (headlineText.isNotBlank()) {
            drawTopHeadline(canvas, headlineText, w, h)
        }

        val chunk = resolveActiveWordChunk(captions, timeMs) ?: return
        drawKineticWords(canvas, chunk, w, h)
    }

    private fun drawTopHeadline(canvas: Canvas, text: String, w: Float, h: Float) {
        val lines = wrapShortLines(text.uppercase(), maxCharsPerLine = 24).take(2)
        var y = h * 0.12f
        for (line in lines) {
            canvas.drawText(line, w / 2f, y, headlineStroke)
            canvas.drawText(line, w / 2f, y, headlineFill)
            y += 58f
        }
    }

    private fun drawKineticWords(canvas: Canvas, chunk: ActiveWordChunk, w: Float, h: Float) {
        strokePaint.textSize = 56f
        strokePaint.strokeWidth = 10f
        fillPaint.textSize = 56f

        val spaceW = fillPaint.measureText(" ")
        val wordWidths = chunk.words.map { fillPaint.measureText(it) }
        val totalW = wordWidths.sum() + spaceW * (chunk.words.size - 1).coerceAtLeast(0)
        var curX = (w - totalW) / 2f
        val baselineY = h * 0.78f

        if (style == SubtitleStyle.PILL_DARK) {
            val padX = 28f
            val padTop = 58f
            val padBottom = 24f
            val rect = RectF(curX - padX, baselineY - padTop, curX + totalW + padX, baselineY + padBottom)
            canvas.drawRoundRect(rect, 22f, 22f, pillPaint)
        }

        chunk.words.forEachIndexed { idx, word ->
            val isHighlighted = idx == chunk.highlightedIndex
            val activeColor = when (style) {
                SubtitleStyle.CAPCUT_YELLOW, SubtitleStyle.PILL_DARK ->
                    if (isHighlighted) Color.parseColor("#FFE600") else Color.WHITE
                SubtitleStyle.CLEAN_WHITE -> Color.WHITE
            }
            fillPaint.color = activeColor
            if (style != SubtitleStyle.PILL_DARK) {
                canvas.drawText(word, curX, baselineY, strokePaint)
            }
            canvas.drawText(word, curX, baselineY, fillPaint)
            curX += wordWidths[idx] + spaceW
        }
    }

    companion object {
        fun wrapShortLines(text: String, maxCharsPerLine: Int): List<String> {
            val words = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (words.isEmpty()) return emptyList()
            val lines = mutableListOf<String>()
            val current = StringBuilder()
            for (word in words) {
                if (current.isEmpty()) {
                    current.append(word)
                } else if (current.length + 1 + word.length <= maxCharsPerLine) {
                    current.append(' ').append(word)
                } else {
                    lines += current.toString()
                    current.clear().append(word)
                }
            }
            if (current.isNotEmpty()) lines += current.toString()
            return lines
        }

        /**
         * Resolves up to 4 words centered on the current `timeMs` inside `captions` plus the active
         * word index inside that 4-word chunk.
         */
        fun resolveActiveWordChunk(
            captions: List<CaptionSegment>,
            timeMs: Long,
            wordsPerChunk: Int = 4
        ): ActiveWordChunk? {
            val seg = captions.firstOrNull { timeMs in it.startMs..it.endMs } ?: return null
            val allWords = seg.activeText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (allWords.isEmpty()) return null

            val span = (seg.endMs - seg.startMs).coerceAtLeast(100L).toFloat()
            val progress = ((timeMs - seg.startMs).toFloat() / span).coerceIn(0f, 0.9999f)
            val globalWordIdx = floor(progress * allWords.size).toInt().coerceIn(0, allWords.lastIndex)
            val chunkStart = (globalWordIdx / wordsPerChunk) * wordsPerChunk
            val chunkEnd = (chunkStart + wordsPerChunk).coerceAtMost(allWords.size)

            return ActiveWordChunk(
                words = allWords.subList(chunkStart, chunkEnd),
                highlightedIndex = globalWordIdx - chunkStart
            )
        }
    }
}
