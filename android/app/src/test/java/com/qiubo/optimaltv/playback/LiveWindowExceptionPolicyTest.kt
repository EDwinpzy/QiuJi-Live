package com.qiubo.optimaltv.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveWindowExceptionPolicyTest {
    @Test fun `first behind window event seeks to edge in place`() {
        assertTrue(LiveWindowExceptionPolicy.shouldRecoverInPlace(0L, 10_000L))
        assertTrue(LiveWindowExceptionPolicy.shouldRecoverInPlace(-1L, 10_000L))
    }

    @Test fun `second behind window within thirty seconds escalates instead of looping`() {
        assertFalse(LiveWindowExceptionPolicy.shouldRecoverInPlace(10_000L, 25_000L))
        assertFalse(LiveWindowExceptionPolicy.shouldRecoverInPlace(10_000L, 39_999L))
    }

    @Test fun `behind window after cooldown can seek to edge again`() {
        assertTrue(LiveWindowExceptionPolicy.shouldRecoverInPlace(10_000L, 40_000L))
        assertTrue(LiveWindowExceptionPolicy.shouldRecoverInPlace(10_000L, 90_000L))
    }
}
