package com.open360.core.peer

import com.open360.core.ble.BleCameraState
import com.open360.core.ble.BleConnectionStatus

/** A move of the camera link under way, seen from one of the two apps. */
enum class LinkMove {
    TO_OTHER_DEVICE,
    TO_THIS_DEVICE
}

/**
 * Which of the two apps holds the camera link when both are open. The camera is taken to hold one
 * link, so the app without it controls the camera through the one that has it, and does not look
 * for the camera while the other has it.
 */
object LinkSharing {

    private const val OPEN_FOR_MS = 6000L
    private const val OPEN_FOR_WHEN_SELDOM_HEARD_MS = 15_000L
    private const val ANSWER_MS = 1500L

    /**
     * How long the other app counts as open after its last snapshot. It sends one every 2 s to an
     * app it hears from, and only every 10 s otherwise. An app off screen with no link tells it
     * nothing, and one just opened has yet to be answered, so both hear it only that seldom:
     * [tellingForMs] is for how long this app has been telling the other about itself, null while
     * it does not.
     */
    fun openForMs(tellingForMs: Long?): Long =
        if (tellingForMs != null && tellingForMs >= ANSWER_MS) OPEN_FOR_MS else OPEN_FOR_WHEN_SELDOM_HEARD_MS

    /**
     * Whether the camera is controlled through the other app: it holds the link, or is opening one,
     * and this app does not. Not while this app is taking the link over from it ([takingLink]).
     */
    fun isLinkedThrough(own: BleCameraState, peer: PeerSnapshot?, takingLink: Boolean): Boolean =
        peer != null && !takingLink && peer.holdsLink && !own.holdsLink

    /**
     * Whether this app should let go of its link, or stop looking for the camera, as the other app
     * holds it too, which happens when both are opened at about the same time, or when one links
     * again by itself to a camera the other has taken meanwhile. The one further along keeps it,
     * and of two equally far along the phone. A recording keeps its link: a link opened again
     * would join it late and send its GPS from the start a second time.
     */
    fun shouldLetGo(own: BleCameraState, peer: PeerSnapshot?, self: PeerDevice, takingLink: Boolean): Boolean {
        if (peer == null || takingLink || !own.holdsLink || !peer.holdsLink) return false
        if (own.isRecording) return false
        if (peer.camera.isRecording) return true
        val ownProgress = own.linkProgress
        val peerProgress = peer.camera.linkProgress
        if (ownProgress != peerProgress) return ownProgress < peerProgress
        return self == PeerDevice.WATCH
    }

    /**
     * Whether the link on which [camera] is seen can be moved to the other device: the camera is
     * on, and no photo, start or stop is waiting for the camera to confirm it. A recording moves
     * with its GPS stream (StreamHandover).
     */
    fun canMoveLink(camera: BleCameraState): Boolean =
        camera.connectionStatus == BleConnectionStatus.CONNECTED && camera.isCameraAwake &&
            !camera.isCaptureStarting && !camera.isCaptureStopping &&
            !camera.isTakingPhoto && !camera.isWaking && !camera.isReconnecting

    // How far a link has come: 0 only looking for the camera, 2 with the camera answering on it,
    // 1 anywhere between
    private val BleCameraState.linkProgress: Int
        get() = when {
            connectionStatus == BleConnectionStatus.CONNECTED && isCameraAwake -> 2
            connectionStatus == BleConnectionStatus.SCANNING && !isWaking && !isReconnecting -> 0
            else -> 1
        }
}
