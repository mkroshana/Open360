package com.open360.ui.footage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraListUpdatesTest {

    private val idle = CameraPresence(isOn = true, spaceLeft = 2236)

    private fun next(
        camera: CameraPresence = idle,
        hasFiles: Boolean = true,
        isReading: Boolean = false,
        isJoining: Boolean = false,
        mayJoin: Boolean = true,
        isJoined: Boolean = true
    ) = CameraListUpdates.next(camera, hasFiles, isReading, isJoining, mayJoin) { isJoined }

    @Test
    fun aRecordingEndsWhenTheCameraStopsCapturing() {
        val recording = idle.copy(isCapturing = true)
        assertFalse(CameraListUpdates.hasCaptured(idle, recording))
        assertTrue(CameraListUpdates.hasCaptured(recording, idle))
    }

    @Test
    fun aNewFigureOfTheSpaceLeftTellsOfAFileWritten() {
        assertTrue(CameraListUpdates.hasCaptured(idle, idle.copy(spaceLeft = 2218)))
        assertFalse("nothing written", CameraListUpdates.hasCaptured(idle, idle.copy(isOn = false)))
        assertFalse("its first figure, on connecting", CameraListUpdates.hasCaptured(CameraPresence(isOn = true), idle))
        assertFalse("forgotten with the link", CameraListUpdates.hasCaptured(idle, CameraPresence()))
    }

    @Test
    fun aListOnScreenIsReadWhileTheWifiIsJoined() {
        assertEquals(ListUpdate.READ, next())
        assertEquals("the camera need not be linked", ListUpdate.READ, next(camera = CameraPresence()))
        assertEquals("once more after the reading under way", ListUpdate.READ, next(isReading = true))
        assertEquals("the first clip on an empty card", ListUpdate.READ, next(hasFiles = false))
    }

    @Test
    fun theFirstReadingIsLeftToTheTabsOpening() {
        assertEquals(ListUpdate.NONE, next(hasFiles = false, isReading = true))
        assertEquals(ListUpdate.NONE, next(hasFiles = false, isJoined = false))
    }

    @Test
    fun aLostWifiIsJoinedAgainForACameraThatIsOn() {
        assertEquals(ListUpdate.JOIN_WIFI, next(isJoined = false))
        assertEquals("not for one that is off", ListUpdate.NONE, next(camera = CameraPresence(), isJoined = false))
        assertEquals("nor after a try that failed", ListUpdate.NONE, next(mayJoin = false, isJoined = false))
        assertEquals("nor while it is being joined", ListUpdate.NONE, next(isJoining = true, isJoined = false))
        assertEquals("nor while its name is being asked for", ListUpdate.NONE, next(isReading = true, isJoined = false))
    }

    @Test
    fun directControlOverWifiKeepsTheFilePort() {
        val looked = CameraListUpdates.next(idle.copy(isFilePortTaken = true), true, false, false, true) {
            throw AssertionError("the network is not looked at")
        }
        assertEquals(ListUpdate.NONE, looked)
    }
}
