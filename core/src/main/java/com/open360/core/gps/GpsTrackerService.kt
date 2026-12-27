package com.open360.core.gps

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.open360.core.ble.GpsRemoteBleManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground Service that keeps GPS fixes arriving and the camera link alive when the phone
 * display is off or the app is in the background. It runs for as long as the camera is
 * connected, and while it is looked for, and has to be started while the app is on screen.
 *
 * The fixes come from CameraViewModel's GpsTrackerEngine: a running location service is what
 * lets the app receive them, and start them again, while it is not on screen. The processor is
 * held awake only while the camera is answering; while it is off nothing needs to run on time.
 */
class GpsTrackerService : Service() {

    companion object {
        private const val TAG = "GpsTrackerService"
        // The phone's channel. Android counts a channel of low importance as silent, and a phone can
        // be set not to show those on its lock screen, where the shutter button is needed most, so
        // this one is of default importance and has no sound instead.
        private const val CHANNEL_ID = "open360_camera_connection"
        // The watch's channel, and up to 0.3.0 the phone's: of low importance, which an app cannot
        // raise once the channel is there
        private const val LOW_CHANNEL_ID = "open360_gps_tracking_channel"
        private const val NOTIFICATION_ID = 2001
        private const val NOTIFICATION_TITLE = "Camera Connected"

        const val ACTION_START_TRACKING = "com.mkroshana.open360.action.START_GPS_TRACKING"
        const val ACTION_STOP_TRACKING = "com.mkroshana.open360.action.STOP_GPS_TRACKING"
        const val ACTION_SET_HOLD_AWAKE = "com.mkroshana.open360.action.SET_HOLD_AWAKE"
        const val ACTION_SET_TEXT = "com.mkroshana.open360.action.SET_TEXT"
        const val ACTION_REFRESH_FOREGROUND = "com.mkroshana.open360.action.REFRESH_FOREGROUND"
        const val ACTION_SET_CONTENT = "com.mkroshana.open360.action.SET_CONTENT"
        const val ACTION_SHUTTER = "com.mkroshana.open360.action.SHUTTER"
        const val EXTRA_HOLD_AWAKE = "hold_awake"
        const val EXTRA_TEXT = "text"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ACTION = "action"
        const val EXTRA_COUNT_FROM = "count_from"

        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_MS = 3 * 60 * 60 * 1000L

        /** Starts the service, its notification reading [title] over [text]. */
        fun start(context: Context, holdAwake: Boolean, title: String, text: String) {
            val intent = Intent(context, GpsTrackerService::class.java).apply {
                action = ACTION_START_TRACKING
                putExtra(EXTRA_HOLD_AWAKE, holdAwake)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
            }
            context.startForegroundService(intent)
        }

        /** Holds the processor awake, or lets it sleep, while the service is running. */
        fun setHoldAwake(context: Context, holdAwake: Boolean) {
            val intent = Intent(context, GpsTrackerService::class.java).apply {
                action = ACTION_SET_HOLD_AWAKE
                putExtra(EXTRA_HOLD_AWAKE, holdAwake)
            }
            context.startService(intent)
        }

        /** Changes the running service's notification to read [title] over [text]. */
        fun setText(context: Context, title: String, text: String) {
            val intent = Intent(context, GpsTrackerService::class.java).apply {
                action = ACTION_SET_TEXT
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
            }
            context.startService(intent)
        }

        /**
         * Changes the running service's notification to [title] over [text], with a button
         * reading [action] that works the camera's shutter (none when null), and counting up
         * from the wall-clock time [countFromMs] while a recording runs (null when none does).
         */
        fun setContent(context: Context, title: String, text: String, action: String?, countFromMs: Long?) {
            val intent = Intent(context, GpsTrackerService::class.java).apply {
                this.action = ACTION_SET_CONTENT
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
                action?.let { putExtra(EXTRA_ACTION, it) }
                countFromMs?.let { putExtra(EXTRA_COUNT_FROM, it) }
            }
            context.startService(intent)
        }

        /**
         * What the notification's shutter button does; set by whoever holds the camera link for
         * as long as it can act on it.
         */
        @Volatile
        var onShutterAction: (() -> Unit)? = null

        /**
         * Told when Android has not let the service into the foreground, as it may not with the
         * app off screen: the service has then stopped. Set by whoever starts it.
         */
        @Volatile
        var onRefused: (() -> Unit)? = null

        /** Re-applies the foreground service types (e.g. adding health when watch HR turns on). */
        fun refreshServiceTypes(context: Context, text: String) {
            val intent = Intent(context, GpsTrackerService::class.java).apply {
                action = ACTION_REFRESH_FOREGROUND
                putExtra(EXTRA_TEXT, text)
            }
            context.startService(intent)
        }

        /**
         * Adds to the service's notification before it is shown, given the notification's ID
         * and the intent that opens the app. The watch app makes it an ongoing activity, which
         * the watch shows on its face and leads back to the app from.
         */
        @Volatile
        var decorateNotification: ((Context, NotificationCompat.Builder, Int, PendingIntent) -> Unit)? = null

        /**
         * Foreground service types added to location, read each time the service starts. The
         * watch app adds health while it reads the watch's heart rate, which Android only lets
         * it do with the screen off from a service of that type.
         */
        @Volatile
        var extraServiceTypes: () -> Int = { 0 }

        fun stop(context: Context) {
            val intent = Intent(context, GpsTrackerService::class.java).apply {
                action = ACTION_STOP_TRACKING
            }
            context.startService(intent)
        }

        /**
         * The importance of the phone's channel, given its own ([existing], null until it is first
         * made) and that of the low one it replaces ([replaced], null when there is none). Any
         * other than low was set by the user, who may have switched the notification off, and is
         * kept: also each later time the service starts, as Android lowers a channel made again
         * with less.
         */
        internal fun phoneChannelImportance(existing: Int?, replaced: Int?): Int = when {
            existing != null -> existing
            replaced == null || replaced == NotificationManager.IMPORTANCE_LOW -> NotificationManager.IMPORTANCE_DEFAULT
            else -> replaced
        }
    }

