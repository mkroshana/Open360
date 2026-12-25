package com.open360.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp

/**
 * A wide and low window, as a phone's is on its side. The app's bars, one above the other, would leave
 * its tabs hardly any height, so there they stand at its sides, and the tabs reach down to its lower
 * edge, the last [gestureBar] of which is under Android's gesture bar. [width] is what the camera's
 * cutout and Android's buttons leave of the window's.
 */
data class LowWindow(val width: Dp, val height: Dp, val gestureBar: Dp) {

    /** The recording controls take less of a narrow window, whose tabs are then as wide as on a small phone held upright. */
    val controlsWidth: Dp get() = (width * 0.23f).coerceIn(160.dp, 196.dp)

    /** What the camera's name may take of the status bar's one row, so that its battery is in sight beside it. */
    val nameWidth: Dp get() = (width * 0.32f).coerceAtLeast(240.dp)

    /** Live View's picture is larger with its toolbar beside it than under it in one row. */
    val toolbarBeside: Boolean get() = width >= 900.dp

    /** That one row has room for the mode's settings beside the zoom, if the words are not larger than usual. */
    fun summaryBesideZoom(fontScale: Float): Boolean = width >= 700.dp && fontScale <= 1f

    /** A file's buttons have room beside its name, if the words are not larger than usual. */
    fun fileButtonsBeside(fontScale: Float): Boolean = width >= 940.dp && fontScale <= 1f

    /** There is no height for what is only there to look at. Larger words take more of it. */
    fun isTight(fontScale: Float): Boolean = height < 300.dp + 100.dp * fontScale

    companion object {
        /**
         * The [window] as a low one, null when it is not: lower than a tablet's is on its side, and wide
         * enough that the bars at its sides leave its tabs as much as the smallest phones have upright.
         * [bars] is what the cutout and Android's own bars take at the window's edges.
         */
        fun of(window: DpSize, bars: PaddingValues): LowWindow? {
            if (!(window.width >= 560.dp && window.height < 600.dp)) return null
            val atTheSides = bars.calculateLeftPadding(LayoutDirection.Ltr) + bars.calculateRightPadding(LayoutDirection.Ltr)
            return LowWindow(window.width - atTheSides, window.height, bars.calculateBottomPadding())
        }
    }
}

/** What the gesture bar covers of a tab: nothing in any other window, where the app's own bars are there. */
internal val LowWindow?.underGestureBar: Dp get() = this?.gestureBar ?: 0.dp

/** In a [lowWindow] keeps what a tab shows to a width that reads well, in the middle between the bars. */
internal fun Modifier.fitWidth(lowWindow: LowWindow?, maxWidth: Dp = 600.dp): Modifier =
    if (lowWindow == null) this else fillMaxWidth().wrapContentWidth().widthIn(max = maxWidth).fillMaxWidth()

/** In a [lowWindow] lets what fills a tab be scrolled, as it may not fit there. */
internal fun Modifier.scrollIfLow(lowWindow: LowWindow?, state: ScrollState): Modifier =
    if (lowWindow == null) this else verticalScroll(state).padding(bottom = lowWindow.gestureBar)

/** In a [lowWindow] keeps a bottom sheet beside the camera's cutout, which is at a side of a phone on its side. */
@Composable
internal fun Modifier.besideCutout(lowWindow: LowWindow?): Modifier =
    if (lowWindow == null) this else windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))

/**
 * For the bars at a low window's sides, which do not get wider with their words: these grow with
 * Android's font size only as far as they fit.
 */
@Composable
internal fun WordsThatFit(content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides if (density.fontScale > 1.3f) Density(density.density, 1.3f) else density,
        content = content
    )
}
