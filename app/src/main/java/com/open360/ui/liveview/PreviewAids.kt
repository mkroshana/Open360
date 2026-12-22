package com.open360.ui.liveview

import android.content.Context
import androidx.core.content.edit
import com.open360.core.control.SelfTimer

/** What the preview shows besides the picture; each aid is quiet and optional. */
data class PreviewAidsUi(
    val gridOn: Boolean = false,
    /**
     * The camera's zoom in hundredths (100 is 1x). Null until it reports one, and in a mode that
     * does not use it; then no control is shown.
     */
    val zoom: Int? = null,
    val zoomBusy: Boolean = false,
    val zoomEnabled: Boolean = true,
    val zoomNotice: String? = null,
    /** The mode's shooting settings as one line, such as "4K · 30 fps · UltraWide". */
    val settingsLine: String? = null,
    /** Seconds still to go before the self-timer takes the photo, null when nothing is counting. */
    val countdownSeconds: Int? = null
)

/** The preview aids the owner switched on, kept across runs. */
class PreviewAidPreferences(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var gridEnabled: Boolean
        get() = prefs.getBoolean(KEY_GRID_ENABLED, false)
        set(value) {
            prefs.edit { putBoolean(KEY_GRID_ENABLED, value) }
        }

    /** Seconds; a stored value that is not one of [SelfTimer.choices] reads as 0 (off). */
    var selfTimerSeconds: Int
        get() = prefs.getInt(KEY_SELF_TIMER_SECONDS, 0).takeIf { it in SelfTimer.choices } ?: 0
        set(value) {
            prefs.edit { putInt(KEY_SELF_TIMER_SECONDS, value) }
        }

    private companion object {
        const val PREFS_NAME = "open360_ui_prefs"
        const val KEY_GRID_ENABLED = "preview_grid_enabled"
        const val KEY_SELF_TIMER_SECONDS = "self_timer_seconds"
    }
}

/**
 * Whether a tap on the shutter starts the self-timer rather than capturing at once: a timer is
 * set, the camera is in a photo mode, the shutter can be used, and nothing is recording,
 * starting, stopping or being taken.
 */
fun selfTimerApplies(
    seconds: Int,
    isPhotoMode: Boolean,
    isBusy: Boolean,
    shutterEnabled: Boolean
): Boolean = seconds > 0 && isPhotoMode && !isBusy && shutterEnabled