    // The watch shows its notification on its face as an ongoing activity, which low importance does for
    private val onWatch by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_WATCH) }
    private val channelId get() = if (onWatch) LOW_CHANNEL_ID else CHANNEL_ID

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var bleManager: GpsRemoteBleManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockRenewJob: Job? = null
    private var inForeground = false

    // What the notification last showed besides its text, kept so a change of text alone, or of
    // the service's types, leaves the rest as it is
    private var shownTitle = NOTIFICATION_TITLE
    private var shownAction: String? = null
    private var shownCountFromMs: Long? = null
    private var showsCamera = false

    inner class LocalBinder : Binder() {
        val service: GpsTrackerService get() = this@GpsTrackerService
    }

    private val binder = LocalBinder()

    fun attachBleManager(manager: GpsRemoteBleManager) {
        this.bleManager = manager
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_TRACKING -> {
                shownTitle = intent.getStringExtra(EXTRA_TITLE) ?: NOTIFICATION_TITLE
                startForegroundTracking(intent.getStringExtra(EXTRA_TEXT).orEmpty())
                if (inForeground) holdAwake(intent.getBooleanExtra(EXTRA_HOLD_AWAKE, true))
            }
            ACTION_SET_HOLD_AWAKE -> {
                // Sent before the service was heard to be refused, it would be held for nothing
                if (inForeground) holdAwake(intent.getBooleanExtra(EXTRA_HOLD_AWAKE, true))
            }
            ACTION_SET_TEXT -> {
                shownTitle = intent.getStringExtra(EXTRA_TITLE) ?: NOTIFICATION_TITLE
                if (inForeground) {
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification(intent.getStringExtra(EXTRA_TEXT).orEmpty()))
                }
            }
            ACTION_SET_CONTENT -> {
                showsCamera = true
                shownTitle = intent.getStringExtra(EXTRA_TITLE) ?: NOTIFICATION_TITLE
                shownAction = intent.getStringExtra(EXTRA_ACTION)
                shownCountFromMs = if (intent.hasExtra(EXTRA_COUNT_FROM)) intent.getLongExtra(EXTRA_COUNT_FROM, 0L) else null
                if (inForeground) {
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification(intent.getStringExtra(EXTRA_TEXT).orEmpty()))
                }
            }
            ACTION_SHUTTER -> {
                // A tap that arrives after the service has stopped starts it again: nothing to do
                if (inForeground) onShutterAction?.invoke() else stopSelf()
            }
            ACTION_REFRESH_FOREGROUND -> {
                startForegroundTracking(intent.getStringExtra(EXTRA_TEXT).orEmpty())
            }
            ACTION_STOP_TRACKING -> {
                stopForegroundTracking()
                // Not when it has been started again meanwhile, as when a link is let go of to look
                // for the camera anew: Android ends an app whose service stops before that start
                stopSelf(startId)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    /**
     * Takes the service into the foreground, or applies its types again. With the app off screen
     * Android can let the service start and still refuse it this, as on a watch whose phone has
     * just linked to the camera. The service then stops, which Android allows as the call counts
     * as made, and the app goes on without it.
     */
    private fun startForegroundTracking(text: String) {
        val notification = buildNotification(text)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or extraServiceTypes()
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // One in the foreground already stays there as it is
            Log.w(TAG, "Not let into the foreground: ${e.message}")
            if (inForeground) return
            stopSelf()
            onRefused?.invoke()
            return
        }

        inForeground = true
        Log.i(TAG, "GpsTrackerService started foreground tracking")
    }

    /**
     * With the display off the phone lets the processor sleep between fixes. That stalls the
     * keep-alive the camera needs every 2 s and the GPS sent to it, so while the camera is
     * answering it is held awake.
     */
    private fun holdAwake(hold: Boolean) {
        if (!hold) {
            if (wakeLock?.isHeld == true) Log.i(TAG, "Letting the processor sleep")
            releaseWakeLock()
            return
        }
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Open360:CameraLink")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        if (!lock.isHeld) Log.i(TAG, "Holding the processor awake")
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        wakeLockRenewJob?.cancel()
        wakeLockRenewJob = serviceScope.launch {
            while (isActive) {
                delay(WAKE_LOCK_RENEW_MS)
                lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }
    }

    private fun stopForegroundTracking() {
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        inForeground = false
        shownTitle = NOTIFICATION_TITLE
        shownAction = null
        shownCountFromMs = null
        showsCamera = false
        Log.i(TAG, "GpsTrackerService stopped foreground tracking")
    }

    private fun releaseWakeLock() {
        wakeLockRenewJob?.cancel()
        wakeLockRenewJob = null
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val importance = if (onWatch) {
            NotificationManager.IMPORTANCE_LOW
        } else {
            phoneChannelImportance(
                existing = nm.getNotificationChannel(channelId)?.importance,
                replaced = nm.getNotificationChannel(LOW_CHANNEL_ID)?.importance
            )
        }
        val channel = NotificationChannel(channelId, "Camera Connection", importance).apply {
            description = "Shown while Open360 looks for the camera or is connected to it and sending it GPS"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
        if (onWatch) return
        try {
            nm.deleteNotificationChannel(LOW_CHANNEL_ID)
        } catch (e: SecurityException) {
            // Refused while a running service still shows its notification on it
            Log.w(TAG, "Could not delete the notification channel used before", e)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            // The app's own launcher screen, so the phone and watch apps each open themselves
            packageManager.getLaunchIntentForPackage(packageName) ?: Intent().setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, channelId)
            .setContentTitle(shownTitle)
            .setContentText(text)
            .setSmallIcon(com.open360.core.R.drawable.ic_open360_mark)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        // Without a sound a change of the phone's could still light up its sleeping display
        if (!onWatch) builder.setSilent(true)
        // A recording's time is counted by the notification itself, from when it started
        val countFrom = shownCountFromMs
        if (countFrom != null) {
            builder.setUsesChronometer(true).setWhen(countFrom).setShowWhen(true)
        } else if (showsCamera) {
            builder.setShowWhen(false)
        }
        shownAction?.let { label ->
            // Sent to this service, so the button works with the phone locked and the app off screen
            val shutter = PendingIntent.getService(
                this,
                1,
                Intent(this, GpsTrackerService::class.java).setAction(ACTION_SHUTTER),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(com.open360.core.R.drawable.ic_open360_mark, label, shutter)
        }
        // The camera's state and the button are shown on the lock screen too
        if (showsCamera) builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        decorateNotification?.invoke(this, builder, NOTIFICATION_ID, pendingIntent)
        return builder.build()
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseWakeLock()
        serviceScope.cancel()
    }
}
