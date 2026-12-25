package com.open360.ui.liveview

import com.open360.ui.liveview.LiveViewPlace.FULLSCREEN
import com.open360.ui.liveview.LiveViewPlace.SIDEWAYS_FULLSCREEN
import com.open360.ui.liveview.LiveViewPlace.TAB
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveViewTurningTest {

    /** Live View running on its tab, on a phone held upright, unless said otherwise. */
    private fun place(
        onPhone: Boolean = true,
        sideways: Boolean = false,
        tabShown: Boolean = true,
        status: LiveViewStatus = LiveViewStatus.STREAMING,
        openedWithButton: Boolean = false,
        covered: Boolean = false,
        left: Boolean = false
    ) = liveViewPlace(onPhone, sideways, tabShown, status, openedWithButton, covered, left)

    @Test
    fun aPhoneOnItsSideShowsItFullScreen() {
        assertEquals(TAB, place())
        assertEquals(SIDEWAYS_FULLSCREEN, place(sideways = true))
    }

    @Test
    fun connectingAndErrorsAreShownThereToo() {
        (LiveViewStatus.entries - LiveViewStatus.IDLE).forEach {
            assertEquals(it.name, SIDEWAYS_FULLSCREEN, place(sideways = true, status = it))
        }
    }

    @Test
    fun itStaysOnItsTabWhileThereIsNothingToShow() {
        assertEquals(TAB, place(status = LiveViewStatus.IDLE))
        assertEquals(TAB, place(status = LiveViewStatus.IDLE, sideways = true))
    }

    @Test
    fun theOtherTabsAreNotHidden() {
        assertEquals(TAB, place(tabShown = false, sideways = true))
    }

    @Test
    fun onceLeftItStaysOnItsTab() {
        LiveViewStatus.entries.forEach {
            assertEquals(it.name, TAB, place(left = true, sideways = true, status = it))
        }
    }

    @Test
    fun theButtonOpensItHoweverThePhoneIsHeld() {
        assertEquals(FULLSCREEN, place(openedWithButton = true))
        assertEquals(FULLSCREEN, place(openedWithButton = true, sideways = true))
        assertEquals(FULLSCREEN, place(openedWithButton = true, sideways = true, left = true))
    }

    @Test
    fun anOpenSheetIsNotHidden() {
        assertEquals(TAB, place(sideways = true, covered = true))
    }

    @Test
    fun aTabletAndASplitScreenAreLeftAlone() {
        assertEquals(TAB, place(onPhone = false, sideways = true))
        assertEquals(TAB, place(onPhone = false, sideways = true, status = LiveViewStatus.IDLE))
        assertEquals(FULLSCREEN, place(onPhone = false, openedWithButton = true))
    }
}
