package com.open360.core.control

import com.open360.core.ble.CameraMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The camera's zoom, in hundredths: 100 is 1x. A GO 3S keeps any value from 100 up and holds one
 * for its video modes and one for its photo modes. In the modes that use it, 150 framed 1.26 to
 * 1.35 times tighter and 200 1.66 to 1.94 times, by field of view; at 300 the photo was far
 * tighter than three times and blurred, so nothing past 2x is offered.
 */
object CameraZoom {
    val choices: List<Int> = listOf(100, 150, 200)

    /**
     * Whether what the camera records in [mode] is cropped by its zoom. In the other modes it
     * takes the zoom and reports it back, but frames the picture the same, so none is offered.
     */
    fun isUsedIn(mode: CameraMode): Boolean = when (mode) {
        CameraMode.VIDEO, CameraMode.LOOP_RECORDING, CameraMode.PHOTO,
        CameraMode.INTERVAL_PHOTO, CameraMode.STARLAPSE -> true
        CameraMode.FREEFRAME_PRO, CameraMode.TIMESHIFT, CameraMode.TIMELAPSE,
        CameraMode.SLOW_MOTION, CameraMode.HDR_PHOTO -> false
    }

    /** "1x", "1.5x", "2x". */
    fun label(zoom: Int): String {
        val tenths = (zoom + 5) / 10
        return if (tenths % 10 == 0) "${tenths / 10}x" else "${tenths / 10}.${tenths % 10}x"
    }
}

/** [zoom] is what the camera last reported, null until it has. */
data class CameraZoomState(
    val zoom: Int? = null,
    val busy: Boolean = false,
    val notice: String? = null
)

/** Reads the zoom of the mode the camera is in and changes it, showing what the camera then reports. */
class CameraZoomController(
    private val client: CameraSettingsClient,
    private val scope: CoroutineScope
) {
    private val _state = MutableStateFlow(CameraZoomState())
    val state: StateFlow<CameraZoomState> = _state.asStateFlow()

    private var job: Job? = null

    /** Reads the zoom again, as when the preview opens or the camera changes mode. */
    fun load() {
        job?.cancel()
        _state.update { it.copy(busy = false, notice = null) }
        job = scope.launch {
            val zoom = client.readZoom()
            _state.update { it.copy(zoom = zoom) }
        }
    }

    /** Ignored while another change is on its way, and for the zoom the camera already has. */
    fun choose(zoom: Int) {
        val current = _state.value
        if (current.busy || zoom == current.zoom) return
        job?.cancel()
        _state.update { it.copy(busy = true, notice = null) }
        job = scope.launch {
            val outcome = client.writeZoom(zoom)
            val (now, notice) = when (outcome) {
                is WriteOutcome.Kept -> zoom to null
                is WriteOutcome.Changed -> {
                    val kept = (outcome.value as? CameraValue.Number)?.value?.toInt()
                    kept to "The camera kept the zoom at ${kept?.let(CameraZoom::label) ?: "its own value"}."
                }
                is WriteOutcome.Refused -> current.zoom to "The camera refused the zoom."
                WriteOutcome.Unconfirmed -> current.zoom to "Sent, but the camera did not confirm the zoom."
                WriteOutcome.NoAnswer -> current.zoom to "The camera did not answer."
                WriteOutcome.Invalid -> current.zoom to "That zoom cannot be sent."
            }
            _state.update { it.copy(zoom = now, busy = false, notice = notice) }
        }
    }

    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }

    /** Forgets what was shown, as when the preview is left or the camera goes. */
    fun close() {
        job?.cancel()
        job = null
        _state.value = CameraZoomState()
    }
}

/** A mode's shooting settings as one line for the preview, such as "4K · 30 fps · UltraWide". */
object ShootingSummary {
    private val shown = listOf(
        ShootingSetting.RESOLUTION, ShootingSetting.FRAME_RATE,
        ShootingSetting.PHOTO_RATIO, ShootingSetting.PHOTO_FORMAT,
        ShootingSetting.FIELD_OF_VIEW
    )

    /** Null when [rows] hold none of the settings shown. A value the menu does not offer is left out. */
    fun line(rows: List<ShootingRow>): String? {
        val parts = shown.mapNotNull { setting -> rows.firstOrNull { it.setting == setting && it.selected >= 0 }?.value }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}
