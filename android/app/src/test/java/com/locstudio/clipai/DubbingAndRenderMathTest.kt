package com.locstudio.clipai

import com.locstudio.clipai.data.dubbing.EdgeTtsClient
import com.locstudio.clipai.data.dubbing.FreeTranslator
import com.locstudio.clipai.data.model.CaptionSegment
import com.locstudio.clipai.data.model.FaceTrackKeyFrame
import com.locstudio.clipai.media.render.ClipAudioTimelineBuilder
import com.locstudio.clipai.media.render.DubAudioSlot
import com.locstudio.clipai.media.render.DynamicSubtitleOverlay
import com.locstudio.clipai.media.render.StudioShaderMath
import com.locstudio.clipai.media.tracking.FaceTrackPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DubbingAndRenderMathTest {

    @Test
    fun `EdgeTtsClient formats SSML, escapes XML, and builds deterministic 64-char SHA256 token`() {
        assertEquals("+15%", EdgeTtsClient.formatProsodyRate(1.15f))
        assertEquals("-10%", EdgeTtsClient.formatProsodyRate(0.90f))

        val ssml = EdgeTtsClient.buildSsml("Mẹo & 'nhanh' <VIP>", "vi-VN-NamMinhNeural", 1.15f)
        assertTrue(ssml.contains("Mẹo &amp; &apos;nhanh&apos; &lt;VIP&gt;"))
        assertTrue(ssml.contains("rate='+15%'"))

        val tokenA = EdgeTtsClient.computeSecMsGec(1_700_000_110L)
        val tokenB = EdgeTtsClient.computeSecMsGec(1_700_000_250L)
        val tokenNextWindow = EdgeTtsClient.computeSecMsGec(1_700_000_450L)
        assertEquals(64, tokenA.length)
        assertEquals(tokenA, tokenB) // quantized within [1700000100..1700000400)
        assertTrue(tokenA != tokenNextWindow)
    }

    @Test
    fun `FreeTranslator parses batched Google response and Whisper verbose segments`() {
        val googleRaw = """[[["Xin chào ### ", "Hello ### ", null, null],["Cảm ơn", "Thank you", null, null]]]"""
        assertEquals("Xin chào ### Cảm ơn", FreeTranslator.parseGoogleTranslateResponse(googleRaw))

        val whisperRaw = """{"segments":[{"start":0.0,"end":2.4,"text":" First line "},{"start":2.8,"end":5.1,"text":" Second "}]}"""
        val segs = FreeTranslator.parseWhisperSegments(whisperRaw)
        assertEquals(2, segs.size)
        assertEquals(0L, segs[0].startMs)
        assertEquals(2400L, segs[0].endMs)
        assertEquals("First line", segs[0].originalText)
    }

    @Test
    fun `FaceTrackPlanner smooths jitter, clamps bounds, and interpolates centerX`() {
        val halfSpan = FaceTrackPlanner.computeNineSixteenHalfSpan(1920, 1080)
        assertEquals(0.1582f, halfSpan, 0.01f)

        val raw = listOf(
            FaceTrackKeyFrame(0L, 0.02f, 1),     // too far left -> should clamp to >= halfSpan
            FaceTrackKeyFrame(500L, 0.03f, 1),   // inside deadzone
            FaceTrackKeyFrame(1000L, 0.85f, 1)   // smooth step right
        )
        val smoothed = FaceTrackPlanner.smoothCenterTrack(raw, halfSpan)
        assertTrue(smoothed[0].centerXFraction >= halfSpan - 0.001f)
        assertTrue(smoothed[2].centerXFraction > smoothed[0].centerXFraction)
        assertTrue(smoothed[2].centerXFraction < 0.85f) // EMA dampened jump

        val mid = FaceTrackPlanner.interpolateCenterX(smoothed, 750L)
        assertTrue(mid in smoothed[1].centerXFraction..smoothed[2].centerXFraction)
    }

    @Test
    fun `StudioShaderMath and DynamicSubtitleOverlay compute exact 9_16 pan, split, bitrate and active word`() {
        val bitrate = StudioShaderMath.computeTargetBitrateBps(4_000_000, 30f)
        assertEquals(24_000_000, bitrate)

        val panMatrix = StudioShaderMath.computeDynamicPanCropRect(1920, 1080, 1080, 1920, centerX = 0.75f)
        val expectedCropW = (1080f / 1920f) / (1920f / 1080f)
        assertEquals(expectedCropW, panMatrix[0], 0.001f)
        assertTrue(panMatrix[12] > 0.4f) // offset shifted right

        val splitLeft = StudioShaderMath.computeSplitHalfCropMatrix(1920, 1080, 1080, 960, focusX = 0.25f)
        assertTrue(splitLeft[0] in 0.45f..0.50f)
        assertTrue(splitLeft[5] < 0.85f)

        val caps = listOf(CaptionSegment("s0", 0L, 4000L, "", "Một hai ba bốn năm sáu"))
        val chunk = DynamicSubtitleOverlay.resolveActiveWordChunk(caps, 3000L, wordsPerChunk = 4)
        assertNotNull(chunk)
        assertEquals(listOf("năm", "sáu"), chunk!!.words)
        assertEquals(0, chunk.highlightedIndex)
    }

    @Test
    fun `ClipAudioTimelineBuilder schedules sequential voice gaps without overlap`() {
        val slots = listOf(
            DubAudioSlot(startMs = 1000L, audioFile = File("a.mp3"), durationMs = 2000L),
            DubAudioSlot(startMs = 5000L, audioFile = File("b.mp3"), durationMs = 1500L),
            DubAudioSlot(startMs = 5500L, audioFile = File("c.mp3"), durationMs = 1000L) // earlier overlap clamped to 0 gap
        )
        val plan = ClipAudioTimelineBuilder.buildSequentialAudioTrack(slots)
        assertEquals(3, plan.size)
        assertEquals(1000L, plan[0].gapBeforeMs)
        assertEquals(2000L, plan[1].gapBeforeMs) // 5000 - (1000 + 2000)
        assertEquals(0L, plan[2].gapBeforeMs)    // cursor already at 6500 >= 5500
    }

    @Test
    fun `EdgeTtsClient splitTtsChunks breaks long Vietnamese narration neatly within limit`() {
        val longText = "Đây là một đoạn thuyết minh rất dài về cách tối ưu hóa video ngắn trên YouTube Shorts và TikTok, giúp tăng tỷ lệ giữ chân người xem ngay trong ba giây đầu tiên cực kỳ hiệu quả."
        val chunks = EdgeTtsClient.splitTtsChunks(longText, maxChars = 100)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.length <= 100 && it.isNotBlank() })
    }
}
