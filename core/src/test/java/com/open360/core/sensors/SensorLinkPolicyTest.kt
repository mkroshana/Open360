package com.open360.core.sensors

import org.junit.Assert.assertEquals
import org.junit.Test

class SensorLinkPolicyTest {

    @Test
    fun testARefusedWaitingLinkOpensADirectOneWhenAllowed() {
        assertEquals(
            SensorLinkPolicy.Action.OPEN_DIRECT,
            SensorLinkPolicy.onDisconnected(
                direct = false,
                wasUp = false,
                status = SensorLinkPolicy.GATT_ILLEGAL_PARAMETER,
                canTryDirect = true
            )
        )
    }

    @Test
    fun testARefusedWaitingLinkStopsOnceADirectOneHasBeenTried() {
        assertEquals(
            SensorLinkPolicy.Action.STOP,
            SensorLinkPolicy.onDisconnected(
                direct = false,
                wasUp = false,
                status = SensorLinkPolicy.GATT_ILLEGAL_PARAMETER,
                canTryDirect = false
            )
        )
    }

    @Test
    fun testAWaitingLinkThatDidNotComeUpWithAnotherStatusWaitsBeforeAskingAgain() {
        for (status in listOf(0, 8, 19, 22, 133, 147, 257)) {
            for (canTryDirect in listOf(true, false)) {
                assertEquals(
                    "status $status, canTryDirect $canTryDirect",
                    SensorLinkPolicy.Action.WAIT_LATER,
                    SensorLinkPolicy.onDisconnected(
                        direct = false,
                        wasUp = false,
                        status = status,
                        canTryDirect = canTryDirect
                    )
                )
            }
        }
    }

    @Test
    fun testAWaitingLinkThatWasUpGoesOnWaitingAtOnce() {
        for (status in listOf(0, 8, 19, 22, 133, SensorLinkPolicy.GATT_ILLEGAL_PARAMETER)) {
            for (canTryDirect in listOf(true, false)) {
                assertEquals(
                    "status $status, canTryDirect $canTryDirect",
                    SensorLinkPolicy.Action.WAIT_AGAIN,
                    SensorLinkPolicy.onDisconnected(
                        direct = false,
                        wasUp = true,
                        status = status,
                        canTryDirect = canTryDirect
                    )
                )
            }
        }
    }

    @Test
    fun testADirectLinkAlwaysGoesBackToWaiting() {
        for (wasUp in listOf(false, true)) {
            for (status in listOf(0, 8, 19, 133, 147, SensorLinkPolicy.GATT_ILLEGAL_PARAMETER)) {
                for (canTryDirect in listOf(true, false)) {
                    assertEquals(
                        "wasUp $wasUp, status $status, canTryDirect $canTryDirect",
                        SensorLinkPolicy.Action.OPEN_WAITING,
                        SensorLinkPolicy.onDisconnected(
                            direct = true,
                            wasUp = wasUp,
                            status = status,
                            canTryDirect = canTryDirect
                        )
                    )
                }
            }
        }
    }
}
