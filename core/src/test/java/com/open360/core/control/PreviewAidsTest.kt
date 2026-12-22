package com.open360.core.control

import com.open360.core.ble.CameraMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PreviewAidsTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** A camera that keeps the zoom it is sent, or [kept] when that is set. */
    private class ZoomCamera(var zoom: Int = 100, var kept: Int? = null, var answers: Boolean = true) : CameraCommandChannel {
        override val maxReplyBodyBytes: Int? = 221
        val sent = ArrayList<Int>()

        override suspend fun request(commandCode: Int, payload: ByteArray, timeoutMs: Long): CameraReply? {
            sent += commandCode
            if (!answers) return null
            return when (commandCode) {
                CameraOptionCodec.CMD_SET_ZOOM -> {
                    zoom = kept ?: CameraOptionCodec.parseZoomReply(payload)!!
                    CameraReply(200, ByteArray(0))
                }
                CameraOptionCodec.CMD_GET_ZOOM -> CameraReply(200, CameraOptionCodec.setZoomRequest(zoom))
                else -> CameraReply(400, ByteArray(0))
            }
        }
    }

    @Test
    fun zoomIsWorded() {
        assertEquals(listOf("1x", "1.5x", "2x"), CameraZoom.choices.map(CameraZoom::label))
        assertEquals("1.3x", CameraZoom.label(130))
        assertEquals("3x", CameraZoom.label(300))
    }

    @Test
    fun theZoomIsUsedOnlyInTheModesTheCameraCropsIn() {
        val used = setOf(
            CameraMode.VIDEO, CameraMode.LOOP_RECORDING, CameraMode.PHOTO,
            CameraMode.INTERVAL_PHOTO, CameraMode.STARLAPSE
        )
        val ignored = setOf(
            CameraMode.FREEFRAME_PRO, CameraMode.TIMESHIFT, CameraMode.TIMELAPSE,
            CameraMode.SLOW_MOTION, CameraMode.HDR_PHOTO
        )
        // A new mode has to be put on one side on purpose
        assertEquals(CameraMode.entries.toSet(), used + ignored)
        used.forEach { assertTrue(it.label, CameraZoom.isUsedIn(it)) }
        ignored.forEach { assertFalse(it.label, CameraZoom.isUsedIn(it)) }
    }

    @Test
    fun theZoomIsReadAndAChoiceIsShownAsTheCameraReportsIt() = runTest {
        val camera = ZoomCamera(zoom = 130)
        val controller = CameraZoomController(CameraSettingsClient { camera }, backgroundScope)

        controller.load()
        runCurrent()
        assertEquals(CameraZoomState(zoom = 130), controller.state.value)

        controller.choose(200)
        assertTrue(controller.state.value.busy)
        runCurrent()
        assertEquals(CameraZoomState(zoom = 200), controller.state.value)
        assertEquals(200, camera.zoom)
    }

    @Test
    fun aZoomTheCameraDoesNotKeepIsSaid() = runTest {
        val camera = ZoomCamera(zoom = 100, kept = 100)
        val controller = CameraZoomController(CameraSettingsClient { camera }, backgroundScope)
        controller.load()
        runCurrent()

        controller.choose(150)
        runCurrent()
        assertEquals(CameraZoomState(zoom = 100, notice = "The camera kept the zoom at 1x."), controller.state.value)
        controller.dismissNotice()
        assertNull(controller.state.value.notice)
    }

    @Test
    fun theZoomAlreadySetIsNotSentAgain() = runTest {
        val camera = ZoomCamera(zoom = 150)
        val controller = CameraZoomController(CameraSettingsClient { camera }, backgroundScope)
        controller.load()
        runCurrent()
        val before = camera.sent.size

        controller.choose(150)
        runCurrent()
        assertEquals(before, camera.sent.size)
    }

    @Test
    fun aCameraThatDoesNotAnswerLeavesTheZoomAsItWas() = runTest {
        val camera = ZoomCamera(zoom = 100)
        val controller = CameraZoomController(CameraSettingsClient { camera }, backgroundScope)
        controller.load()
        runCurrent()

        camera.answers = false
        controller.choose(200)
        runCurrent()
        assertEquals(CameraZoomState(zoom = 100, notice = "The camera did not answer."), controller.state.value)

        controller.close()
        assertEquals(CameraZoomState(), controller.state.value)
    }

    @Test
    fun aModesSettingsMakeOneLine() {
        val video = listOf(
            ShootingRow(ShootingSetting.RESOLUTION, "4K", listOf("4K", "2.7K"), 0),
            ShootingRow(ShootingSetting.FRAME_RATE, "30 fps", listOf("30 fps"), 0),
            ShootingRow(ShootingSetting.FILTER, "Flat", listOf("Standard", "Flat"), 1),
            ShootingRow(ShootingSetting.FIELD_OF_VIEW, "UltraWide", listOf("UltraWide"), 0)
        )
        assertEquals("4K \u00B7 30 fps \u00B7 UltraWide", ShootingSummary.line(video))

        val photo = listOf(
            ShootingRow(ShootingSetting.PHOTO_RATIO, "4:3", listOf("4:3"), 0),
            ShootingRow(ShootingSetting.PHOTO_FORMAT, "JPG + DNG", listOf("JPG", "JPG + DNG"), 1),
            ShootingRow(ShootingSetting.FIELD_OF_VIEW, "Other", listOf("UltraWide"), -1)
        )
        // A value the menu does not offer is left out
        assertEquals("4:3 \u00B7 JPG + DNG", ShootingSummary.line(photo))
        assertNull(ShootingSummary.line(emptyList()))
        assertNull(ShootingSummary.line(listOf(ShootingRow(ShootingSetting.FILTER, "Flat", listOf("Flat"), 0))))
    }

    @Test
    fun theSelfTimerIsWorded() {
        assertEquals(listOf("Off", "3 s", "5 s", "10 s"), SelfTimer.choices.map(SelfTimer::label))
    }

    @Test
    fun theCountdownCountsWholeSecondsAndThenFiresOnce() = runTest {
        val countdown = ShutterCountdown(backgroundScope)
        var fired = 0
        countdown.start(3) { fired++ }
        assertEquals(3, countdown.secondsLeft.value)
        advanceTimeBy(1001)
        assertEquals(2, countdown.secondsLeft.value)
        advanceTimeBy(1000)
        assertEquals(1, countdown.secondsLeft.value)
        assertEquals(0, fired)
        advanceTimeBy(1000)
        assertNull(countdown.secondsLeft.value)
        assertEquals(1, fired)
        assertFalse(countdown.isCounting)
    }

    @Test
    fun aCancelledCountdownDoesNotFire() = runTest {
        val countdown = ShutterCountdown(backgroundScope)
        var fired = 0
        countdown.start(5) { fired++ }
        advanceTimeBy(2500)
        countdown.cancel()
        assertNull(countdown.secondsLeft.value)
        advanceTimeBy(10_000)
        assertEquals(0, fired)

        // And another can be started afterwards
        countdown.start(3) { fired++ }
        advanceTimeBy(3001)
        assertEquals(1, fired)
    }

    @Test
    fun aSecondStartWhileCountingIsIgnoredAndOffFiresAtOnce() = runTest {
        val countdown = ShutterCountdown(backgroundScope)
        val fired = ArrayList<String>()
        countdown.start(3) { fired += "first" }
        countdown.start(3) { fired += "second" }
        advanceTimeBy(3001)
        assertEquals(listOf("first"), fired)

        countdown.start(0) { fired += "now" }
        assertEquals(listOf("first", "now"), fired)
        assertNull(countdown.secondsLeft.value)
    }
}
