package com.open360.ui.camera

import com.open360.core.ble.BleCameraState
import com.open360.core.ble.BleConnectionStatus
import com.open360.core.ble.CameraDetails
import com.open360.core.ble.Go2BleProtocol
import com.open360.core.model.CaptureMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraNotificationTest {

    private val none = Go2BleProtocol.SUB_MODE_NONE

    private fun on(
        video: Int = 0,
        photo: Int = none,
        left: Int? = 5652,
        battery: Int? = 84,
        isRecording: Boolean = false
    ) = BleCameraState(
        connectionStatus = BleConnectionStatus.CONNECTED,
        isCameraAwake = true,
        isRecording = isRecording,
        batteryPercent = battery,
        details = CameraDetails(captureSecondsLeft = left, subModes = Go2BleProtocol.SubModes(photo, video))
    )

    private fun content(
        ble: BleCameraState,
        mode: CaptureMode = CaptureMode.VIDEO,
        throughPeer: String? = null,
        movingLink: Boolean = false
    ) = CameraNotificationText.content(ble, mode, ble.isRecording, throughPeer, movingLink)

    @Test
    fun aCameraThatIsOnShowsItsModeWhatIsLeftAndItsBatteryWithTheShutter() {
        val shown = content(on(video = 5))
        assertEquals("Camera Connected", shown.title)
        assertEquals("FreeFrame Video (PRO) · 1 h 34 min left · Battery 84%", shown.text)
        assertEquals("Start Recording", shown.action)
        assertFalse(shown.isRecording)
    }

    @Test
    fun inPhotoModeTheFigureLeftIsPhotos() {
        val shown = content(on(video = none, photo = 0, left = 1105), CaptureMode.PHOTO)
        assertEquals("Photo · 1,105 photos left · Battery 84%", shown.text)
        assertEquals("Take Photo", shown.action)
    }

    @Test
    fun whatTheCameraHasNotReportedIsLeftOut() {
        val shown = content(on(left = null, battery = null))
        assertEquals("Video", shown.text)
    }

    @Test
    fun aRecordingIsCountedAndTheShutterStopsIt() {
        val shown = content(on(video = 0, isRecording = true))
        assertEquals("Recording", shown.title)
        assertEquals("Stop Recording", shown.action)
        assertTrue(shown.isRecording)
    }

    @Test
    fun aPhotoRunIsNamedAndStoppedByItsName() {
        val shown = content(on(video = none, photo = 2, isRecording = true), CaptureMode.PHOTO)
        assertEquals("Interval Photo Running", shown.title)
        assertEquals("Stop Interval Photo", shown.action)
    }

    @Test
    fun whileTheCameraIsBusyThereIsNoShutterAndTheLineSaysWhy() {
        val photo = content(on(video = none, photo = 0).copy(isTakingPhoto = true), CaptureMode.PHOTO)
        assertNull(photo.action)
        assertTrue(photo.text, photo.text.startsWith("Taking Photo... · Photo"))

        val starting = content(on().copy(isCaptureStarting = true))
        assertNull(starting.action)
        assertTrue(starting.text, starting.text.startsWith("Starting... · Video"))

        val stopping = content(on(isRecording = true).copy(isCaptureStopping = true))
        assertNull(stopping.action)
        assertTrue(stopping.text, stopping.text.startsWith("Stopping... · Video"))
    }

    @Test
    fun aCameraThatIsOffOrNotLinkedHasNoShutter() {
        val off = content(BleCameraState(connectionStatus = BleConnectionStatus.CONNECTED))
        assertEquals("Camera Is Off", off.title)
        assertNull(off.action)

        val reconnecting = content(BleCameraState(connectionStatus = BleConnectionStatus.CONNECTING, isReconnecting = true))
        assertEquals("Connecting to Camera", reconnecting.title)
        assertEquals(CameraNotificationText.TEXT_OWN_LINK, reconnecting.text)
        assertNull(reconnecting.action)
    }

    @Test
    fun aCameraThatIsLookedForOrLinkedToIsNotSaidToBeConnected() {
        val scanning = BleCameraState(connectionStatus = BleConnectionStatus.SCANNING)
        for (state in listOf(scanning, scanning.copy(isWaking = true), scanning.copy(isReconnecting = true))) {
            val shown = content(state)
            assertEquals("Looking for Camera", shown.title)
            assertEquals(CameraNotificationText.TEXT_OWN_LINK, shown.text)
            assertNull(shown.action)
        }
        assertEquals("Connecting to Camera", content(BleCameraState(connectionStatus = BleConnectionStatus.CONNECTING)).title)

        val throughWatch = content(scanning, throughPeer = "watch")
        assertEquals("Looking for Camera", throughWatch.title)
        assertEquals("Controlled through Open360 on your watch", throughWatch.text)
    }

    @Test
    fun whileBluetoothIsOffTheNotificationSaysSo() {
        val waiting = BleCameraState(isReconnecting = true, isWaitingForBluetooth = true)
        for (state in listOf(waiting, waiting.copy(isReconnecting = false))) {
            val shown = content(state)
            assertEquals("Bluetooth Is Off", shown.title)
            assertEquals("Turn it on to link to the camera again", shown.text)
            assertNull(shown.action)
        }
    }

    @Test
    fun aCameraLinkedThroughTheOtherDeviceSaysSoAndKeepsTheShutter() {
        val shown = content(on(), throughPeer = "watch")
        assertEquals("Video · 1 h 34 min left · Battery 84% · Through your watch", shown.text)
        assertEquals("Start Recording", shown.action)

        val off = content(BleCameraState(connectionStatus = BleConnectionStatus.CONNECTED), throughPeer = "watch")
        assertEquals("Controlled through Open360 on your watch", off.text)
    }

    @Test
    fun whileTheLinkIsMovedThereIsNoShutterAndARecordingGoesOnCounting() {
        val shown = content(on(isRecording = true), movingLink = true)
        assertEquals("Moving the Link", shown.title)
        assertNull(shown.action)
        assertTrue(shown.isRecording)
    }

    // Alerts

    private fun alerts(vararg states: BleCameraState): List<List<CameraAlert>> {
        val tracker = CameraAlertTracker()
        return states.map { state -> tracker.update(state).map { it.alert } }
    }

    @Test
    fun aLowBatteryIsRaisedOnceAsItStartsToHold() {
        val raised = alerts(on(battery = 21), on(battery = 20), on(battery = 19), on(battery = 21), on(battery = 20))
        assertEquals(
            listOf(emptyList(), listOf(CameraAlert.BATTERY_LOW), emptyList(), emptyList(), listOf(CameraAlert.BATTERY_LOW)),
            raised
        )
    }

    @Test
    fun aLowBatteryOnExternalPowerIsStillRaisedAndSaysHowMuchIsLeft() {
        val tracker = CameraAlertTracker()
        tracker.update(on(battery = 40))
        val raised = tracker.update(on(battery = 20).copy(isCharging = true))
        assertEquals("Camera Battery Low", raised.single().title)
        assertEquals("20% left", raised.single().text)
    }

    @Test
    fun theCamerasOwnLowBatteryWarningIsRaisedWithoutAReading() {
        val tracker = CameraAlertTracker()
        val warned = on(battery = null).let { it.copy(details = it.details.copy(batteryLow = true)) }
        assertEquals("The camera reports a low battery.", tracker.update(warned).single().text)
    }

    @Test
    fun aStorageProblemAndAHighTemperatureAreRaisedOnce() {
        val full = on().let { it.copy(details = it.details.copy(cardState = Go2BleProtocol.CardState.FULL)) }
        val hot = full.copy(details = full.details.copy(temperatureHigh = true))
        val tracker = CameraAlertTracker()
        tracker.update(on())
        val first = tracker.update(full)
        assertEquals("Camera Storage Full", first.single().title)
        assertEquals(listOf(CameraAlert.TEMPERATURE), tracker.update(hot).map { it.alert })
        assertEquals(emptyList<CameraAlertMessage>(), tracker.update(hot))
    }

    @Test
    fun aLinkThatEndsDuringARecordingIsRaised() {
        val raised = alerts(on(isRecording = true), BleCameraState())
        assertEquals(listOf(emptyList(), listOf(CameraAlert.LINK_LOST)), raised)
    }

    @Test
    fun aCameraThatGoesSilentDuringARecordingBeforeItsLinkEndsIsRaised() {
        // What the app holds once the camera has not answered for a while: linked, the camera
        // off and its recording over. The link ends after that
        val silent = BleCameraState(connectionStatus = BleConnectionStatus.CONNECTED)
        val raised = alerts(on(isRecording = true), silent, BleCameraState())
        assertEquals(listOf(emptyList(), emptyList(), listOf(CameraAlert.LINK_LOST)), raised)
    }

    @Test
    fun aCameraThatGoesSilentAndAnswersAgainRaisesNothing() {
        val silent = BleCameraState(connectionStatus = BleConnectionStatus.CONNECTED)
        val raised = alerts(on(isRecording = true), silent, on(), BleCameraState())
        assertEquals(List(4) { emptyList<CameraAlert>() }, raised)
    }

    @Test
    fun aRecordingStoppedOnTheCameraRaisesNothingWhenTheLinkLaterEnds() {
        assertEquals(List(3) { emptyList<CameraAlert>() }, alerts(on(isRecording = true), on(), BleCameraState()))
    }

    @Test
    fun aLinkThatEndsWithNoRecordingRaisesNothing() {
        assertEquals(listOf(emptyList<CameraAlert>(), emptyList()), alerts(on(), BleCameraState()))
    }

    @Test
    fun aLinkThatComesBackByItselfRaisesNothing() {
        val reconnecting = BleCameraState(connectionStatus = BleConnectionStatus.CONNECTING, isReconnecting = true)
        val raised = alerts(on(isRecording = true), reconnecting, on(isRecording = true), BleCameraState())
        // The last drop is a new one, during the recording it joined again
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(CameraAlert.LINK_LOST)), raised)
    }

    @Test
    fun aLinkThatDoesNotComeBackIsRaisedWhenReconnectingGivesUp() {
        val reconnecting = BleCameraState(connectionStatus = BleConnectionStatus.CONNECTING, isReconnecting = true)
        val linkedButSilent = BleCameraState(connectionStatus = BleConnectionStatus.CONNECTED, isReconnecting = true)
        val raised = alerts(on(isRecording = true), reconnecting, linkedButSilent, BleCameraState())
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(CameraAlert.LINK_LOST)), raised)
    }

    @Test
    fun aCameraThatGoesSilentFirstIsRaisedOnlyWhenReconnectingGivesUp() {
        val silent = BleCameraState(connectionStatus = BleConnectionStatus.CONNECTED)
        val reconnecting = BleCameraState(connectionStatus = BleConnectionStatus.CONNECTING, isReconnecting = true)
        val lost = alerts(on(isRecording = true), silent, reconnecting, silent, BleCameraState())
        assertEquals(List(4) { emptyList<CameraAlert>() } + listOf(listOf(CameraAlert.LINK_LOST)), lost)

        val back = alerts(on(isRecording = true), silent, reconnecting, silent, on(), on(isRecording = true))
        assertEquals(List(6) { emptyList<CameraAlert>() }, back)
    }

    @Test
    fun bluetoothThatIsSoonBackRaisesNothing() {
        val waiting = BleCameraState(isReconnecting = true, isWaitingForBluetooth = true)
        val reconnecting = BleCameraState(connectionStatus = BleConnectionStatus.CONNECTING, isReconnecting = true)
        val raised = alerts(on(isRecording = true), waiting, reconnecting, on(), on(isRecording = true))
        assertEquals(List(5) { emptyList<CameraAlert>() }, raised)
    }

    @Test
    fun bluetoothThatStaysOffDuringARecordingIsRaisedOnce() {
        val waiting = BleCameraState(isReconnecting = true, isWaitingForBluetooth = true)
        val stillOff = BleCameraState(isWaitingForBluetooth = true)
        val reconnecting = BleCameraState(connectionStatus = BleConnectionStatus.CONNECTING, isReconnecting = true)
        // Back on in the end, with the camera gone
        val raised = alerts(on(isRecording = true), waiting, stillOff, reconnecting, BleCameraState())
        assertEquals(listOf(emptyList(), emptyList(), listOf(CameraAlert.LINK_LOST), emptyList(), emptyList()), raised)

        val tracker = CameraAlertTracker()
        tracker.update(on(isRecording = true))
        assertEquals(
            "Bluetooth went off. The camera may still be recording, without GPS.",
            tracker.update(stillOff).single().text
        )
        // With nothing being recorded there is nothing to raise
        assertEquals(List(3) { emptyList<CameraAlert>() }, alerts(on(), waiting, stillOff))
    }

    @Test
    fun aLinkTheAppLetsGoOfItselfRaisesNothing() {
        val tracker = CameraAlertTracker()
        tracker.update(on(isRecording = true))
        assertEquals(emptyList<CameraAlertMessage>(), tracker.update(BleCameraState(), linkLossExpected = true))
        assertEquals(emptyList<CameraAlertMessage>(), tracker.update(BleCameraState()))
    }
}
