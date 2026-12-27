package com.open360.core.ble

import com.open360.core.ble.ReconnectPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReconnectPolicyTest {

    private fun policy() = ReconnectPolicy(earlyDropMs = 60_000L, maxInARow = 3)

    @Test
    fun testADropSoonAfterTheCameraAnsweredIsReconnected() {
        // As on 2026-10-15: the camera answered, and the link timed out 7 s later
        assertEquals(Action.RECONNECT, policy().onDrop(nowMs = 107_000L, answeredAtMs = 100_000L))
    }

    @Test
    fun testADropAfterTheLinkHeldIsLeftAlone() {
        assertEquals(Action.STAY_DISCONNECTED, policy().onDrop(nowMs = 171_000L, answeredAtMs = 100_000L))
    }

    @Test
    fun testALinkTheCameraTurnsAwayIsTriedForATimeHoweverOftenThatHappens() {
        val policy = policy()
        policy.keepTryingUntil(140_000L)
        // Turned away every second, more often than the three tries a drop gets
        repeat(20) {
            assertEquals(Action.RECONNECT, policy.onDrop(nowMs = 101_000L + it * 1000L, answeredAtMs = null))
        }
        assertNull(policy.reconnectsLeft)
        assertEquals(Action.RECONNECT, policy.onDrop(nowMs = 139_999L, answeredAtMs = null))
        assertEquals(Action.GIVE_UP, policy.onDrop(nowMs = 140_000L, answeredAtMs = null))
    }

    @Test
    fun testACameraThatIsGoneIsTriedThreeTimesInAll() {
        val policy = policy()
        assertEquals(Action.RECONNECT, policy.onDrop(nowMs = 105_000L, answeredAtMs = 100_000L))
        // Each reconnection fails before the camera answers
        assertEquals(Action.RECONNECT, policy.onDrop(nowMs = 136_000L, answeredAtMs = null))
        assertEquals(Action.RECONNECT, policy.onDrop(nowMs = 167_000L, answeredAtMs = null))
        assertEquals(Action.GIVE_UP, policy.onDrop(nowMs = 198_000L, answeredAtMs = null))
        assertEquals(0, policy.reconnectsLeft)
    }

    @Test
    fun testLinksThatKeepDroppingStopAfterThreeReconnections() {
        val policy = policy()
        var answeredAt = 100_000L
        repeat(3) {
            assertEquals(Action.RECONNECT, policy.onDrop(nowMs = answeredAt + 5_000L, answeredAtMs = answeredAt))
            answeredAt += 10_000L
        }
        assertEquals(Action.GIVE_UP, policy.onDrop(nowMs = answeredAt + 5_000L, answeredAtMs = answeredAt))
    }

    @Test
    fun testALinkThatHeldMakesTheReconnectionsAvailableAgain() {
        val policy = policy()
        policy.onDrop(nowMs = 105_000L, answeredAtMs = 100_000L)
        policy.onDrop(nowMs = 115_000L, answeredAtMs = 110_000L)
        assertEquals(1, policy.reconnectsLeft)
        // The next link held for ten minutes before it dropped
        assertEquals(Action.STAY_DISCONNECTED, policy.onDrop(nowMs = 720_000L, answeredAtMs = 120_000L))
        assertEquals(3, policy.reconnectsLeft)
    }

    @Test
    fun testConnectingFromTheAppMakesTheReconnectionsAvailableAgain() {
        val policy = policy()
        repeat(3) { policy.onDrop(nowMs = 105_000L, answeredAtMs = 100_000L) }
        assertEquals(0, policy.reconnectsLeft)
        policy.keepTryingUntil(215_000L)
        assertEquals(Action.RECONNECT, policy.onDrop(nowMs = 225_000L, answeredAtMs = 205_000L))
        assertEquals(2, policy.reconnectsLeft)
    }

    @Test
    fun testOnceTheCameraHasAnsweredTheReconnectionsAreCounted() {
        val policy = policy()
        policy.keepTryingUntil(140_000L)
        // Turned away once, answered at 103 s, dropped at 108 s, and gone from then on
        assertEquals(Action.RECONNECT, policy.onDrop(nowMs = 101_000L, answeredAtMs = null))
        assertEquals(Action.RECONNECT, policy.onDrop(nowMs = 108_000L, answeredAtMs = 103_000L))
        assertEquals(Action.RECONNECT, policy.onDrop(nowMs = 110_000L, answeredAtMs = null))
        assertEquals(Action.RECONNECT, policy.onDrop(nowMs = 112_000L, answeredAtMs = null))
        assertEquals(Action.GIVE_UP, policy.onDrop(nowMs = 114_000L, answeredAtMs = null))
    }

    @Test
    fun testALinkThatHeldEndsTheTimeItWasGiven() {
        val policy = policy()
        // Bluetooth was off during a recording: the camera answers again and the link holds
        policy.keepTryingUntil(140_000L)
        assertEquals(Action.STAY_DISCONNECTED, policy.onDrop(nowMs = 180_000L, answeredAtMs = 110_000L))
        assertEquals(3, policy.reconnectsLeft)
    }
}
