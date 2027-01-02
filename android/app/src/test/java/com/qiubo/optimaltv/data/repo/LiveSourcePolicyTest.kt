package com.qiubo.optimaltv.data.repo

import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSourcePolicyTest {
    @Test fun laterScanOnlyAppendsNewPlayableIdsEvenWhenNamesRepeat() {
        fun line(id: String) = com.qiubo.optimaltv.data.model.LiveStreamSource(id, "C5", "https://example.org/$id", "")
        val scanned = listOf(line("b"), line("a"), line("b"), line("c"), line("d").copy(playbackUrl = ""))
        assertEquals(listOf("b", "c"), LiveSourcePolicy.additions(listOf("a"), scanned).map { it.source })
    }

    private val playable = listOf("a", "b").map {
        LiveStreamPayload(it, it, "https://cdn.example/$it.m3u8", "https://example.org/")
    }

    @Test fun retryableEmptyListRecoversWithServerOrderAndRememberedSelection() = runBlocking {
        var calls = 0
        val result = LiveSourcePolicy.discover(fetch = { _ ->
            calls++
            LiveSourcePolicy.Discovery(if (calls == 1) emptyList() else playable, retryable = true)
        })
        assertEquals(2, calls)
        assertEquals(playable, result.sources)
        assertTrue(result.retryable)
        assertFalse(result.complete)
        val sources = result.sources
        assertEquals("b", LiveSourcePolicy.preferred("b", sources.map { it.source }))
    }

    @Test fun playableAndDefinitiveEmptyResultsNeverRetry() = runBlocking {
        for (result in listOf(
            LiveSourcePolicy.Discovery(playable, retryable = true),
            LiveSourcePolicy.Discovery(emptyList(), retryable = false),
        )) {
            var calls = 0
            val discovered = LiveSourcePolicy.discover(fetch = { _ -> calls++; result })
            assertEquals(result.sources, discovered.sources)
            assertEquals(result.complete, discovered.complete)
            assertEquals(result.retryable, discovered.retryable)
            assertEquals(1, calls)
        }
    }

    @Test fun completePartialResultResumesUntilDefinitiveAndMergesBySourceId() = runBlocking {
        var calls = 0
        val resumeFlags = mutableListOf<Boolean>()
        val first = listOf(playable[0])
        val refreshed = playable[0].copy(url = "https://cdn.example/a-new.m3u8")
        val result = LiveSourcePolicy.discover(
            fetch = { resume ->
                calls++
                resumeFlags += resume
                when (calls) {
                    1 -> LiveSourcePolicy.Discovery(first, retryable = true)
                    2 -> LiveSourcePolicy.Discovery(listOf(refreshed), retryable = true)
                    else -> LiveSourcePolicy.Discovery(
                        listOf(playable[1]),
                        retryable = false,
                        complete = true,
                    )
                }
            },
            retryTimeoutMs = 1_000,
            retryPartial = true,
            resumeAttempts = 2,
        )
        assertEquals(3, calls)
        assertEquals(listOf(false, true, true), resumeFlags)
        assertEquals(listOf("a", "b"), result.sources.map { it.source })
        assertEquals("https://cdn.example/a-new.m3u8", result.sources.first().url)
        assertTrue(result.complete)
        assertFalse(result.retryable)
    }

    @Test fun quickPartialResultDoesNotRetry() = runBlocking {
        var calls = 0
        val result = LiveSourcePolicy.discover(fetch = { _ ->
            calls++
            LiveSourcePolicy.Discovery(listOf(playable[0]), retryable = true)
        })
        assertEquals(1, calls)
        assertEquals(listOf("a"), result.sources.map { it.source })
    }

    @Test fun connectionFailureGetsOnlyOneRetryEvenIfBackendRemainsBusy() = runBlocking {
        var calls = 0
        val result = LiveSourcePolicy.discover(fetch = { _ ->
            if (++calls == 1) throw ConnectException()
            LiveSourcePolicy.Discovery(emptyList(), retryable = true)
        })
        assertEquals(2, calls)
        assertEquals(emptyList<LiveStreamPayload>(), result.sources)
    }

    @Test fun networkTimeoutDoesNotStartAnotherRequest() {
        var calls = 0
        assertThrows(SocketTimeoutException::class.java) {
            runBlocking {
                LiveSourcePolicy.discover(fetch = { _ -> calls++; throw SocketTimeoutException() })
            }
        }
        assertEquals(1, calls)
    }

    @Test fun cancellationDuringBackoffStopsDiscovery() = runBlocking {
        var calls = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            LiveSourcePolicy.discover(fetch = { _ ->
                calls++
                LiveSourcePolicy.Discovery(emptyList(), retryable = true)
            })
        }
        job.cancelAndJoin()
        assertEquals(1, calls)
    }

    @Test fun retainsRememberedSourceWhileAvailable() {
        assertEquals("source-b", LiveSourcePolicy.preferred("source-b", listOf("source-a", "source-b")))
    }

    @Test fun fallsBackToFirstAvailableSourceWhenRememberedSourceDisappears() {
        assertEquals("source-a", LiveSourcePolicy.preferred("removed", listOf("source-a", "source-b")))
    }

    @Test fun liveStreamDiscoveryKeepsRecommendedSourceOptionalAndBackwardCompatible() {
        val lines = listOf(com.qiubo.optimaltv.data.model.LiveStreamSource("a", "A", "https://example.org/a.m3u8", ""))
        val legacy = LiveRepository.LiveStreamDiscovery(lines, complete = false, retryable = true)
        assertEquals(null, legacy.recommendedSource)
        val recommended = legacy.copy(recommendedSource = "b")
        assertEquals("b", recommended.recommendedSource)
        assertEquals(lines, recommended.sources)
        assertFalse(recommended.complete)
        assertTrue(recommended.retryable)
    }
}
