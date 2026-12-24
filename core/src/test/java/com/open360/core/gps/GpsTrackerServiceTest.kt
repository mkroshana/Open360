package com.open360.core.gps

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Test

class GpsTrackerServiceTest {

    @Test
    fun thePhonesNotificationIsNotCountedAsSilent() {
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, GpsTrackerService.phoneChannelImportance(replaced = null))
        assertEquals(
            NotificationManager.IMPORTANCE_DEFAULT,
            GpsTrackerService.phoneChannelImportance(replaced = NotificationManager.IMPORTANCE_LOW)
        )
    }

    @Test
    fun whatTheUserHadSetForItIsKept() {
        listOf(
            NotificationManager.IMPORTANCE_NONE,
            NotificationManager.IMPORTANCE_MIN,
            NotificationManager.IMPORTANCE_HIGH
        ).forEach { assertEquals(it, GpsTrackerService.phoneChannelImportance(replaced = it)) }
    }
}
