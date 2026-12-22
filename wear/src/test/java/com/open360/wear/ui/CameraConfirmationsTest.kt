package com.open360.wear.ui

import com.open360.core.ble.BleCameraState
import com.open360.core.ble.BleConnectionStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraConfirmationsTest {

    @Test
    fun aRecordingIsLostWithItsLinkOrACameraGoneSilentAndNotWhenItIsStopped() {
        val stopped = BleCameraState(connectionStatus = BleConnectionStatus.CONNECTED, isCameraAwake = true)
        assertFalse(cameraIsLost(stopped))
        // Silent for 7 s, a moment before the link ends, as on a GO 3S on 2026-12-11
        assertTrue(cameraIsLost(stopped.copy(isCameraAwake = false)))
        // The link has ended, and is being opened again or not
        assertTrue(cameraIsLost(BleCameraState(connectionStatus = BleConnectionStatus.CONNECTING, isReconnecting = true)))
        assertTrue(cameraIsLost(BleCameraState()))
    }
}
