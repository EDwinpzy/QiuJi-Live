package com.qiubo.optimaltv.data.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contracts for live playback telemetry and signed source URL privacy. */
class PlaybackTelemetryTest {

    @Test
    fun redactDropsSignedUrlQuery() {
        val signedUrl = "https://cdn.example.com/live/match.m3u8?sign=secret&token=private"

        assertEquals("https://cdn.example.com/live/match.m3u8", PlaybackTelemetry.redact(signedUrl))
        assertEquals("-", PlaybackTelemetry.redact("  "))
    }

    @Test
    fun sourceReferencesAreHashedBeforeRecording() = withSilentSink {
        val signedUrl = "https://cdn.example.com/live/match.m3u8?sign=secret&token=private"
        val session = PlaybackTelemetry.newSession("live:match-123")

        session.mark(PlaybackTelemetry.Stage.RESOLVE_START, source="source:primary")
        session.mark(PlaybackTelemetry.Stage.FIRST_FRAME, source=signedUrl)

        val output = (session.recorded().map { it.format() } + session.summary(signedUrl).format()).joinToString("\n")
        assertFalse(output.contains("cdn.example.com"))
        assertFalse(output.contains("secret"))
        assertFalse(output.contains("private"))
        assertEquals(8, session.recorded().last().sourceHash.length)
    }

    @Test
    fun sourceHashIsStableAndDistinguishesSources() {
        val first = PlaybackTelemetry.urlHash("source:primary")

        assertEquals(first, PlaybackTelemetry.urlHash("source:primary"))
        assertNotEquals(first, PlaybackTelemetry.urlHash("source:backup"))
        assertEquals(8, first.length)
        assertFalse(first.contains("source"))
    }

    @Test
    fun unmeasuredSessionStagesUseMinusOneUntilFirstFrame() = withSilentSink {
        var nowNs = 5_000_000_000L
        val session = PlaybackTelemetry.newSession("live:match-123") { nowNs }

        assertEquals(-1L, session.summary().totalClickToFrameMs)
        session.mark(PlaybackTelemetry.Stage.RESOLVE_START)
        nowNs += 10_000_000L
        session.mark(PlaybackTelemetry.Stage.PLAYER_PREPARE)
        val partial = session.summary()
        assertEquals(0L, partial.detailMs)
        assertEquals(-1L, partial.resolveMs)
        assertEquals(-1L, partial.prepareMs)
        assertEquals(-1L, partial.firstFrameMs)
        assertEquals(-1L, partial.totalClickToFrameMs)

        nowNs += 40_000_000L
        session.mark(PlaybackTelemetry.Stage.FIRST_FRAME)
        val done = session.summary()
        assertEquals(-1L, done.resolveMs)
        assertEquals(-1L, done.prepareMs)
        assertEquals(40L, done.firstFrameMs)
        assertEquals(50L, done.totalClickToFrameMs)
    }

    @Test
    fun segmentDurationsMeasureBetweenAdjacentStageMarks() = withSilentSink {
        var nowNs = 2_000_000_000L
        val session = PlaybackTelemetry.newSession("live:segments") { nowNs }
        nowNs += 12_000_000L
        session.mark(PlaybackTelemetry.Stage.RESOLVE_START)
        nowNs += 88_000_000L
        session.mark(PlaybackTelemetry.Stage.RESOLVE_FIRST_SOURCE)
        nowNs += 35_000_000L
        session.mark(PlaybackTelemetry.Stage.PLAYER_PREPARE)
        nowNs += 240_000_000L
        session.mark(PlaybackTelemetry.Stage.FIRST_FRAME)

        val summary = session.summary()
        assertEquals(12L, summary.detailMs)
        assertEquals(88L, summary.resolveMs)
        assertEquals(35L, summary.prepareMs)
        assertEquals(240L, summary.firstFrameMs)
        assertEquals(375L, summary.totalClickToFrameMs)
    }

    @Test
    fun sensitiveFieldNamesAreRecognized() {
        listOf("play_url", "token", "Authorization", "cookie", "secret_key").forEach { key ->
            assertTrue("expected $key to be treated as sensitive", PlaybackTelemetry.isForbiddenKey(key))
        }
        assertFalse(PlaybackTelemetry.isForbiddenKey("sourceId"))
    }

    @Test
    fun stagesHaveUniqueWireNames() {
        val names = PlaybackTelemetry.Stage.values().map { it.wire }

        assertEquals(names.size, names.toSet().size)
        assertTrue("resolve_start" in names)
        assertTrue("first_frame" in names)
        assertTrue("engine_fallback" in names)
    }

    @Test
    fun classifiesLivePlaybackFailuresForRecovery() {
        assertEquals(PlaybackTelemetry.ErrorClass.NETWORK, PlaybackTelemetry.classify("connection timed out"))
        assertEquals(PlaybackTelemetry.ErrorClass.DECODE, PlaybackTelemetry.classify("decoder failed"))
        assertEquals(PlaybackTelemetry.ErrorClass.SERVER, PlaybackTelemetry.classify("HTTP 403 forbidden"))
    }

    private inline fun withSilentSink(block: () -> Unit) {
        val previousSink = PlaybackTelemetry.sink
        PlaybackTelemetry.sink = {}
        try {
            block()
        } finally {
            PlaybackTelemetry.sink = previousSink
        }
    }
}
