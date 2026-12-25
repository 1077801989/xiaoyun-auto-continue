package com.xiaoyun.autocontinue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationPolicyTest {
    @Test fun stableTextIgnoresChangingThoughtTimers() {
        val first = StableTextPolicy.normalize("回答内容 思考了 17s 复制")
        val second = StableTextPolicy.normalize("回答内容 思考了 24s 复制")
        assertEquals(first, second)
    }

    @Test fun stableTextIgnoresClockOverlays() {
        assertEquals(
            StableTextPolicy.normalize("回答内容 12:31"),
            StableTextPolicy.normalize("回答内容 12:32")
        )
    }

    @Test fun upwardUserScrollPausesOnlyOutsideAutoScrollWindow() {
        assertTrue(ScrollFollowPolicy.isUserScrollingUp(900, 840, 1000L, 2300L))
        assertFalse(ScrollFollowPolicy.isUserScrollingUp(900, 840, 2000L, 2500L))
        assertFalse(ScrollFollowPolicy.isUserScrollingUp(900, 895, 1000L, 2300L))
    }

    @Test fun bottomDetectionRequiresKnownScrollableRange() {
        assertTrue(ScrollFollowPolicy.isAtBottom(940, 1000, 80))
        assertFalse(ScrollFollowPolicy.isAtBottom(800, 1000, 80))
        assertFalse(ScrollFollowPolicy.isAtBottom(0, 0, 80))
    }
}
