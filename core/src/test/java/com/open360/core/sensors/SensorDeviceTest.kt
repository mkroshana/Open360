package com.open360.core.sensors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SensorDeviceTest {

    private val strap = SensorDevice("C4:11:22:33:44:01", "Strap", setOf(SensorKind.HEART_RATE))

    @Test
    fun testAnEntrySavedByAnEarlierVersionIsStillRead() {
        assertEquals(
            SensorDevice("A0:11:22:33:44:03", "Pedals", setOf(SensorKind.POWER, SensorKind.CADENCE), randomAddress = null),
            SensorDevice.fromEntry("A0:11:22:33:44:03|Pedals|POWER,CADENCE")
        )
    }

    @Test
    fun testASensorWhoseKindOfAddressIsNotKnownIsSavedAsBefore() {
        assertEquals("C4:11:22:33:44:01|Strap|HEART_RATE", strap.toEntry())
    }

    @Test
    fun testTheKindOfAddressIsSavedAndReadAgain() {
        for (random in listOf(true, false, null)) {
            val device = strap.copy(randomAddress = random)
            assertEquals(device, SensorDevice.fromEntry(device.toEntry()))
        }
    }

    @Test
    fun testANameWithTheSeparatorInItDoesNotBreakTheEntry() {
        val device = strap.copy(name = "Strap|2", randomAddress = true)
        assertEquals(device.copy(name = "Strap 2"), SensorDevice.fromEntry(device.toEntry()))
    }

    @Test
    fun testAnEntryThatIsNotOneIsLeftOut() {
        assertNull(SensorDevice.fromEntry(""))
        assertNull(SensorDevice.fromEntry("C4:11:22:33:44:01|Strap"))
        assertNull(SensorDevice.fromEntry("C4:11:22:33:44:01|Strap|HEART_RATE|RANDOM|MORE"))
    }
}
