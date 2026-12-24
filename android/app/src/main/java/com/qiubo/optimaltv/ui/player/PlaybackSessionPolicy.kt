package com.qiubo.optimaltv.ui.player

/** Pure guards for asynchronous playback work that may finish after a line or engine changes. */
internal object PlaybackSessionPolicy {
    enum class LiveEndAction { RESTART_CURRENT, SWITCH_SOURCE, STOP }
    enum class LiveAutoRetryAction { BOOT, SWITCH_EXISTING, RESCAN }
    enum class LiveSourceRefreshAction { KEEP_CURRENT, REPLACE_SOURCE, WAIT_FOR_REPLACEMENT }
    enum class ReplacementCandidateAction { SWITCH, TRY_NEXT, RESCAN, KEEP_CURRENT }

    const val MAX_LIVE_END_RECOVERIES = 1
    const val AUTOMATIC_SOURCE_SCAN_STABLE_MS = 60_000L

    fun isCurrent(
        requestGeneration: Int,
        currentGeneration: Int,
        requestLine: Int,
        activeLine: Int,
        requestEngineEpoch: Int,
        currentEngineEpoch: Int,
    ): Boolean = requestGeneration == currentGeneration &&
        requestLine == activeLine &&
        requestEngineEpoch == currentEngineEpoch

    // Each recovery cycle retries once, then spends each remaining source at most once.
    fun actionAfterLiveEnd(recoveryCount: Int, hasAlternate: Boolean = false): LiveEndAction = when {
        recoveryCount < MAX_LIVE_END_RECOVERIES -> LiveEndAction.RESTART_CURRENT
        hasAlternate -> LiveEndAction.SWITCH_SOURCE
        else -> LiveEndAction.STOP
    }

    fun bufferingProgressed(
        lastBuffer: Long, buffer: Long, lastPosition: Long, position: Long,
        lastRendered: Int, rendered: Int,
    ): Boolean = buffer > lastBuffer || (lastPosition >= 0 && position > lastPosition) ||
        PlaybackRecoveryCoordinationPolicy.renderedFramesAdvanced(lastRendered, rendered)

    /** Healthy playback restores retry quotas, never the eligibility of failed lines. */
    fun healthyLineHistory(failedLines: Set<Int>, activeLine: Int): Set<Int> =
        failedLines + activeLine

    /** A recovery owns both URL resolution and engine prepare; neither may be left unobserved. */
    fun recoveryPending(sourceResolving: Boolean, awaitingPrepare: Boolean): Boolean =
        sourceResolving || awaitingPrepare

    /**
     * A slow recovery may finish after the original stream has recovered. Commit only while the
     * recovery token and original session are still current and that session has not resumed.
     */
    fun shouldCommitRecovery(
        tokenCurrent: Boolean,
        originalSessionCurrent: Boolean,
        ready: Boolean,
        playing: Boolean,
        positionAdvanced: Boolean,
        renderedFramesAdvanced: Boolean,
    ): Boolean = tokenCurrent && originalSessionCurrent &&
        !(ready && playing && (positionAdvanced || renderedFramesAdvanced))

    /** Fatal retries spend already resolved lines before paying for another source scan. */
    fun liveAutoRetryAction(hasEngine: Boolean, hasLines: Boolean, hasUntriedLine: Boolean): LiveAutoRetryAction = when {
        !hasEngine || !hasLines -> LiveAutoRetryAction.BOOT
        hasUntriedLine -> LiveAutoRetryAction.SWITCH_EXISTING
        else -> LiveAutoRetryAction.RESCAN
    }

    fun refreshedRetryLine(sourceIds: List<String>, refreshed: Set<String>, activeLine: Int): Int? =
        sourceIds.indices.firstOrNull { it != activeLine && sourceIds[it] in refreshed }
            ?: activeLine.takeIf { sourceIds.getOrNull(it) in refreshed }

    fun nextUntriedLine(lineCount: Int, activeLine: Int, triedLines: Set<Int>): Int? =
        (0 until lineCount).firstOrNull { it != activeLine && it !in triedLines }

    /** Only a server-confirmed offline route may leave the current stream. */
    fun liveSourceRefreshAction(
        sourceOffline: Boolean,
        replacementInFlight: Boolean,
    ): LiveSourceRefreshAction = when {
        !sourceOffline -> LiveSourceRefreshAction.KEEP_CURRENT
        replacementInFlight -> LiveSourceRefreshAction.WAIT_FOR_REPLACEMENT
        else -> LiveSourceRefreshAction.REPLACE_SOURCE
    }

    /** A replacement commits only after a fresh candidate resolution succeeds. */
    fun replacementCandidateAction(
        resolved: Boolean,
        hasMoreCandidates: Boolean,
        rescanned: Boolean,
    ): ReplacementCandidateAction = when {
        resolved -> ReplacementCandidateAction.SWITCH
        hasMoreCandidates -> ReplacementCandidateAction.TRY_NEXT
        !rescanned -> ReplacementCandidateAction.RESCAN
        else -> ReplacementCandidateAction.KEEP_CURRENT
    }

    /** Prefer freshly probed complete-scan lines, then untried lines, without touching the dead line. */
    fun replacementCandidates(
        lineCount: Int,
        activeLine: Int,
        offlineLines: Set<Int>,
        completeResolvedLines: Set<Int>,
        triedLines: Set<Int>,
    ): List<Int> = (0 until lineCount)
        .filter { it != activeLine && it !in offlineLines }
        .sortedWith(
            compareBy<Int>(
                { it !in completeResolvedLines },
                { it in triedLines },
                { it },
            ),
        )

    /** Automatic complete discovery is stable-playback gated and at most once per match. */
    fun automaticScanReady(
        matchCurrent: Boolean,
        sessionCurrent: Boolean,
        lineCurrent: Boolean,
        started: Boolean,
        awaitingPrepare: Boolean,
        sourceResolving: Boolean,
        fatal: Boolean,
        ready: Boolean,
        playing: Boolean,
        recoveryInFlight: Boolean,
    ): Boolean = matchCurrent && sessionCurrent && lineCurrent && started &&
        !awaitingPrepare && !sourceResolving && !fatal && ready && playing && !recoveryInFlight

    fun shouldStartAutomaticScan(matchId: String, startedMatches: Set<String>): Boolean =
        matchId.isNotBlank() && matchId !in startedMatches

    /** Offline replacement is single-flight; nothing else may touch the session while it runs. */
    fun shouldRunRenewal(replacementInFlight: Boolean): Boolean = !replacementInFlight

    /** Stall recovery must not race the single-flight offline replacement. */
    fun shouldStartStallRecovery(replacementInFlight: Boolean): Boolean = !replacementInFlight

    /**
     * A rejected manual selection keeps the current stream, so that stream's renewal must resume.
     * A confirmed-offline active line is never renewed again; it goes back to replacement instead.
     */
    fun shouldResumeRenewalAfterManualRejection(
        requestCurrent: Boolean,
        activeLineOffline: Boolean,
        replacementInFlight: Boolean,
    ): Boolean = requestCurrent && !activeLineOffline && !replacementInFlight
}
