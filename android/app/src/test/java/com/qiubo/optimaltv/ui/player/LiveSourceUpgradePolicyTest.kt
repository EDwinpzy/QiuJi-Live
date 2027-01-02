package com.qiubo.optimaltv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSourceUpgradePolicyTest {
    private val available = listOf("q3", "c5", "c6")

    @Test
    fun initialBootPrefersRememberedSourceOverBackendRecommendation() {
        assertEquals("c5", PlaybackSessionPolicy.initialBootSourceId("c5", "c6", available))
    }

    @Test
    fun initialBootUsesBackendRecommendationWhenRememberedIsAbsentBlankOrStale() {
        for (remembered in listOf(null, "", "   ", "removed")) {
            assertEquals("c6", PlaybackSessionPolicy.initialBootSourceId(remembered, "c6", available))
        }
    }

    @Test
    fun initialBootFallsBackToFirstAvailableWhenRecommendationIsMissingOrStale() {
        assertEquals("q3", PlaybackSessionPolicy.initialBootSourceId(null, "removed", available))
        assertEquals("q3", PlaybackSessionPolicy.initialBootSourceId("removed", null, available))
        assertEquals("q3", PlaybackSessionPolicy.initialBootSourceId("", "", available))
        assertEquals("", PlaybackSessionPolicy.initialBootSourceId(null, null, emptyList()))
        assertEquals("", PlaybackSessionPolicy.initialBootSourceId("a", "b", emptyList()))
    }

    @Test
    fun windowUpgradePicksLargestCompleteResolvedWindowThenSmallestIndex() {
        val windows = mapOf(
            "q3" to (6_000L to 2_000L),
            "c5" to (20_000L to 4_000L),
            "c6" to (32_400L to 5_400L),
        )
        assertEquals(
            2,
            PlaybackSessionPolicy.preferredWindowUpgradeCandidate(
                currentLineIdx = 0,
                currentWindowMs = 6_000L,
                sourceIds = available,
                completeResolvedLines = setOf(0, 1, 2),
                offlineLines = emptySet(),
                windowMsBySource = windows,
                excludedLineIndices = setOf(0),
            ),
        )
        val tiedWindows = mapOf(
            "q3" to (6_000L to 2_000L),
            "c5" to (20_000L to 4_000L),
            "c6" to (20_000L to 4_000L),
        )
        assertEquals(
            1,
            PlaybackSessionPolicy.preferredWindowUpgradeCandidate(
                currentLineIdx = 0,
                currentWindowMs = 6_000L,
                sourceIds = available,
                completeResolvedLines = setOf(1, 2),
                offlineLines = emptySet(),
                windowMsBySource = tiedWindows,
                excludedLineIndices = setOf(0),
            ),
        )
    }

    @Test
    fun windowUpgradeExcludesCurrentOfflineTriedAndNonCompleteLines() {
        val windows = mapOf(
            "q3" to (6_000L to 2_000L),
            "c5" to (32_400L to 5_400L),
            "c6" to (20_000L to 4_000L),
        )
        fun candidate(
            complete: Set<Int> = setOf(1, 2),
            offline: Set<Int> = emptySet(),
            excluded: Set<Int> = setOf(0),
        ) = PlaybackSessionPolicy.preferredWindowUpgradeCandidate(
            currentLineIdx = 0,
            currentWindowMs = 6_000L,
            sourceIds = available,
            completeResolvedLines = complete,
            offlineLines = offline,
            windowMsBySource = windows,
            excludedLineIndices = excluded,
        )

        assertEquals(1, candidate())
        assertEquals(2, candidate(offline = setOf(1)))
        assertEquals(2, candidate(excluded = setOf(0, 1)))
        assertEquals(2, candidate(complete = setOf(2)))
        assertNull(candidate(offline = setOf(1, 2)))
        assertNull(candidate(excluded = setOf(0, 1, 2)))
        assertNull(candidate(complete = setOf(0)))
    }

    @Test
    fun windowUpgradeRequiresSmallKnownCurrentWindowAndAtLeastTwelveSecondCandidate() {
        val sourceIds = listOf("cur", "a", "b")
        val windows = mapOf(
            "cur" to (6_000L to 2_000L),
            "a" to (11_999L to 4_000L),
            "b" to (12_000L to 4_000L),
        )
        fun candidate(currentIdx: Int = 0, currentWindowMs: Long = 6_000L) =
            PlaybackSessionPolicy.preferredWindowUpgradeCandidate(
                currentLineIdx = currentIdx,
                currentWindowMs = currentWindowMs,
                sourceIds = sourceIds,
                completeResolvedLines = setOf(1, 2),
                offlineLines = emptySet(),
                windowMsBySource = windows,
                excludedLineIndices = setOf(0),
            )

        assertEquals(2, candidate(currentWindowMs = 7_200L))
        assertNull(candidate(currentWindowMs = 7_201L))
        assertNull(candidate(currentWindowMs = 0L))
        assertNull(candidate(currentWindowMs = -1L))
        assertNull(candidate(currentIdx = -1))
        assertNull(candidate(currentIdx = 3))
        assertNull(
            PlaybackSessionPolicy.preferredWindowUpgradeCandidate(
                currentLineIdx = 0,
                currentWindowMs = 6_000L,
                sourceIds = sourceIds,
                completeResolvedLines = setOf(1),
                offlineLines = emptySet(),
                windowMsBySource = windows,
                excludedLineIndices = setOf(0),
            ),
        )
    }

    @Test
    fun upgradeGuardAllowsIdlePlaybackAndBlocksEveryConflictingState() {
        fun allowed(
            userPaused: Boolean = false,
            systemResumeNeeded: Boolean = false,
            fatalMsg: String? = null,
            sourceResolving: Boolean = false,
            awaitingPrepare: Boolean = false,
            recoveryInFlight: Boolean = false,
            replacementInFlight: Boolean = false,
            upgradeAlreadyAttempted: Boolean = false,
            lastManualSwitchAtMs: Long = -1L,
            nowMs: Long = 1_000_000L,
        ) = PlaybackSessionPolicy.shouldUpgradeToLargerWindow(
            userPaused = userPaused,
            systemResumeNeeded = systemResumeNeeded,
            fatalMsg = fatalMsg,
            sourceResolving = sourceResolving,
            awaitingPrepare = awaitingPrepare,
            recoveryInFlight = recoveryInFlight,
            replacementInFlight = replacementInFlight,
            upgradeAlreadyAttempted = upgradeAlreadyAttempted,
            lastManualSwitchAtMs = lastManualSwitchAtMs,
            nowMs = nowMs,
        )

        assertTrue(allowed())
        assertFalse(allowed(userPaused = true))
        assertFalse(allowed(systemResumeNeeded = true))
        assertFalse(allowed(fatalMsg = "err"))
        assertFalse(allowed(sourceResolving = true))
        assertFalse(allowed(awaitingPrepare = true))
        assertFalse(allowed(recoveryInFlight = true))
        assertFalse(allowed(replacementInFlight = true))
        assertFalse(allowed(upgradeAlreadyAttempted = true))
        assertFalse(allowed(lastManualSwitchAtMs = 100_000L, nowMs = 159_999L))
        assertFalse(allowed(lastManualSwitchAtMs = 100_000L, nowMs = 50_000L))
        assertTrue(allowed(lastManualSwitchAtMs = 100_000L, nowMs = 160_000L))
        assertTrue(allowed(lastManualSwitchAtMs = 0L))
    }
    @Test fun `tiny remembered window yields to healthy large window recommendation at boot`() {
        val ids = listOf("tiny-mem", "big-rec", "other")
        val wins = mapOf("tiny-mem" to 7_200L, "big-rec" to 32_400L)
        assertEquals("big-rec", PlaybackSessionPolicy.initialBootSourceId("tiny-mem", "big-rec", ids, wins))
        assertEquals("tiny-mem", PlaybackSessionPolicy.initialBootSourceId("tiny-mem", "big-rec", ids, mapOf("big-rec" to 32_400L)))
        assertEquals("tiny-mem", PlaybackSessionPolicy.initialBootSourceId("tiny-mem", "other", ids, wins))
    }
}
