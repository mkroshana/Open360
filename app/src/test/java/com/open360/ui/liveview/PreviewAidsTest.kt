package com.open360.ui.liveview

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewAidsTest {

    @Test
    fun appliesWhenTimerSetInPhotoModeAndIdle() {
        assertTrue(selfTimerApplies(3, isPhotoMode = true, isBusy = false, shutterEnabled = true))
        assertTrue(selfTimerApplies(10, isPhotoMode = true, isBusy = false, shutterEnabled = true))
    }

    @Test
    fun doesNotApplyWithTimerOff() {
        assertFalse(selfTimerApplies(0, isPhotoMode = true, isBusy = false, shutterEnabled = true))
        assertFalse(selfTimerApplies(-1, isPhotoMode = true, isBusy = false, shutterEnabled = true))
    }

    @Test
    fun doesNotApplyInVideoModes() {
        assertFalse(selfTimerApplies(5, isPhotoMode = false, isBusy = false, shutterEnabled = true))
    }

    @Test
    fun doesNotApplyWhileBusy() {
        assertFalse(selfTimerApplies(5, isPhotoMode = true, isBusy = true, shutterEnabled = true))
    }

    @Test
    fun doesNotApplyWhenShutterCannotBeUsed() {
        assertFalse(selfTimerApplies(5, isPhotoMode = true, isBusy = false, shutterEnabled = false))
    }
}
