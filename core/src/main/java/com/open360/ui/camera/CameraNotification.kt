package com.open360.ui.camera

import com.open360.core.ble.BleCameraState
import com.open360.core.ble.BleConnectionStatus
import com.open360.core.ble.CameraMode
import com.open360.core.model.CaptureMode

/**
 * What the notification shown while the camera is linked or looked for says: a title, a line of
 * status, the shutter's label when the shutter can be used, and whether a recording is running,
 * in which case the notification counts its time.
 */
data class CameraNotificationContent(
    val title: String,
    val text: String,
    val action: String? = null,
    val isRecording: Boolean = false
)

object CameraNotificationText {

    const val TITLE_CONNECTED = "Camera Connected"
    const val TEXT_OWN_LINK = "GPS is sent to the camera while recording"

    /** The title by how far the link to the camera has come, before anything it says itself. */
    fun linkTitle(ble: BleCameraState): String = when {
        ble.connectionStatus == BleConnectionStatus.SCANNING -> "Looking for Camera"
        ble.connectionStatus == BleConnectionStatus.CONNECTING || ble.isReconnecting -> "Connecting to Camera"
        else -> TITLE_CONNECTED
    }

    /**
     * The notification for the camera as the app shows it. [throughPeer] names the other device
     * while the camera is linked through it; [movingLink] is set while the link is being moved.
     */
    fun content(
        ble: BleCameraState,
        currentMode: CaptureMode,
        isRecording: Boolean,
        throughPeer: String?,
        movingLink: Boolean
    ): CameraNotificationContent {
        val linked = ble.connectionStatus == BleConnectionStatus.CONNECTED
        val idleText = throughPeer?.let { "Controlled through Open360 on your $it" } ?: TEXT_OWN_LINK
        if (movingLink) return CameraNotificationContent("Moving the Link", idleText, isRecording = isRecording)
        if (ble.isWaitingForBluetooth) {
            return CameraNotificationContent("Bluetooth Is Off", "Turn it on to link to the camera again")
        }
        if (!linked) return CameraNotificationContent(linkTitle(ble), idleText)
        if (!ble.isCameraAwake) return CameraNotificationContent("Camera Is Off", idleText)

        val mode = CameraMode.inGroup(ble.details.subModes, photo = currentMode == CaptureMode.PHOTO)
        val busy = ble.isTakingPhoto || ble.isCaptureStarting || ble.isCaptureStopping
        val label = CameraStatusText.recordingBarActionLabel(
            currentMode = currentMode,
            shownMode = mode,
            isRecording = isRecording,
            isStarting = ble.isCaptureStarting,
            isStopping = ble.isCaptureStopping,
            isTakingPhoto = ble.isTakingPhoto
        )
        val modeName = mode?.label ?: if (currentMode == CaptureMode.PHOTO) CameraMode.PHOTO.label else CameraMode.VIDEO.label
        val status = listOfNotNull(
            if (busy) label else null,
            modeName,
            left(ble, currentMode),
            ble.batteryPercent?.let { "Battery $it%" }
        ).joinToString(" · ")
        val title = when {
            isRecording && mode?.isPhoto == true -> "${mode.label} Running"
            isRecording -> "Recording"
            else -> TITLE_CONNECTED
        }
        return CameraNotificationContent(
            title = title,
            text = if (throughPeer != null) "$status · Through your $throughPeer" else status,
            action = if (busy) null else label,
            isRecording = isRecording
        )
    }

    /** Recording time left, or photos left in Photo mode, where the camera gives one figure for both. */
    private fun left(ble: BleCameraState, currentMode: CaptureMode): String? {
        val left = ble.details.captureSecondsLeft ?: return null
        return if (currentMode == CaptureMode.PHOTO) {
            "${CameraStatusText.photosLeft(left)} photos left"
        } else {
            CameraStatusText.timeLeftLabel(left)
        }
    }
}

/** Something about the camera worth telling someone who is not looking at the app. */
enum class CameraAlert {
    BATTERY_LOW,
    STORAGE,
    TEMPERATURE,
    LINK_LOST
}

data class CameraAlertMessage(val alert: CameraAlert, val title: String, val text: String)

/**
 * Follows the camera's state on this device's own link and gives the alerts each change raises:
 * a condition is raised when it starts to hold, not for as long as it holds.
 *
 * A link that ends during a recording is raised once it is clear the link is not coming back by
 * itself: at once when it is left disconnected, and when reconnecting gives up otherwise. One that
 * ended because Bluetooth went off is raised once Bluetooth has stayed off for a little. A link
 * that is back, with the camera answering, raises nothing.
 */
class CameraAlertTracker {

    private var last = BleCameraState()
    private var lostWhileRecording = false

    /**
     * The alerts raised by the camera's state becoming [now]. [linkLossExpected] is set while the
     * app itself is letting go of the link, as when it is moved to the other device.
     */
    fun update(now: BleCameraState, linkLossExpected: Boolean = false): List<CameraAlertMessage> {
        val raised = mutableListOf<CameraAlertMessage>()
        val wasLinked = last.connectionStatus == BleConnectionStatus.CONNECTED
        val linked = now.connectionStatus == BleConnectionStatus.CONNECTED

        // A camera switched off or carried out of reach stops answering before its link ends:
        // the app first marks it off, with its recording over, while still linked, and the link
        // ends only after that (seen on a GO 3S, 2026-12-11). Either order is a link lost
        val stillAnswering = linked && now.isCameraAwake
        if (wasLinked && last.isRecording && !stillAnswering && !linkLossExpected) lostWhileRecording = true
        if (lostWhileRecording) {
            if (linked && now.isCameraAwake) {
                lostWhileRecording = false
            } else if (now.connectionStatus == BleConnectionStatus.DISCONNECTED && !now.isReconnecting) {
                lostWhileRecording = false
                raised += CameraAlertMessage(
                    CameraAlert.LINK_LOST,
                    "Camera Link Lost",
                    if (now.isWaitingForBluetooth) {
                        "Bluetooth went off. The camera may still be recording, without GPS."
                    } else {
                        "The camera was recording. It may still be, without GPS."
                    }
                )
            }
        }

        if (isBatteryLow(now) && !isBatteryLow(last)) {
            raised += CameraAlertMessage(
                CameraAlert.BATTERY_LOW,
                "Camera Battery Low",
                now.batteryPercent?.let { "$it% left" } ?: "The camera reports a low battery."
            )
        }
        val storage = CameraStatusText.storageProblem(now.details.cardState)
        if (storage != null && storage != CameraStatusText.storageProblem(last.details.cardState)) {
            raised += CameraAlertMessage(CameraAlert.STORAGE, "Camera Storage $storage", "The camera cannot save recordings.")
        }
        if (now.details.temperatureHigh && !last.details.temperatureHigh) {
            raised += CameraAlertMessage(
                CameraAlert.TEMPERATURE,
                "Camera Is Hot",
                "The camera reports a high temperature and may stop recording."
            )
        }
        last = now
        return raised
    }

    private fun isBatteryLow(state: BleCameraState): Boolean {
        val percent = state.batteryPercent
        // Whether it is on external power does not come into it: a GO 3S in its Action Pod says
        // it is while its own battery runs down
        return state.details.batteryLow || (percent != null && percent <= CameraStatusText.LOW_BATTERY_PERCENT)
    }
}
