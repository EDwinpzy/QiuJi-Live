package com.qiubo.optimaltv.playback

import androidx.media3.common.Player
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Media3AudioFocusPolicyTest {
    @Test fun resumesOnlyAnUnintendedLossCausedByTheDecryptPage() {
        assertTrue(
            Media3AudioFocusPolicy.shouldResume(
                playbackIntended = true,
                playWhenReady = false,
                reason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
                decryptMayHaveInterrupted = true,
            ),
        )
        assertFalse(
            Media3AudioFocusPolicy.shouldResume(
                playbackIntended = false,
                playWhenReady = false,
                reason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
                decryptMayHaveInterrupted = true,
            ),
        )
        assertFalse(
            Media3AudioFocusPolicy.shouldResume(
                playbackIntended = true,
                playWhenReady = true,
                reason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
                decryptMayHaveInterrupted = true,
            ),
        )
        assertFalse(
            Media3AudioFocusPolicy.shouldResume(
                playbackIntended = true,
                playWhenReady = false,
                reason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
                decryptMayHaveInterrupted = true,
            ),
        )
        assertFalse(
            Media3AudioFocusPolicy.shouldResume(
                playbackIntended = true,
                playWhenReady = false,
                reason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
                decryptMayHaveInterrupted = false,
            ),
        )
    }
}
