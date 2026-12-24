package com.open360.ui.liveview

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect

/** Where Live View is shown, which on a phone goes by the way it is held. */
internal enum class LiveViewPlace(val isFullscreen: Boolean) {
    /** On its tab, and the app turns with the phone. */
    TAB(isFullscreen = false),

    /** On its tab, and the app stays upright however the phone is held. */
    UPRIGHT_TAB(isFullscreen = false),

    /** Full screen until it is left, opened with its button. */
    FULLSCREEN(isFullscreen = true),

    /** Full screen for as long as the phone is on its side. */
    SIDEWAYS_FULLSCREEN(isFullscreen = true)
}

/**
 * Where Live View belongs. On a phone on its side the app's bars leave hardly any height for the
 * picture, so there it is shown full screen, unless a sheet or dialog it would hide is open
 * ([covered]). With nothing to show yet, and after full screen has been [left], the app stays
 * upright instead. A tablet has the room, and part of a split screen does not turn, so both are
 * left alone ([onPhone] is false).
 */
internal fun liveViewPlace(
    onPhone: Boolean,
    sideways: Boolean,
    tabShown: Boolean,
    status: LiveViewStatus,
    openedWithButton: Boolean,
    covered: Boolean,
    left: Boolean
): LiveViewPlace = when {
    openedWithButton -> LiveViewPlace.FULLSCREEN
    !onPhone -> LiveViewPlace.TAB
    left || (tabShown && status == LiveViewStatus.IDLE) -> LiveViewPlace.UPRIGHT_TAB
    sideways && tabShown && !covered -> LiveViewPlace.SIDEWAYS_FULLSCREEN
    else -> LiveViewPlace.TAB
}

/** Live View's [place], and what to call when full screen is left with one of its own buttons. */
internal class LiveViewTurning(val place: LiveViewPlace, val onLeft: () -> Unit)

/** Gives Live View its place by the way the phone is held, and keeps the app upright where it is to stay so. */
@Composable
internal fun rememberLiveViewTurning(
    liveView: LiveViewUiState,
    tabShown: Boolean,
    covered: Boolean
): LiveViewTurning {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val configuration = LocalConfiguration.current
    val onPhone = configuration.smallestScreenWidthDp < TABLET_WIDTH_DP && activity?.isInMultiWindowMode == false
    val sideways = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    // Full screen was left while the phone may still be on its side, so it only comes back once the
    // phone is turned again
    var left by rememberSaveable { mutableStateOf(false) }

    val place = liveViewPlace(
        onPhone = onPhone,
        sideways = sideways,
        tabShown = tabShown,
        status = liveView.status,
        openedWithButton = liveView.isFullscreen,
        covered = covered,
        left = left
    )
    if (place == LiveViewPlace.UPRIGHT_TAB) KeepUpright(activity)
    if (left) {
        // With auto-rotate off Android offers its rotate button only to an app that does not ask to
        // be upright, so stop asking as soon as the screen stays upright without it
        LaunchedEffect(sideways) {
            if (!sideways && !context.mayTurnSideways()) left = false
        }
        OnTurnedSideways { left = false }
    }
    return LiveViewTurning(place, onLeft = { left = onPhone })
}

/** Keeps the app upright. Lint advises against that for the sake of large screens, but this is only for a phone's. */
@SuppressLint("SourceLockedOrientationActivity")
@Composable
private fun KeepUpright(activity: Activity?) {
    DisposableEffect(activity) {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
}

/** Whether Android would show the app sideways: auto-rotate is on, or its rotate button was last used that way. */
private fun Context.mayTurnSideways(): Boolean {
    val autoRotate = Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 1) != 0
    val rotation = Settings.System.getInt(contentResolver, Settings.System.USER_ROTATION, Surface.ROTATION_0)
    return autoRotate || rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
}

/** Calls [onTurned] when the phone, held upright, is turned on its side while the app is on screen. */
@Composable
private fun OnTurnedSideways(onTurned: () -> Unit) {
    val context = LocalContext.current
    val currentOnTurned by rememberUpdatedState(onTurned)
    LifecycleStartEffect(context) {
        val watch = TurnWatch()
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (watch.onReading(orientation, SystemClock.elapsedRealtime())) currentOnTurned()
            }
        }
        listener.enable()
        onStopOrDispose { listener.disable() }
    }
}

/**
 * Works out from an [OrientationEventListener]'s readings when a phone that was held upright is
 * turned on its side: 0 is upright, 90 and 270 are its sides, and -1 is lying flat. Upright counts
 * after half a second, as the shaking of a vehicle swings the readings of a phone mounted on it.
 */
internal class TurnWatch {
    private var uprightSinceMs: Long? = null
    private var wasUpright = false

    /** Takes the next reading, and tells whether it finds the phone turned. */
    fun onReading(degrees: Int, nowMs: Long): Boolean {
        // A reading comes only when the angle changes, so the last one held until this one
        uprightSinceMs?.let { if (nowMs - it >= UPRIGHT_FOR_MS) wasUpright = true }
        val isUpright = degrees in 0..30 || degrees >= 330
        uprightSinceMs = if (isUpright) uprightSinceMs ?: nowMs else null
        return wasUpright && (degrees in 60..120 || degrees in 240..300)
    }

    private companion object {
        const val UPRIGHT_FOR_MS = 500L
    }
}

/** From this smallest width on, Android counts a screen as a tablet's. */
private const val TABLET_WIDTH_DP = 600
