package com.open360.ui.liveview

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay

/** Where Live View is shown, which on a phone goes by the way it is held. */
internal enum class LiveViewPlace(val isFullscreen: Boolean) {
    /** On its tab. */
    TAB(isFullscreen = false),

    /** Full screen until it is left, opened with its button. */
    FULLSCREEN(isFullscreen = true),

    /** Full screen for as long as the phone is on its side. */
    SIDEWAYS_FULLSCREEN(isFullscreen = true)
}

/**
 * Where Live View belongs. Once there is something to show, a phone on its side shows it full screen,
 * unless a sheet or dialog it would hide is open ([covered]), or full screen has been [left] and the
 * phone not been turned since. A tablet has the room on its tab, and part of a split screen does not
 * turn, so both are left alone ([onPhone] is false).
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
    onPhone && sideways && tabShown && status != LiveViewStatus.IDLE && !covered && !left ->
        LiveViewPlace.SIDEWAYS_FULLSCREEN
    else -> LiveViewPlace.TAB
}

/** Live View's [place], and what to call when full screen is left with one of its own buttons. */
internal class LiveViewTurning(val place: LiveViewPlace, val onLeft: () -> Unit)

/** Gives Live View its place by the way the phone is held. */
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
    // Full screen was left, so on a phone on its side it only comes back once the screen has been
    // upright and is turned again
    var left by rememberSaveable { mutableStateOf(false) }
    if (left) {
        LaunchedEffect(sideways) {
            if (!sideways) {
                delay(UPRIGHT_FOR_MS)
                left = false
            }
        }
    }

    val place = liveViewPlace(
        onPhone = onPhone,
        sideways = sideways,
        tabShown = tabShown,
        status = liveView.status,
        openedWithButton = liveView.isFullscreen,
        covered = covered,
        left = left
    )
    return LiveViewTurning(place, onLeft = { left = onPhone })
}

/** From this smallest width on, Android counts a screen as a tablet's. */
private const val TABLET_WIDTH_DP = 600

/**
 * How long the screen has to be upright to count. A tall picture is full screen upright however the
 * phone is held, and the screen turns as soon as that is left, which is no turn of the phone.
 */
private const val UPRIGHT_FOR_MS = 500L
