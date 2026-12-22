package com.open360.ui.footage

/** What the rest of the app sees of the camera that its list of files depends on. */
data class CameraPresence(
    /** Linked and answering. */
    val isOn: Boolean = false,
    /** Recording or taking a photo, or starting or stopping one. */
    val isCapturing: Boolean = false,
    /** The seconds or photos left on its card, given anew once a recording or photo has been written. */
    val spaceLeft: Int? = null,
    /** Direct control over Wi-Fi has its file port, which takes one link at a time. */
    val isFilePortTaken: Boolean = false
)

/** What the app does by itself to bring the camera's list up to date. */
enum class ListUpdate { NONE, READ, JOIN_WIFI }

/** The decisions behind showing new clips without Refresh, kept apart from the view model so they can be tested. */
object CameraListUpdates {

    /**
     * How long after a recording or photo ends its file is taken to be on the camera's list. A GO 3S
     * named the saved clip 1.1 s after the app saw the recording end, 0.7 s after giving the time left.
     */
    const val SAVING_MS = 2_000L

    /**
     * Whether a recording or photo has just ended. The space left tells it of a photo taken with the
     * camera's own button, and of a long clip being written for some time after the recording's end.
     * It also changes with the camera's mode, which costs one reading more.
     */
    fun hasCaptured(before: CameraPresence, now: CameraPresence): Boolean =
        (before.isCapturing && !now.isCapturing) ||
            (before.spaceLeft != null && now.spaceLeft != null && before.spaceLeft != now.spaceLeft)

    /**
     * What to do about a list that is on screen. An empty one is first read, and the Wi-Fi joined for
     * it, when the tab is opened. For one with files the Wi-Fi is joined again when it has been lost,
     * but only if the camera is on, as Android shows its own search for it. [isJoined] looks for the
     * camera's network and binds the app to it.
     */
    fun next(
        camera: CameraPresence,
        hasFiles: Boolean,
        isReading: Boolean,
        isJoining: Boolean,
        mayJoin: Boolean,
        isJoined: () -> Boolean
    ): ListUpdate = when {
        camera.isFilePortTaken || isJoining || (isReading && !hasFiles) -> ListUpdate.NONE
        isJoined() -> ListUpdate.READ
        hasFiles && camera.isOn && mayJoin && !isReading -> ListUpdate.JOIN_WIFI
        else -> ListUpdate.NONE
    }
}
