package com.open360.ui.camera

import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.open360.core.ble.CameraMode
import com.open360.ui.theme.EaseOutCubic
import com.open360.ui.theme.rememberReducedMotion
import kotlin.math.roundToInt

/**
 * The scroll of a row of mode chips, on the recording bar and in the full-screen Live View, or of a
 * [vertical] one at the window's side: [state] goes on the row and [chip] on each of its chips.
 */
@Stable
internal class ModeRowScroll(private val vertical: Boolean = false) {
    val state = ScrollState(initial = 0)

    // Each chip's left edge and width along the row's content, which scrolling leaves alone. In a
    // vertical row, here and below, its top and its height
    private val chips = mutableMapOf<CameraMode, Pair<Int, Int>>()
    private var placedWidth = 0

    fun chip(mode: CameraMode): Modifier = Modifier.onPlaced {
        val at = it.positionInParent()
        chips[mode] = if (vertical) at.y.roundToInt() to it.size.height else at.x.roundToInt() to it.size.width
    }

    /** Glides [mode]'s chip to the middle of the row, or puts it there at once in a row of a new width. */
    suspend fun centre(mode: CameraMode?, rowWidth: Int, isRtl: Boolean, reducedMotion: Boolean) {
        val glide = rowWidth == placedWidth && !reducedMotion
        placedWidth = rowWidth
        if (mode == null || rowWidth == 0) return
        // The chosen chip's text gets bolder, so its place is only right by the next frame
        withFrameNanos {}
        val (left, width) = chips[mode] ?: return
        val start = if (isRtl && !vertical) rowWidth + state.maxValue - left - width else left
        val target = modeRowScrollTarget(start, width, rowWidth, state.maxValue)
        if (glide) state.animateScrollTo(target, tween(250, easing = EaseOutCubic)) else state.scrollTo(target)
    }
}

/**
 * Keeps the camera's mode in the middle of its row, clear of the ends. It moves the row only when
 * the mode or the row's width changes, so the user's own scrolling stays. The Video modes and the
 * Photo modes each have a scroll of their own, so neither opens where the other was left.
 */
@Composable
internal fun rememberModeRowScroll(
    photoModes: Boolean,
    shownMode: CameraMode?,
    vertical: Boolean = false
): ModeRowScroll {
    val reducedMotion = rememberReducedMotion()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val row = remember(photoModes) { ModeRowScroll(vertical) }
    val rowWidth = row.state.viewportSize
    LaunchedEffect(row, shownMode, rowWidth) { row.centre(shownMode, rowWidth, isRtl, reducedMotion) }
    return row
}

/**
 * The scroll that puts a chip in the middle of the mode row, or as near as the row's ends allow.
 * Zero while either size is not yet known.
 */
internal fun modeRowScrollTarget(chipStart: Int, chipWidth: Int, viewportWidth: Int, maxScroll: Int): Int {
    if (chipWidth <= 0 || viewportWidth <= 0) return 0
    return (chipStart + chipWidth / 2 - viewportWidth / 2).coerceIn(0, maxScroll.coerceAtLeast(0))
}
