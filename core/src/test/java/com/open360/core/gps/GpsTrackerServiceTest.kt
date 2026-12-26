package com.open360.core.gps

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Test

class GpsTrackerServiceTest {

    @Test
    fun thePhonesNotificationIsNotCountedAsSilent() {
        listOf(null, NotificationManager.IMPORTANCE_LOW).forEach {
            assertEquals(
                NotificationManager.IMPORTANCE_DEFAULT,
                GpsTrackerService.phoneChannelImportance(existing = null, replaced = it)
            )
        }
    }

    @Test
    fun whatTheUserHadSetForItIsKept() {
        listOf(
            NotificationManager.IMPORTANCE_NONE,
            NotificationManager.IMPORTANCE_MIN,
            NotificationManager.IMPORTANCE_HIGH
        ).forEach {
            assertEquals(it, GpsTrackerService.phoneChannelImportance(existing = null, replaced = it))
            // The next time the service starts, with the channel used before gone
            assertEquals(it, GpsTrackerService.phoneChannelImportance(existing = it, replaced = null))
        }
    }
}
