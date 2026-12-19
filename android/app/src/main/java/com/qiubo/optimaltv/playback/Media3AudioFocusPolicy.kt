package com.qiubo.optimaltv.playback

import androidx.media3.common.Player

/** Pure rules for recovering playback interrupted by the app's own decrypt WebView. */
internal object Media3AudioFocusPolicy {
    const val RESUME_POLL_MS = 500L
    const val MAX_RESUME_WAIT_MS = 60_000L

    /**
     * Media3 turns a permanent audio-focus loss into playWhenReady=false and does not recover by
     * itself. Only resume when playback was intended and the loss coincided with our own decrypt
     * page, never for an explicit pause or an unrelated app taking focus.
     */
    fun shouldResume(
        playbackIntended: Boolean,
        playWhenReady: Boolean,
        reason: Int,
        decryptMayHaveInterrupted: Boolean,
    ): Boolean = playbackIntended && !playWhenReady &&
        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS &&
        decryptMayHaveInterrupted
}
