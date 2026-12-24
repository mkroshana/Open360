package com.open360.ui.liveview

import com.open360.ui.liveview.LiveViewPlace.FULLSCREEN
import com.open360.ui.liveview.LiveViewPlace.SIDEWAYS_FULLSCREEN
import com.open360.ui.liveview.LiveViewPlace.TAB
import com.open360.ui.liveview.LiveViewPlace.UPRIGHT_TAB
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun theTabStaysUprightWhileThereIsNothingToShow() {
        assertEquals(UPRIGHT_TAB, place(status = LiveViewStatus.IDLE))
        assertEquals(UPRIGHT_TAB, place(status = LiveViewStatus.IDLE, sideways = true))
    }

    @Test
    fun theOtherTabsTurnWithThePhone() {
        assertEquals(TAB, place(tabShown = false, status = LiveViewStatus.IDLE, sideways = true))
    }

    @Test
    fun onceLeftTheAppStaysUprightOnEveryTab() {
        assertEquals(UPRIGHT_TAB, place(left = true, sideways = true))
        assertEquals(UPRIGHT_TAB, place(left = true, sideways = true, tabShown = false, status = LiveViewStatus.IDLE))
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

    @Test
    fun aPhoneIsTurnedOnceItHasBeenHeldUpright() {
        for (side in listOf(90, 270)) {
            val watch = TurnWatch()
            assertFalse(watch.onReading(side, 0))
            assertFalse(watch.onReading(45, 200))
            assertFalse(watch.onReading(2, 400))
            assertFalse(watch.onReading(359, 1200))
            assertFalse(watch.onReading(45, 1400))
            assertTrue(watch.onReading(side, 1600))
        }
    }

    @Test
    fun aShakingPhoneIsNotTurned() {
        val watch = TurnWatch()
        listOf(90, 10, 95, 350, 270, 0, 180, 5, 90).forEachIndexed { i, degrees ->
            assertFalse("reading $i", watch.onReading(degrees, i * 200L))
        }
    }

    @Test
    fun lyingFlatOrUpsideDownIsNeitherUprightNorOnItsSide() {
        val watch = TurnWatch()
        assertFalse(watch.onReading(-1, 0))
        assertFalse(watch.onReading(180, 1000))
        assertFalse(watch.onReading(90, 2000))
        assertFalse(watch.onReading(0, 3000))
        assertFalse(watch.onReading(-1, 4000))
        assertFalse(watch.onReading(180, 5000))
        // Held upright before it was laid flat, so taking it up on its side is a turn
        assertTrue(watch.onReading(90, 6000))
    }

    @Test
    fun aSlightTiltIsNotATurn() {
        val watch = TurnWatch()
        watch.onReading(0, 0)
        assertFalse(watch.onReading(30, 1000))
        assertFalse(watch.onReading(59, 2000))
        assertTrue(watch.onReading(60, 3000))
        assertFalse(watch.onReading(301, 4000))
        assertTrue(watch.onReading(300, 5000))
    }
}
