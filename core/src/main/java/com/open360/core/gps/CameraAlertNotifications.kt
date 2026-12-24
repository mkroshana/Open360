package com.open360.core.gps

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import com.open360.ui.camera.CameraAlert
import com.open360.ui.camera.CameraAlertMessage

/**
 * Notifications for what the camera raises while the app is not on screen: a low battery, a
 * storage problem, a high temperature, or its link ending during a recording. They are on a
 * channel of their own, which makes a sound, apart from the quiet one that shows the link.
 */
object CameraAlertNotifications {

    private const val TAG = "CameraAlerts"
    private const val CHANNEL_ID = "open360_camera_alerts"
    private const val FIRST_ID = 2100

    /** Shows [message], replacing an earlier one of the same kind. Tapping it opens the app. */
    fun post(context: Context, message: CameraAlertMessage) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Camera Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Low battery, storage problems, overheating and a camera link lost while recording"
            }
        )
        val openApp = PendingIntent.getActivity(
            context,
            0,
            context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent().setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(message.title)
            .setContentText(message.text)
            .setSmallIcon(com.open360.core.R.drawable.ic_open360_mark)
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            manager.notify(id(message.alert), notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Could not show the alert ${message.alert}", e)
        }
    }

    /** Takes down the alert of one kind, once it no longer holds. */
    fun cancel(context: Context, alert: CameraAlert) {
        context.getSystemService(NotificationManager::class.java)?.cancel(id(alert))
    }

    /** Takes down every alert, as when the app comes on screen and shows the camera itself. */
    fun cancelAll(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        CameraAlert.entries.forEach { manager.cancel(id(it)) }
    }

    private fun id(alert: CameraAlert) = FIRST_ID + alert.ordinal
}
