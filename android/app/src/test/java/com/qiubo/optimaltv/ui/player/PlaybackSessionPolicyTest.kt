package com.qiubo.optimaltv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSessionPolicyTest {
    @Test
    fun `automatic source scan stability gate is twelve seconds`() {
        assertEquals(12_000L, PlaybackSessionPolicy.AUTOMATIC_SOURCE_SCAN_STABLE_MS)
    }

    @Test
    fun repeatedEndUsesRemainingLinesWithoutLooping() {
        assertEquals(PlaybackSessionPolicy.LiveEndAction.RESTART_CURRENT,
            PlaybackSessionPolicy.actionAfterLiveEnd(0, true))
        assertEquals(PlaybackSessionPolicy.LiveEndAction.SWITCH_SOURCE,
            PlaybackSessionPolicy.actionAfterLiveEnd(1, true))
        assertEquals(PlaybackSessionPolicy.LiveEndAction.STOP,
            PlaybackSessionPolicy.actionAfterLiveEnd(1, false))
    }

    @Test
    fun drainingBufferWithProgressDoesNotTriggerRecovery() {
        assertTrue(PlaybackSessionPolicy.bufferingProgressed(500, 200, 100, 400, -1, -1))
        assertTrue(PlaybackSessionPolicy.bufferingProgressed(500, 200, 100, 100, 2, 3))
        assertTrue(PlaybackSessionPolicy.bufferingProgressed(200, 500, 100, 100, 2, 2))
        assertFalse(PlaybackSessionPolicy.bufferingProgressed(500, 200, 100, 100, 2, 2))
        assertFalse(PlaybackSessionPolicy.bufferingProgressed(0, 0, -1, 0, -1, 0))
    }

    @Test
    fun healthyPlaybackKeepsPreviouslyFailedLinesOutOfRecovery() {
        assertEquals(
            setOf(0, 1, 2),
            PlaybackSessionPolicy.healthyLineHistory(setOf(0, 1), 2),
        )
        assertEquals(
            setOf(2),
            PlaybackSessionPolicy.healthyLineHistory(emptySet(), 2),
        )
    }

    @Test
    fun `asynchronous result is accepted only by the same generation line and engine`() {
        assertTrue(PlaybackSessionPolicy.isCurrent(4, 4, 2, 2, 7, 7))
        assertFalse(PlaybackSessionPolicy.isCurrent(3, 4, 2, 2, 7, 7))
        assertFalse(PlaybackSessionPolicy.isCurrent(4, 4, 1, 2, 7, 7))
        assertFalse(PlaybackSessionPolicy.isCurrent(4, 4, 2, 2, 6, 7))
    }

    @Test
    fun `a live ended window gets one fresh same source restart then stops`() {
        assertEquals(
            PlaybackSessionPolicy.LiveEndAction.RESTART_CURRENT,
            PlaybackSessionPolicy.actionAfterLiveEnd(recoveryCount = 0),
        )
        assertEquals(
            PlaybackSessionPolicy.LiveEndAction.STOP,
            PlaybackSessionPolicy.actionAfterLiveEnd(recoveryCount = 1),
        )
        assertEquals(
            PlaybackSessionPolicy.LiveEndAction.STOP,
            PlaybackSessionPolicy.actionAfterLiveEnd(recoveryCount = 10),
        )
    }

    @Test
    fun `recovery stays pending through source resolution and engine prepare`() {
        assertTrue(PlaybackSessionPolicy.recoveryPending(sourceResolving = true, awaitingPrepare = false))
        assertTrue(PlaybackSessionPolicy.recoveryPending(sourceResolving = false, awaitingPrepare = true))
        assertFalse(PlaybackSessionPolicy.recoveryPending(sourceResolving = false, awaitingPrepare = false))
    }

    @Test
    fun `recovered original playback rejects a stale recovery commit`() {
        assertFalse(
            PlaybackSessionPolicy.shouldCommitRecovery(
                tokenCurrent = true,
                originalSessionCurrent = true,
                ready = true,
                playing = true,
                positionAdvanced = true,
                renderedFramesAdvanced = false,
            ),
        )
        assertFalse(
            PlaybackSessionPolicy.shouldCommitRecovery(
                tokenCurrent = true,
                originalSessionCurrent = true,
                ready = true,
                playing = true,
                positionAdvanced = false,
                renderedFramesAdvanced = true,
            ),
        )
        assertTrue(
            PlaybackSessionPolicy.shouldCommitRecovery(
                tokenCurrent = true,
                originalSessionCurrent = true,
                ready = true,
                playing = false,
                positionAdvanced = true,
                renderedFramesAdvanced = true,
            ),
        )
        assertFalse(
            PlaybackSessionPolicy.shouldCommitRecovery(
                tokenCurrent = false,
                originalSessionCurrent = true,
                ready = false,
                playing = false,
                positionAdvanced = false,
                renderedFramesAdvanced = false,
            ),
        )
    }

    @Test
    fun `fatal retry uses an existing untried line before rescanning`() {
        assertEquals(
            PlaybackSessionPolicy.LiveAutoRetryAction.SWITCH_EXISTING,
            PlaybackSessionPolicy.liveAutoRetryAction(true, true, hasUntriedLine = true),
        )
        assertEquals(
            PlaybackSessionPolicy.LiveAutoRetryAction.RESCAN,
            PlaybackSessionPolicy.liveAutoRetryAction(true, true, hasUntriedLine = false),
        )
        assertEquals(2, PlaybackSessionPolicy.nextUntriedLine(4, 1, setOf(0, 1, 3)))
        assertEquals(null, PlaybackSessionPolicy.nextUntriedLine(3, 1, setOf(0, 1, 2)))
    }

    @Test
    fun retryBootsWhenInitialDiscoveryOrEngineCreationFailed() {
        val boot = PlaybackSessionPolicy.LiveAutoRetryAction.BOOT
        assertEquals(boot, PlaybackSessionPolicy.liveAutoRetryAction(false, false, false))
        assertEquals(boot, PlaybackSessionPolicy.liveAutoRetryAction(false, true, true))
        assertEquals(boot, PlaybackSessionPolicy.liveAutoRetryAction(true, false, false))
    }

    @Test
    fun retryUsesOnlyFreshRoutesAndAllowsTheSoleRecoveredLine() {
        val routes = listOf("old", "active", "alternate")
        assertEquals(0, PlaybackSessionPolicy.refreshedRetryLine(listOf("only"), setOf("only"), 0))
        assertEquals(1, PlaybackSessionPolicy.refreshedRetryLine(routes, setOf("active"), 1))
        assertEquals(2, PlaybackSessionPolicy.refreshedRetryLine(routes, setOf("active", "alternate"), 1))
        assertEquals(null, PlaybackSessionPolicy.refreshedRetryLine(routes, emptySet(), 1))
    }

    @Test
    fun `only a confirmed offline source starts one replacement`() {
        assertEquals(
            PlaybackSessionPolicy.LiveSourceRefreshAction.KEEP_CURRENT,
            PlaybackSessionPolicy.liveSourceRefreshAction(
                sourceOffline = false,
                replacementInFlight = false,
            ),
        )
        assertEquals(
            PlaybackSessionPolicy.LiveSourceRefreshAction.REPLACE_SOURCE,
            PlaybackSessionPolicy.liveSourceRefreshAction(
                sourceOffline = true,
                replacementInFlight = false,
            ),
        )
        assertEquals(
            PlaybackSessionPolicy.LiveSourceRefreshAction.WAIT_FOR_REPLACEMENT,
            PlaybackSessionPolicy.liveSourceRefreshAction(
                sourceOffline = true,
                replacementInFlight = true,
            ),
        )
    }

    @Test
    fun `replacement switches only after a candidate resolves`() {
        assertEquals(
            PlaybackSessionPolicy.ReplacementCandidateAction.SWITCH,
            PlaybackSessionPolicy.replacementCandidateAction(
                resolved = true,
                hasMoreCandidates = false,
                rescanned = false,
            ),
        )
        assertEquals(
            PlaybackSessionPolicy.ReplacementCandidateAction.TRY_NEXT,
            PlaybackSessionPolicy.replacementCandidateAction(
                resolved = false,
                hasMoreCandidates = true,
                rescanned = false,
            ),
        )
        assertEquals(
            PlaybackSessionPolicy.ReplacementCandidateAction.RESCAN,
            PlaybackSessionPolicy.replacementCandidateAction(
                resolved = false,
                hasMoreCandidates = false,
                rescanned = false,
            ),
        )
        assertEquals(
            PlaybackSessionPolicy.ReplacementCandidateAction.KEEP_CURRENT,
            PlaybackSessionPolicy.replacementCandidateAction(
                resolved = false,
                hasMoreCandidates = false,
                rescanned = true,
            ),
        )
    }

    @Test
    fun `replacement prefers complete resolved then untried lines and excludes offline`() {
        assertEquals(
            listOf(5, 3, 4, 2),
            PlaybackSessionPolicy.replacementCandidates(
                lineCount = 6,
                activeLine = 0,
                offlineLines = setOf(1),
                completeResolvedLines = setOf(3, 5),
                triedLines = setOf(2, 3),
            ),
        )
    }

    @Test
    fun `automatic source scan requires stable current playback and runs once per match`() {
        fun ready(
            matchCurrent: Boolean = true,
            sessionCurrent: Boolean = true,
            lineCurrent: Boolean = true,
            started: Boolean = true,
            awaitingPrepare: Boolean = false,
            sourceResolving: Boolean = false,
            fatal: Boolean = false,
            ready: Boolean = true,
            playing: Boolean = true,
            recoveryInFlight: Boolean = false,
        ) = PlaybackSessionPolicy.automaticScanReady(
            matchCurrent, sessionCurrent, lineCurrent, started, awaitingPrepare,
            sourceResolving, fatal, ready, playing, recoveryInFlight,
        )

        assertTrue(ready())
        assertFalse(ready(matchCurrent = false))
        assertFalse(ready(sessionCurrent = false))
        assertFalse(ready(lineCurrent = false))
        assertFalse(ready(sourceResolving = true))
        assertFalse(ready(awaitingPrepare = true))
        assertFalse(ready(ready = false))
        assertFalse(ready(playing = false))
        assertFalse(ready(recoveryInFlight = true))
        assertTrue(PlaybackSessionPolicy.shouldStartAutomaticScan("133300", emptySet()))
        assertFalse(PlaybackSessionPolicy.shouldStartAutomaticScan("133300", setOf("133300")))
    }

    @Test
    fun `offline replacement blocks renewal and stall recovery`() {
        assertTrue(PlaybackSessionPolicy.shouldRunRenewal(replacementInFlight = false))
        assertFalse(PlaybackSessionPolicy.shouldRunRenewal(replacementInFlight = true))
        assertTrue(PlaybackSessionPolicy.shouldStartStallRecovery(replacementInFlight = false))
        assertFalse(PlaybackSessionPolicy.shouldStartStallRecovery(replacementInFlight = true))
    }

    @Test
    fun `rejected manual selection resumes renewal only for a live current stream`() {
        assertTrue(
            PlaybackSessionPolicy.shouldResumeRenewalAfterManualRejection(
                requestCurrent = true,
                activeLineOffline = false,
                replacementInFlight = false,
            ),
        )
        assertFalse(
            PlaybackSessionPolicy.shouldResumeRenewalAfterManualRejection(
                requestCurrent = false,
                activeLineOffline = false,
                replacementInFlight = false,
            ),
        )
        assertFalse(
            PlaybackSessionPolicy.shouldResumeRenewalAfterManualRejection(
                requestCurrent = true,
                activeLineOffline = true,
                replacementInFlight = false,
            ),
        )
        assertFalse(
            PlaybackSessionPolicy.shouldResumeRenewalAfterManualRejection(
                requestCurrent = true,
                activeLineOffline = false,
                replacementInFlight = true,
            ),
        )
    }

    @Test
    fun `backup preparation prefers untried complete resolved then untried source then first available`() {
        assertEquals(
            3,
            PlaybackSessionPolicy.backupPreparationCandidate(
                lineCount = 6,
                activeLine = 0,
                offlineLines = setOf(1),
                completeResolvedLines = setOf(3, 5),
                triedLines = setOf(1, 5),
                untriedSource = 2,
            ),
        )
        assertEquals(
            2,
            PlaybackSessionPolicy.backupPreparationCandidate(
                lineCount = 6,
                activeLine = 0,
                offlineLines = setOf(1),
                completeResolvedLines = setOf(1, 5),
                triedLines = setOf(5),
                untriedSource = 2,
            ),
        )
        assertEquals(
            4,
            PlaybackSessionPolicy.backupPreparationCandidate(
                lineCount = 6,
                activeLine = 0,
                offlineLines = setOf(1, 2, 3, 5),
                completeResolvedLines = emptySet(),
                triedLines = setOf(4),
                untriedSource = null,
            ),
        )
        assertEquals(
            null,
            PlaybackSessionPolicy.backupPreparationCandidate(
                lineCount = 2,
                activeLine = 0,
                offlineLines = setOf(1),
                completeResolvedLines = setOf(1),
                triedLines = emptySet(),
                untriedSource = null,
            ),
        )
        assertEquals(
            null,
            PlaybackSessionPolicy.backupPreparationCandidate(
                lineCount = 1,
                activeLine = 0,
                offlineLines = emptySet(),
                completeResolvedLines = setOf(0),
                triedLines = emptySet(),
                untriedSource = null,
            ),
        )
    }

    @Test
    fun `prepared backup is reusable only for fifteen seconds in same session and origin line`() {
        fun reusable(
            preparedSession: Int = 7,
            currentSession: Int = 7,
            preparedActive: Int = 0,
            currentActive: Int = 0,
            preparedLine: Int = 2,
            ageMs: Long = 14_999L,
        ) = PlaybackSessionPolicy.canReusePreparedBackup(
            preparedSessionGeneration = preparedSession,
            currentSessionGeneration = currentSession,
            preparedActiveLine = preparedActive,
            currentActiveLine = currentActive,
            preparedLine = preparedLine,
            preparedAgeMs = ageMs,
        )

        assertTrue(reusable(ageMs = 0L))
        assertTrue(reusable(ageMs = 14_999L))
        assertFalse(reusable(ageMs = 15_000L))
        assertFalse(reusable(ageMs = -1L))
        assertFalse(reusable(preparedSession = 6))
        assertFalse(reusable(preparedActive = 1, currentActive = 0))
        assertFalse(reusable(preparedLine = 0))
    }

    @Test fun shortStallFrequencyCountsDistinctEpisodesInsideSixtySeconds() {
        val now = 200_000L
        val stalls = listOf(now - 75_000L, now - 50_000L, now - 30_000L)
        assertEquals(2, PlaybackSessionPolicy.shortStallWindowCount(stalls, now))
        assertFalse(PlaybackSessionPolicy.isChoppyPlayback(stalls, now))
        val four = listOf(now - 50_000L, now - 30_000L, now - 15_000L, now - 3_000L)
        assertTrue(PlaybackSessionPolicy.isChoppyPlayback(four, now))
    }

    @Test fun fixedAutoScanFiresAfterDeadlineEvenWithoutContinuousStability() {
        assertFalse(PlaybackSessionPolicy.shouldForceAutoScanAfterDeadline(11_000L, 12_000L, true, false, false, false))
        assertTrue(PlaybackSessionPolicy.shouldForceAutoScanAfterDeadline(12_000L, 12_000L, true, false, false, false))
        assertFalse(PlaybackSessionPolicy.shouldForceAutoScanAfterDeadline(20_000L, 12_000L, true, true, false, false))
        assertFalse(PlaybackSessionPolicy.shouldForceAutoScanAfterDeadline(20_000L, 12_000L, false, false, false, false))
    }
}
