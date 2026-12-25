package com.open360.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LowWindowTest {

    /** A window with the gesture bar at its lower edge and [atTheSides] taken by the cutout or Android's buttons. */
    private fun of(width: Double, height: Double, atTheSides: Int = 0) =
        LowWindow.of(DpSize(width.dp, height.dp), PaddingValues(start = atTheSides.dp, top = 24.dp, bottom = 24.dp))

    @Test
    fun phonesOnTheirSideHaveOne() {
        assertNotNull(of(997.3, 448.0))
        assertNotNull(of(800.0, 360.0))
        assertNotNull(of(640.0, 360.0))
        // The first with Android's smallest display size, and a small one with a large one
        assertNotNull(of(1172.4, 527.1))
        assertNotNull(of(568.0, 320.0))
    }

    @Test
    fun uprightPhonesAndTabletsDoNot() {
        assertNull(of(448.0, 997.3))
        assertNull(of(360.0, 640.0))
        assertNull(of(527.1, 1172.4))
        assertNull(of(800.0, 1280.0))
        assertNull(of(1280.0, 800.0))
        assertNull(of(960.0, 600.0))
    }

    @Test
    fun itHasToBeBothWideAndLow() {
        // Half of the screen of a phone on its side, and of a tablet's
        assertNull(of(490.0, 448.0))
        assertNull(of(632.0, 800.0))
        // The upper half of a tablet's
        assertNotNull(of(1280.0, 392.0))
    }

    @Test
    fun theEdges() {
        assertNotNull(of(560.0, 599.9))
        assertNull(of(559.9, 599.9))
        assertNull(of(560.0, 600.0))
        // Not known yet
        assertNull(LowWindow.of(DpSize.Unspecified, PaddingValues()))
    }

    @Test
    fun itGoesByWhatAndroidLeavesOfTheWidth() {
        val window = of(997.3, 448.0, atTheSides = 52)!!
        assertEquals(945.3f, window.width.value, 0.01f)
        assertEquals(448.dp, window.height)
        assertEquals(24.dp, window.gestureBar)
        // Whether it is a low one does not depend on them
        assertNotNull(of(640.0, 360.0, atTheSides = 100))
    }

    @Test
    fun theControlsLeaveTheTabsEnoughOfANarrowWindow() {
        assertEquals(196.dp, of(997.3, 448.0, atTheSides = 52)!!.controlsWidth)
        assertEquals(172f, of(800.0, 360.0, atTheSides = 52)!!.controlsWidth.value, 0.1f)
        assertEquals(160.dp, of(640.0, 360.0, atTheSides = 52)!!.controlsWidth)
        assertEquals(196.dp, of(1280.0, 400.0)!!.controlsWidth)
    }

    @Test
    fun theCamerasNameHasMoreOfAWideWindow() {
        assertEquals(302.5f, of(997.3, 448.0, atTheSides = 52)!!.nameWidth.value, 0.1f)
        assertEquals(240.dp, of(800.0, 360.0, atTheSides = 52)!!.nameWidth)
        assertEquals(240.dp, of(640.0, 360.0, atTheSides = 52)!!.nameWidth)
    }

    @Test
    fun whatStandsBesideAndWhatIsLeftOutGoesByTheRoom() {
        val large = of(997.3, 448.0, atTheSides = 52)!!
        assertTrue(large.toolbarBeside)
        assertTrue(large.fileButtonsBeside(fontScale = 1f))
        assertFalse("larger words need the room", large.fileButtonsBeside(fontScale = 1.15f))
        assertFalse(large.isTight(fontScale = 1f))
        assertTrue("larger words need the height", large.isTight(fontScale = 2f))
        // The cutout at one side and Android's three buttons at the other
        val withButtons = of(997.3, 448.0, atTheSides = 100)!!
        assertFalse(withButtons.toolbarBeside)
        assertFalse(withButtons.fileButtonsBeside(fontScale = 1f))

        val small = of(800.0, 360.0, atTheSides = 52)!!
        assertFalse(small.toolbarBeside)
        assertTrue(small.summaryBesideZoom(fontScale = 1f))
        assertFalse("larger words need the room", small.summaryBesideZoom(fontScale = 1.15f))
        assertFalse(small.fileButtonsBeside(fontScale = 1f))
        assertTrue(small.isTight(fontScale = 1f))
        assertFalse(of(640.0, 360.0, atTheSides = 52)!!.summaryBesideZoom(fontScale = 1f))
    }
}
