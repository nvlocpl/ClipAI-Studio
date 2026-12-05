package com.locstudio.clipai

import com.locstudio.clipai.data.model.CaptionSegment
import com.locstudio.clipai.data.model.HeatmapMarker
import com.locstudio.clipai.data.youtube.YouTubeAnalyzer
import com.locstudio.clipai.domain.slicer.MomentDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class YouTubeAndSlicerTest {

    @Test
    fun `extractYouTubeVideoId parses watch, short, live, and youtu_be urls`() {
        assertEquals("dQw4w9WgXcQ", YouTubeAnalyzer.extractYouTubeVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeAnalyzer.extractYouTubeVideoId("https://youtu.be/dQw4w9WgXcQ?t=42"))
        assertEquals("dQw4w9WgXcQ", YouTubeAnalyzer.extractYouTubeVideoId("https://youtube.com/shorts/dQw4w9WgXcQ?feature=share"))
        assertEquals("dQw4w9WgXcQ", YouTubeAnalyzer.extractYouTubeVideoId("https://youtube.com/live/dQw4w9WgXcQ"))
        assertNull(YouTubeAnalyzer.extractYouTubeVideoId("https://tiktok.com/@user/video/123"))
    }

    @Test
    fun `parseHeatmapFromHtml extracts Most Replayed intensity curve cleanly`() {
        val sampleHtml = """
            {"markers":[{"startMillis":"0","durationMillis":"10000","intensityScoreNormalized":0.25},
            {"startMillis":"60000","durationMillis":"10000","intensityScoreNormalized":0.95},
            {"startMillis":"180000","durationMillis":"10000","intensityScoreNormalized":0.82}]}
        """.trimIndent()
        val markers = YouTubeAnalyzer.parseHeatmapFromHtml(sampleHtml)
        assertEquals(3, markers.size)
        assertEquals(60_000L, markers[1].startMs)
        assertEquals(0.95f, markers[1].intensity, 0.001f)
    }

    @Test
    fun `parseJson3Captions merges chunks and strips bracket noise`() {
        val json3 = """
            {
              "events": [
                {"tStartMs": 1000, "dDurationMs": 1500, "segs": [{"utf8": "[Music] Stop doing"}]},
                {"tStartMs": 2600, "dDurationMs": 1600, "segs": [{"utf8": "this mistake!"}]},
                {"tStartMs": 6500, "dDurationMs": 2000, "segs": [{"utf8": "Here is the secret."}]}
              ]
            }
        """.trimIndent()
        val segments = YouTubeAnalyzer.parseJson3Captions(json3)
        assertEquals(2, segments.size)
        assertEquals("Stop doing this mistake!", segments[0].originalText)
        assertEquals(1000L, segments[0].startMs)
        assertEquals("Here is the secret.", segments[1].originalText)
    }

    @Test
    fun `MomentDetector finds separated viral heatmap clips snapped to caption sentences`() {
        val heatmap = listOf(
            HeatmapMarker(0L, 10_000L, 0.2f),
            HeatmapMarker(75_000L, 10_000L, 0.96f),
            HeatmapMarker(195_000L, 10_000L, 0.88f)
        )
        val captions = (0..60).map { i ->
            val start = i * 4_000L
            CaptionSegment(
                id = "c_$i",
                startMs = start,
                endMs = start + 3_800L,
                originalText = if (i == 13) "Tại sao người trẻ hay mất tiền?" else "Câu thoại số $i rất rõ ràng"
            )
        }
        val clips = MomentDetector.detectViralMoments(
            durationMs = 260_000L,
            heatmap = heatmap,
            captions = captions,
            maxClips = 3
        )
        assertTrue(clips.size >= 2)
        clips.forEach { clip ->
            assertTrue("Clip duration in 20..58s", clip.durationSec in 20..58)
            assertTrue(clip.score in 70..99)
        }
        val center0 = (clips[0].startMs + clips[0].endMs) / 2L
        val center1 = (clips[1].startMs + clips[1].endMs) / 2L
        assertTrue(abs(center0 - center1) >= 35_000L)
    }
}
