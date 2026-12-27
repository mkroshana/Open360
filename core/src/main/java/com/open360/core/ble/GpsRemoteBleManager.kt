package com.open360.core.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import com.open360.core.model.BleWakeStrategy
import com.open360.core.model.Insta360CameraModel
import android.util.Log
import android.view.Display
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.open360.core.control.CameraCommandChannel
import com.open360.core.control.CameraReply
import com.open360.core.gps.GpsSendPacer
import com.open360.core.gps.GpsSendQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

enum class BleConnectionStatus {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED
}

/**
 * What the camera reports about itself besides its battery and recording state. Each value is
 * null until the camera has sent it, and all are forgotten when the link ends.
 */
data class CameraDetails(
    // Recording time left on the storage at the current mode's bitrate, in seconds. In Photo
    // mode the camera gives the photos left here instead.
    val captureSecondsLeft: Int? = null,
    val cardState: Go2BleProtocol.CardState? = null,
    val freeSpaceBytes: Long? = null,
    val totalSpaceBytes: Long? = null,
    val pod: Go2BleProtocol.ChargeBoxStatus? = null,
    // CameraCaptureState of the recording in progress (1 Video, 17 PRO Video), null when idle
    val recordingState: Int? = null,
    // The camera's photo and video sub-modes, which tell whether it is in Photo or Video
    val subModes: Go2BleProtocol.SubModes? = null,
    // Warnings the camera raises itself
    val batteryLow: Boolean = false,
    val temperatureHigh: Boolean = false
)

/**
 * Where getting the camera to accept the wake-up ID stands: not asked, asked, being asked about
 * on the camera's own screen, accepted, or one of the ways it can fail.
 */
enum class WakeUpRegistration {
    NONE,
    CHECKING,
    CONFIRM_ON_CAMERA,
    AUTHORIZED,
    REJECTED,
    TIMED_OUT,
    CAMERA_BUSY,
    NO_ANSWER
}

data class BleCameraState(
    val connectionStatus: BleConnectionStatus = BleConnectionStatus.DISCONNECTED,
    val wakeUpRegistration: WakeUpRegistration = WakeUpRegistration.NONE,
    // Whether the camera itself is answering. A GO 3S that is powered off still accepts a
    // Bluetooth connection, but sends nothing and acts on nothing until it is switched on.
    val isCameraAwake: Boolean = false,
    val isRecording: Boolean = false,
    val isCaptureStarting: Boolean = false,
    val isCaptureStopping: Boolean = false,
    // SystemClock.elapsedRealtime() from which the current recording's GPS is streamed, a little
    // before its first video frame; null when idle
    val gpsStreamStartAtMs: Long? = null,
    // The same, of a recording that is sent no more GPS but may still be running: the camera has
    // stopped answering, its link has ended, or it has not confirmed a stop; null otherwise
    val heldStreamStartAtMs: Long? = null,
    // Photos the camera has answered taking, or refused, on this run of the app: each count goes
    // up once per answer, so a screen can confirm every photo
    val photosTaken: Int = 0,
    val photosFailed: Int = 0,
    // Set from a take-picture command until the camera answers it, which it does once the photo
    // is taken, about 3 s later on a GO 3S
    val isTakingPhoto: Boolean = false,
    // File name of the last video the camera reported saving, e.g. VID_20261012_163049_00_066.mp4.
    // Only known for recordings stopped from the app. Cleared when the next recording starts.
    val lastVideoFile: String? = null,
    // Its length in whole seconds, from the same reply
    val lastVideoSeconds: Int? = null,
    // Set when the camera was already recording as the app connected: how long it had been
    // recording. The clip's first frame is worked back from this, to within about half a second.
    val joinedRecordingSeconds: Int? = null,
    // Set while the link is being opened again by itself: after it dropped soon after the camera
    // started answering, as a GO 3S switched on while linked does, or after it ended before the
    // camera had answered, as one the camera turns away does
    val isReconnecting: Boolean = false,
    // Set once the phone's Bluetooth has gone off with the link up or being opened, until it is
    // back on, when the link is opened again, or has stayed off for too long
    val isWaitingForBluetooth: Boolean = false,
    // Set from Wake Up until the camera answers or the attempt ends, including while the fresh
    // link for it is opened
    val isWaking: Boolean = false,
    // Set once the camera has not answered on the link for a few seconds: it is off, and nothing
    // needs to run until it answers
    val isLinkIdle: Boolean = false,
    // What the clock the camera stamps clips with read when this device's elapsedRealtime was 0,
    // which gives its reading at any moment (CameraClock); null until read on this link, and
    // forgotten once the camera stops answering or the link ends
    val cameraClockAtBootMs: Long? = null,
    // The camera's battery as it last reported it, forgotten once it stops answering or the link ends
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val details: CameraDetails = CameraDetails(),
    val deviceName: String? = null,
    val deviceAddress: String? = null,
    val cameraModel: Insta360CameraModel? = null,
    val reportedDeviceType: String? = null,
    val reportedSerialNumber: String? = null,
    val lastGpsSentTimeMs: Long = 0L,
    val lastError: String? = null,
    val isCameraWifiReady: Boolean = false
) {
    /** Best resolved [Insta360CameraModel] from reported type, advertised name, or serial prefix. */
    val resolvedModel: Insta360CameraModel?
        get() = cameraModel ?: Insta360CameraModel.resolveByIdentity(
            deviceType = reportedDeviceType,
            deviceName = deviceName,
            serialNumber = reportedSerialNumber
        )
}

/**
 * Manages Bluetooth Low Energy (BLE) communication with Insta360 cameras (GO 3 / GO 3S).
 *
 * Implements:
 * - Architecture B (Direct Control): Go2BlePacket framing over BE80/BE81/BE82.
 * - Architecture A fallback: Fixed 9-byte frames over CE80/CE81/CE82.
 * - Wake-up beacon: iBeacon manufacturer advertisement (Apple 0x004c, "ORBIT").
 * - Reliable sequential write queue avoiding Android BLE concurrency collisions.
 */
class GpsRemoteBleManager(
    private val context: Context,
    // Where its work and its waits run; the tests give one whose time they move on themselves
    dispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    companion object {
        private const val TAG = "GpsRemoteBleManager"
        private const val KEEP_ALIVE_INTERVAL_MS = 2000L

        // An awake camera answers every keep-alive. After this long with nothing from it, it
        // is taken to have gone to sleep.
        private const val CAMERA_SILENT_MS = 7000L

        // How long the wake beacon is broadcast for
        private const val WAKE_BEACON_MS = 10_000
        private const val LOW_BATTERY_CLEARED_PERCENT = 20
        private const val CAPTURE_CHANGE_TIMEOUT_MS = 10_000L

        // A photo with no answer by then is no longer shown as being taken. An HDR set takes
        // longer than a single photo, so this allows well over the 3 s a single one took.
        private const val PHOTO_ANSWER_TIMEOUT_MS = 15_000L

        // 10 s of samples. Beyond this the link is not keeping up and the oldest are dropped.
        private const val MAX_QUEUED_GPS_RECORDS = 100

        // Samples are made ten a second, and the camera takes no more than that (GpsSendPacer),
        // so they go out at that rate, a fix's ten together, in messages of as many as the link
        // takes (four at the MTU of 247 a GO 3S takes)
        private const val GPS_SEND_RECORDS_PER_SECOND = 10.0
        private const val GPS_SEND_MAX_BURST = 10

        // A recording's GPS is streamed from before its first frame, so that its first record is
        // older than the camera's clock reading the clip stores, which then places the GPS
        // (CameraClock); Studio leaves out the records before it. On a GO 3S (2026-10-17) the first
        // frame came 1.92 to 2.02 s after the start notice in Video and 0.78 to 0.82 s after it in
        // PRO Video, for app and button starts alike, and the notice about 0.15 s after the app's
        // start command. So a recording started from the app is streamed from its start command,
        // and one started on the camera from its start notice.
        // A start notice this soon after the app's start command was caused by it
        private const val START_COMMAND_NOTICE_WINDOW_MS = 3000L

        // The capture status notification came 1.2 to 1.5 s after the first frame (2026-10-17),
        // and 1.6 to 2.3 s after it before. Used only when a recording is seen without its start notice.
        private const val STREAM_START_BEFORE_CAPTURE_STATUS_MS = 2800L

        val SERVICE_BE80: UUID = UUID.fromString("0000be80-0000-1000-8000-00805f9b34fb")
        val WRITE_BE81: UUID = UUID.fromString("0000be81-0000-1000-8000-00805f9b34fb")
        val NOTIFY_BE82: UUID = UUID.fromString("0000be82-0000-1000-8000-00805f9b34fb")

        val SERVICE_CE80: UUID = UUID.fromString("0000ce80-0000-1000-8000-00805f9b34fb")
        val WRITE_CE81: UUID = UUID.fromString("0000ce81-0000-1000-8000-00805f9b34fb")
        val NOTIFY_CE82: UUID = UUID.fromString("0000ce82-0000-1000-8000-00805f9b34fb")

        // The camera gives the time recorded so far in whole seconds: on the one clip checked, a
        // reply of 5 s came between 5.4 and 6.4 s after the first frame. A recording joined late
        // is streamed from this much further back, so from before its first frame.
        private const val JOINED_RECORDING_STREAM_EXTRA_MS = 1500L

        // Worked back from those whole seconds, a recording's start comes out up to about 2 s later
        // than the one its GPS is streamed from, so this much is allowed (isSameRecording)
        private const val SAME_RECORDING_MARGIN_MS = 3000L

        // How long the camera's Bluetooth is given to answer the wake-up authorization, and
        // then the camera to switch on. With the Insta360 app these took 0.3 s and 2.1 s.
        private const val WAKE_REPLY_MS = 3000L
        private const val WAKE_SWITCH_ON_MS = 8000L

        private const val PREF_WAKE_AUTHORIZATION_ID = "wake_authorization_id"

        private const val PREF_WAKE_SETUP_OFFERED = "wake_setup_offered"
        private const val PREF_WAKE_SETUP_CARD_DISMISSED = "wake_setup_card_dismissed"

        // How long the camera is given to answer an authorization check, and how long its
        // question about a new app is given to be answered on the camera
        private const val AUTHORIZATION_REPLY_MS = 5000L
        private const val AUTHORIZATION_CONFIRM_MS = 60_000L

        // The camera's Wi-Fi name and password, kept from its last answer. A GO 3S answered the
        // request in about a second.
        private const val PREF_CAMERA_WIFI_SSID = "camera_wifi_ssid"
        private const val PREF_CAMERA_WIFI_PASSWORD = "camera_wifi_password"
        private const val WIFI_INFO_REPLY_MS = 5000L

        // A GO 3S switched on while linked sometimes drops the link a few seconds after it starts
        // answering (5, 7 and 23 s seen), and a link opened after that holds. Its Bluetooth stops
        // sending without ending the link, as it always does when the camera is switched off,
        // and the phone gives up on it after the 5 s supervision timeout. A link that drops this
        // soon after the camera started answering on it is opened again by itself, and so is a
        // reconnection that fails, at most this many times in a row (ReconnectPolicy).
        private const val EARLY_DROP_MS = 60_000L
        private const val MAX_AUTO_RECONNECTS = 3
        private const val RECONNECT_DELAY_MS = 1000L

        // How long a link asked for in the app is tried again when it ends before the camera has
        // answered, counted from when the camera was found. One that had another link a moment
        // ago turns new ones away until that has ended, which Android does about 4 s after its
        // app lets go of it, and for up to about 7 s after that.
        private const val CONNECT_TRIES_MS = 15_000L

        // How long the camera is looked for. Android 16 itself cuts an app's scan off after that:
        // one without filters then finds nothing by itself any more.
        private const val SEARCH_MS = 10 * 60_000L

        // A search's second scan, which goes on with the screen off (keepSearching), is begun as
        // soon as the screen is off, which is looked at this often, or after this long, and anew
        // each time it has run for as long
        private const val SCREEN_CHECK_MS = 1000L
        private const val FILTERED_SCAN_MS = 30_000L

        // Bluetooth going off takes the link with it, whatever its age, and it is opened again once
        // Bluetooth is back. Android restarts its Bluetooth within seconds after a fault, so the
        // link counts as lost only after this long without it.
        private const val BLUETOOTH_RESTART_MS = 10_000L

        // How long after that Bluetooth is still waited for: with a recording left running on the
        // camera, until its GPS would go back further than the fixes remembered (10 minutes in
        // all), and otherwise for a minute in all
        private const val BLUETOOTH_WAIT_RECORDING_MS = 590_000L
        private const val BLUETOOTH_WAIT_MS = 50_000L

        // How long the camera is then looked for, and a link to it tried again. A camera whose
        // link was cut turned new ones away for up to about 7 s.
        private const val FIND_AGAIN_MS = 40_000L

        private const val BLUETOOTH_IS_OFF = "Bluetooth is off or not available. Turn it on to find the camera."

        // A camera that is on answers as soon as the link is up. One that has not answered within
        // this long is off, and the link is let go.
        private const val SILENT_LINK_MS = 3000L

        // Android ends a link 4.0 to 4.1 s after the app lets go of it. One opened again within
        // this long may be that same link.
        private const val LINK_LINGERS_MS = 5000L

        // The camera's clock (CameraClock) is read this long after the camera starts answering
        // and after each recording. It is asked for this many times this far apart, across its
        // ticks, and the reading is kept when it is good to this much. Whether it is right shows
        // once GPS time is known, waiting this long at most for a fix.
        private const val CLOCK_SYNC_DELAY_MS = 3000L
        private const val CLOCK_WAIT_FOR_GPS_MS = 120_000L
        private const val CLOCK_READINGS = 24
        private const val CLOCK_READING_INTERVAL_MS = 150L
        private const val CLOCK_LAST_ANSWER_MS = 1000L
        private const val CLOCK_MAX_UNCERTAINTY_MS = 150L

        // A clock further than this from GPS time is set, while nothing is recording. The set is
        // planned this far ahead and written this long before the camera should handle it.
        private const val CLOCK_SET_THRESHOLD_MS = 600L
        private const val CLOCK_SET_LEAD_MS = 400L
        private const val CLOCK_SET_WRITE_AHEAD_MS = 60L
        private const val CLOCK_SET_SETTLE_MS = 1500L

        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /**
         * Whether the recording a camera is found running, which began at about [foundStartAtMs],
         * is the one whose GPS stream, from [streamStartAtMs], was held. The camera makes one at a
         * time, so one that began before it was last heard running the other, at [lastHeardAtMs],
         * is that same one, whatever its count of the time recorded has done since.
         */
        internal fun isSameRecording(foundStartAtMs: Long, streamStartAtMs: Long, lastHeardAtMs: Long): Boolean =
            foundStartAtMs <= maxOf(streamStartAtMs, lastHeardAtMs) + SAME_RECORDING_MARGIN_MS
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val _state = MutableStateFlow(BleCameraState())
    val state: StateFlow<BleCameraState> = _state.asStateFlow()

    @Volatile
    private var activeGatt: BluetoothGatt? = null
    // The camera last linked to, to open its link again
    @Volatile
    private var linkedDevice: BluetoothDevice? = null
    @Volatile
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var sequenceNumber = 1

    private val writeChannel = Channel<ByteArray>(Channel.UNLIMITED)
    @Volatile
    private var pendingWriteAck: CompletableDeferred<Boolean>? = null

    @Volatile
    private var attMtu = 23
    // The search under way, begun and ended on more than one thread
    private val activeScan = AtomicReference<ScanCallback?>(null)
    // Its second scan and its end (keepSearching)
    @Volatile
    private var searchJob: Job? = null
    @Volatile
    private var keepAliveJob: Job? = null
    @Volatile
    private var captureChangeTimeoutJob: Job? = null
    @Volatile
    private var photoTimeoutJob: Job? = null
    @Volatile
    private var startCaptureSeq = -1
    @Volatile
    private var stopCaptureSeq = -1
    // The take-picture command awaiting its answer, which comes once the photo is taken
    @Volatile
    private var takePictureSeq = -1
    @Volatile
    private var lastHeardAtMs = 0L
    @Volatile
    private var captureStatusQuerySeq = -1
    @Volatile
    private var statusOptionsQuerySeq = -1

    // Whether the status requests have gone out on this connection
    @Volatile
    private var statusRequested = false

    // Set by Wake Up: the next connection sends the wake-up packet before anything else
    @Volatile
    private var wakeOnNextConnect = false
    // Set while the Wake-Up set-up is open: its first step waits for the camera to be switched
    // on, which only a link shows, so a link to a camera that is off is held then
    @Volatile
    private var holdLinkWhileOff = false
    @Volatile
    private var wakeInProgress = false
    @Volatile
    private var startCommandAtMs: Long? = null
    // The photo and video sub-modes the camera was last seen in, so a switch to Photo or Video
    // goes back to that one (PRO Video stays PRO Video). 0 is single photo and normal video.
    private data class PendingSubModeWrite(
        val subModes: Go2BleProtocol.SubModes,
        val generation: Long
    )
    private val subModeLock = Any()
    private var subModeGeneration = 0L
    private var lastAppliedSubModeGeneration = 0L
    private var deferredConfirmedSubMode: PendingSubModeWrite? = null
    private val pendingSubModeWrites = HashMap<Int, PendingSubModeWrite>()
    @Volatile
    private var lastPhotoSubMode = 0
    @Volatile
    private var lastVideoSubMode = 0
    @Volatile
    internal var onPacketQueuedForTesting: ((ByteArray) -> Unit)? = null
    private val gpsQueue = GpsSendQueue(MAX_QUEUED_GPS_RECORDS)
    // Completed by the camera's answer to the wake-up authorization
    @Volatile
    private var wakeReply: CompletableDeferred<Boolean>? = null

    // Registering the wake-up ID. The check is matched to its reply by sequence number, a null
    // answer meaning the camera returned an error status; the outcome is the camera's result
    // notification, sent once its question about a new app has been answered on the camera.
    @Volatile
    private var registrationJob: Job? = null
    @Volatile
    private var authorizationCheckSeq = -1
    @Volatile
    private var authorizationCheckReply: CompletableDeferred<Go2BleProtocol.AuthorizationStatus?>? = null
    @Volatile
    private var authorizationOutcome: CompletableDeferred<Go2BleProtocol.AuthorizationResult>? = null
    @Volatile
    private var wakeJob: Job? = null

    // The request for the camera's Wi-Fi details, matched to its reply by sequence number
    @Volatile
    private var wifiInfoQuerySeq = -1
    @Volatile
    private var wifiInfoReply: CompletableDeferred<Go2BleProtocol.WifiInfo?>? = null
    @Volatile
    private var deviceIdentityQuerySeq = -1

    // Requests made through request(), waiting for their reply, by sequence number
    private val commandReplies = ConcurrentHashMap<Int, CompletableDeferred<CameraReply?>>()

    // When the camera first answered on the current link, null until it does and once it has gone
    // silent; and the same kept until the link ends, which decides whether it is opened again
    @Volatile
    private var answeringSinceMs: Long? = null
    @Volatile
    private var lastAnsweringSinceMs: Long? = null
    // When this app last let go of a link, and whether the current one was there before it was
    // opened, so that the camera may have nothing new to say on it (startKeepAlive)
    @Volatile
    private var letGoAtMs = 0L
    @Volatile
    private var linkWasUp = false
    // When the camera was last heard before its recording's GPS was held (holdStream)
    @Volatile
    private var heardBeforeHoldAtMs = 0L

    // GPS time of a moment on the elapsedRealtime clock, from the phone's fixes; null before any
    @Volatile
    private var gpsTimeAt: ((Long) -> Long?)? = null

    // Requests for the camera's clock in flight, by sequence number, with when each was sent,
    // and what their answers gave
    private val clockQueries = ConcurrentHashMap<Int, Long>()
    private val clockAnswers = ConcurrentLinkedQueue<CameraClock.Reading>()
    @Volatile
    private var clockJob: Job? = null

    private val reconnectPolicy = ReconnectPolicy(EARLY_DROP_MS, MAX_AUTO_RECONNECTS)
    @Volatile
    private var reconnectJob: Job? = null
    @Volatile
    private var idleLinkJob: Job? = null

    // Held while a link's end is taken and while Bluetooth starts to be waited for, as the link's
    // callback and Bluetooth going off can tell of the same end at the same moment, and for each
    // step towards linking again (unlessCancelled)
    private val linkLock = Any()

    // What Android says of the phone's Bluetooth, dealt with in order and off the main thread,
    // which closing a link with a Bluetooth that is going away could hold up
    private val bluetoothStates = Channel<Int>(Channel.UNLIMITED)
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            bluetoothStates.trySend(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR))
        }
    }
    // Whether Bluetooth is on, as last heard; taken to be until it is heard to go off
    private val bluetoothOn = MutableStateFlow(true)

    // Both are used only by the write queue worker
    private val gpsPacer = GpsSendPacer(GPS_SEND_RECORDS_PER_SECOND, GPS_SEND_MAX_BURST)
    @Volatile
    private var gpsFlushRetry: Job? = null

    // Placed on the write queue to tell the worker that gpsQueue has records to send
    private val gpsReady = ByteArray(0)

    init {
        // Start write queue worker loop
        scope.launch {
            for (packet in writeChannel) {
                if (packet === gpsReady) {
                    flushGps()
                } else {
                    performGattWrite(packet)
                }
            }
        }
        scope.launch {
            for (state in bluetoothStates) {
                when (state) {
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> onBluetoothOff()
                    BluetoothAdapter.STATE_ON -> onBluetoothOn()
                }
            }
        }
        // Only Android itself can send it; exported, as its Bluetooth may be the one that does
        ContextCompat.registerReceiver(
            context,
            bluetoothReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun nextSeq(): Int = synchronized(subModeLock) {
        var s = sequenceNumber
        sequenceNumber = if (sequenceNumber >= 254) 1 else sequenceNumber + 1
        // A number a request() is still waiting on is skipped, so its reply is not mistaken
        var tries = 1
        while (commandReplies.containsKey(s) && tries < 254) {
            s = sequenceNumber
            sequenceNumber = if (sequenceNumber >= 254) 1 else sequenceNumber + 1
            tries++
        }
        pendingSubModeWrites.remove(s)
        s
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun canScan(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPermission(Manifest.permission.BLUETOOTH_SCAN) && hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun canAdvertise(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            hasPermission(Manifest.permission.BLUETOOTH_ADMIN)
        }
    }

    /**
     * Broadcasts the Apple iBeacon wake-up beacon ("ORBIT" + serial suffix) to wake camera from sleep.
     */
    /**
     * The authorization id sent to wake the camera, or null when none is stored. The camera
     * only wakes for an id it has authorized: one copied from a device it already wakes for, or
     * one it was asked about with [registerWakeUpId] and that was allowed on the camera.
     */
    fun getWakeAuthorizationId(): String? {
        val prefs = context.getSharedPreferences("open360_ble_prefs", Context.MODE_PRIVATE)
        return prefs.getString(PREF_WAKE_AUTHORIZATION_ID, null)?.takeIf { Go2BleProtocol.isValidAuthorizationId(it) }
    }

    /** Stores the wake-up authorization id. Returns false when it is not a valid id. */
    fun saveWakeAuthorizationId(id: String): Boolean {
        if (!Go2BleProtocol.isValidAuthorizationId(id)) return false
        val prefs = context.getSharedPreferences("open360_ble_prefs", Context.MODE_PRIVATE)
        prefs.edit { putString(PREF_WAKE_AUTHORIZATION_ID, id) }
        return true
    }

    fun getSavedSerialSuffix(): String {
        val prefs = context.getSharedPreferences("open360_ble_prefs", Context.MODE_PRIVATE)
        return prefs.getString("camera_serial_suffix", "") ?: ""
    }

    fun saveSerialSuffix(suffix: String) {
        if (suffix.isNotBlank()) {
            val prefs = context.getSharedPreferences("open360_ble_prefs", Context.MODE_PRIVATE)
            prefs.edit { putString("camera_serial_suffix", suffix) }
        }
    }

    @SuppressLint("MissingPermission")
    fun startWakeUpBroadcast(serialSuffix: String? = null, onComplete: (() -> Unit)? = null) {
        val targetSuffix = serialSuffix?.takeIf { it.isNotBlank() } ?: getSavedSerialSuffix()
        if (targetSuffix.isBlank()) return

        if (!canAdvertise()) {
            _state.update { it.copy(lastError = "Open360 is not allowed to use Bluetooth. Allow Nearby Devices for it in the phone's settings.") }
            return
        }

        val advertiser = bluetoothAdapter?.bluetoothLeAdvertiser ?: run {
            _state.update { it.copy(lastError = "Bluetooth is off or not available") }
            return
        }

        val payload = ByteArray(24)
        payload[0] = 0x02
        payload[1] = 0x15
        payload[2] = 0x09
        payload[3] = 'O'.code.toByte()
        payload[4] = 'R'.code.toByte()
        payload[5] = 'B'.code.toByte()
        payload[6] = 'I'.code.toByte()
        payload[7] = 'T'.code.toByte()
        payload[8] = 0x09
        payload[9] = 0xff.toByte()
        payload[10] = 0x0f
        payload[11] = 0x00

        val suffixBytes = targetSuffix.take(6).toByteArray(Charsets.US_ASCII)
        for (i in suffixBytes.indices) {
            payload[12 + i] = suffixBytes[i]
        }
        payload[22] = 0xe4.toByte()
        payload[23] = 0x01

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            // A sleeping camera's scanner is documented as expecting a connectable advertisement
            .setConnectable(true)
            .setTimeout(WAKE_BEACON_MS)
            .build()

        val data = AdvertiseData.Builder()
            .addManufacturerData(0x004c, payload)
            .build()

        advertiser.startAdvertising(settings, data, object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                Log.i(TAG, "Wake-up beacon broadcast started")
                onComplete?.invoke()
            }

            override fun onStartFailure(errorCode: Int) {
                Log.e(TAG, "Wake-up beacon broadcast failed: $errorCode")
                _state.update { it.copy(lastError = "Could not send the wake-up signal (error $errorCode)") }
            }
        })
    }

    /**
     * Scans for the camera and connects via BLE GATT. A link to the camera found that ends before
     * it has answered is opened again, for one that had another link a moment ago and turns new
     * ones away until some seconds after that has ended: for [keepTryingMs] from now, or for
     * [CONNECT_TRIES_MS] from when it is found. It is not looked for again each time, as Android
     * lets an app begin only five scans in 30 s. The search goes on with the screen off, and ends
     * when the camera has not been found within [SEARCH_MS].
     */
    @SuppressLint("MissingPermission")
    fun startScanAndConnect(
        targetSerialSuffix: String? = null,
        preferredModel: Insta360CameraModel? = null,
        keepTryingMs: Long? = null
    ) {
        if (!canScan()) {
            _state.update { it.copy(lastError = "Open360 is not allowed to use Bluetooth. Allow Nearby Devices for it in the phone's settings.") }
            return
        }

        // Android can go on giving a scanner while Bluetooth is off, for its own scanning, and
        // then fails the search
        val scanner = bluetoothAdapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: run {
            _state.update { it.copy(lastError = BLUETOOTH_IS_OFF) }
            return
        }

        val status = _state.value.connectionStatus
        if (status == BleConnectionStatus.CONNECTING || status == BleConnectionStatus.CONNECTED) return
        stopScan()
        // Takes the place of a wait for Bluetooth that has just come back
        synchronized(linkLock) { reconnectJob?.cancel() }
        val keepTryingUntilMs = keepTryingMs?.let { SystemClock.elapsedRealtime() + it }

        _state.update {
            it.copy(
                connectionStatus = BleConnectionStatus.SCANNING,
                isReconnecting = false,
                isWaitingForBluetooth = false,
                lastError = null
            )
        }

        // Scan broadly in low-latency foreground mode and classify in BleScanMatcher so cameras
        // advertising BE80, CE80, AE00, 0x4F47 manufacturer data, or model/iBeacon prefixes are all found.
        val filters = emptyList<ScanFilter>()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                if (activeScan.get() !== this) return
                val device = result?.device ?: return
                val name = device.name ?: result.scanRecord?.deviceName ?: ""
                val serviceUuids = result.scanRecord?.serviceUuids?.map { it.uuid }.orEmpty()
                val mfgData = result.scanRecord?.manufacturerSpecificData
                val manufacturerIds = if (mfgData != null) {
                    List(mfgData.size()) { idx -> mfgData.keyAt(idx) }
                } else {
                    emptyList()
                }
                val match = BleScanMatcher.evaluate(
                    deviceName = name,
                    serviceUuids = serviceUuids,
                    manufacturerIds = manufacturerIds,
                    targetSerialSuffix = targetSerialSuffix
                )

                if (match.isMatch) {
                    // The search may have ended meanwhile, with Bluetooth going off
                    if (!activeScan.compareAndSet(this, null)) return
                    Log.i(TAG, "Found target camera (${match.reason}): $name (${device.address})")
                    searchJob?.cancel()
                    stopScan(this)

                    reconnectPolicy.keepTryingUntil(keepTryingUntilMs ?: (SystemClock.elapsedRealtime() + CONNECT_TRIES_MS))
                    connectGatt(device, name, discoveredModel = match.model ?: preferredModel)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "BLE Scan failed: $errorCode")
                // Told a moment later, when the search may have been stopped or begun anew
                if (!activeScan.compareAndSet(this, null)) return
                searchJob?.cancel()
                wakeOnNextConnect = false
                _state.update {
                    it.copy(
                        connectionStatus = BleConnectionStatus.DISCONNECTED,
                        isWaking = false,
                        lastError = "Could not look for the camera (error $errorCode)"
                    )
                }
            }
        }

        try {
            // Also add broad scan if filters are empty
            activeScan.set(scanCallback)
            searchJob = scope.launch { keepSearching(scanCallback, settings) }
            scanner.startScan(filters, settings, scanCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Exception starting BLE scan", e)
            searchJob?.cancel()
            activeScan.set(null)
            _state.update { it.copy(connectionStatus = BleConnectionStatus.DISCONNECTED, lastError = e.message) }
        }
    }

    /**
     * Keeps [search] going with the screen off, and ends it when the camera has not been found
     * within [SEARCH_MS]. Android pauses a scan without filters while the screen is off, so a
     * camera switched on or brought near meanwhile was only found once the screen was lit again
     * (a watch, 2026-12-27). One with filters goes on, but knows fewer cameras than BleScanMatcher
     * does, so it runs beside the other. It is begun only when it is needed, as Android lets an
     * app begin only five scans in 30 s.
     */
    private suspend fun keepSearching(search: ScanCallback, settings: ScanSettings) {
        withTimeoutOrNull(SEARCH_MS) {
            withTimeoutOrNull(FILTERED_SCAN_MS) { while (isScreenOn()) delay(SCREEN_CHECK_MS) }
            Log.i(TAG, "Looking for the camera with the screen off too")
            while (true) scanWithFilters(search, settings)
        }
        if (!activeScan.compareAndSet(search, null)) return
        Log.i(TAG, "The camera was not found: no longer looking for it")
        stopScan(search)
        disconnect()
    }

    /**
     * Scans for cameras known by [cameraScanFilters] for [FILTERED_SCAN_MS] and gives [search] what
     * it sees. Not for longer, as Android does not tell an app that it refuses a scan for being
     * one too many: the next one is then let through.
     */
    @SuppressLint("MissingPermission")
    private suspend fun scanWithFilters(search: ScanCallback, settings: ScanSettings) {
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) = search.onScanResult(callbackType, result)

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "Not looking for the camera with the screen off for now: error $errorCode")
            }
        }
        try {
            try {
                bluetoothAdapter?.bluetoothLeScanner?.startScan(cameraScanFilters(), settings, callback)
            } catch (e: Exception) {
                // As when Bluetooth is just going off
                Log.w(TAG, "Not looking for the camera with the screen off for now", e)
            }
            delay(FILTERED_SCAN_MS)
        } finally {
            stopScan(callback)
        }
    }

    /** Whether the screen is on as Android counts it for scans: one that is dimmed, as a watch's always-on screen, is not. */
    private fun isScreenOn(): Boolean {
        val displays = (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.displays ?: return true
        return displays.any { it.state == Display.STATE_ON }
    }

    private fun stopScan() {
        searchJob?.cancel()
        activeScan.get()?.let { stopScan(it) }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan(callback: ScanCallback) {
        activeScan.compareAndSet(callback, null)
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: Exception) {}
    }

    /**
     * Sends the keep-alive packet on a timer while connected, once the camera has answered on the
     * link. A camera that is off holds the link without it and announces itself when switched on.
     * On a link that was up before it was opened here, one is sent for the camera to answer: it is
     * not known to announce itself again there, and would be taken to be off.
     */
    private fun startKeepAlive() {
        keepAliveJob?.cancel()
        keepAliveJob = scope.launch {
            while (isActive) {
                delay(KEEP_ALIVE_INTERVAL_MS)
                // Nothing else is sent while a wake-up attempt is under way
                if (wakeInProgress) continue
                if (answeringSinceMs == null) {
                    if (!linkWasUp) continue
                    linkWasUp = false
                }
                queuePacket(Go2BleProtocol.buildKeepAlivePacket())
                if (_state.value.isCameraAwake && SystemClock.elapsedRealtime() - lastHeardAtMs > CAMERA_SILENT_MS) {
                    onCameraSilent()
                }
            }
        }
    }

    /**
     * The camera has not answered for a while and is taken to be off. A link lost with it ends at
     * about the same time, before this is noticed or after it.
     */
    internal fun onCameraSilent() {
        Log.w(TAG, "Camera has stopped answering")
        clockJob?.cancel()
        captureChangeTimeoutJob?.cancel()
        holdStream()
        forgetPhotoInProgress()
        statusRequested = false
        answeringSinceMs = null
        synchronized(subModeLock) {
            forgetPendingReplies()
            _state.update {
                it.copy(
                    isCameraAwake = false,
                    isRecording = false,
                    isCaptureStarting = false,
                    isCaptureStopping = false,
                    isTakingPhoto = false,
                    batteryPercent = null,
                    isCharging = false,
                    cameraClockAtBootMs = null,
                    isCameraWifiReady = false,
                    details = CameraDetails()
                )
            }
        }
    }

    private fun stopKeepAlive() {
        keepAliveJob?.cancel()
        keepAliveJob = null
    }

    private fun ByteArray.toHex(max: Int = 48): String {
        val shown = take(max).joinToString("") { "%02x".format(it) }
        return if (size > max) "$shown... ($size bytes)" else shown
    }

    @SuppressLint("MissingPermission")
    private fun connectGatt(
        device: BluetoothDevice,
        discoveredName: String,
        discoveredModel: Insta360CameraModel? = null
    ) {
        answeringSinceMs = null
        lastAnsweringSinceMs = null
        linkedDevice = device
        linkWasUp = SystemClock.elapsedRealtime() - letGoAtMs < LINK_LINGERS_MS || isLinkUp()
        val safeName = discoveredName.ifEmpty { device.name ?: "Insta360 Camera" }
        val tokens = safeName.trim().split("\\s+".toRegex())
        val candidateSuffix = tokens.lastOrNull()
        if (candidateSuffix != null && candidateSuffix.length == 6 && candidateSuffix.all { it.isLetterOrDigit() }) {
            saveSerialSuffix(candidateSuffix)
        }

        _state.update {
            it.copy(
                connectionStatus = BleConnectionStatus.CONNECTING,
                isLinkIdle = false,
                // Another camera's recording is not the one it was held for
                heldStreamStartAtMs = if (device.address == it.deviceAddress) it.heldStreamStartAtMs else null,
                deviceName = safeName,
                deviceAddress = device.address,
                cameraModel = discoveredModel ?: it.cameraModel ?: Insta360CameraModel.resolveByIdentity(deviceName = safeName)
            )
        }

        val oldGatt = activeGatt
        activeGatt = null
        oldGatt?.close()
        activeGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    /**
     * Whether the link that has just dropped is to be opened again by itself, as [ReconnectPolicy]
     * decides. Anything it does not reconnect ends as it always has, disconnected.
     */
    internal fun shouldReconnect(): Boolean {
        val answeredAt = lastAnsweringSinceMs
        answeringSinceMs = null
        lastAnsweringSinceMs = null
        val now = SystemClock.elapsedRealtime()
        if (answeredAt != null) {
            Log.i(TAG, "Link dropped ${now - answeredAt} ms after the camera started answering, " +
                "${now - lastHeardAtMs} ms after it was last heard")
        }
        return when (reconnectPolicy.onDrop(now, answeredAt)) {
            ReconnectPolicy.Action.RECONNECT -> true
            ReconnectPolicy.Action.GIVE_UP -> {
                Log.w(TAG, "Not linking again: none of the tries has held")
                false
            }
            ReconnectPolicy.Action.STAY_DISCONNECTED -> false
        }
    }

    /**
     * Lets go of the link when the camera has not answered on it within a few seconds and no
     * wake-up is under way: the camera is switched off. Its Bluetooth accepts a link while it is
     * off, but holding one is no use until it is switched on, and a link held while the camera
     * powered up in its Action Pod is the likely trigger for the pod losing the camera. So
     * opening the app with the camera off, or the link opened again after it was switched off,
     * ends here, and Connect (which wakes it) links again. A camera switched on with its own
     * button is not noticed until then.
     */
    private fun letGoIfSilent(gatt: BluetoothGatt) {
        idleLinkJob?.cancel()
        idleLinkJob = scope.launch {
            delay(SILENT_LINK_MS)
            if (answeringSinceMs != null || wakeInProgress || wakeOnNextConnect || activeGatt !== gatt) {
                return@launch
            }
            if (holdLinkWhileOff) {
                _state.update { it.copy(isLinkIdle = true) }
                return@launch
            }
            Log.i(TAG, "The camera is not answering: it is off, letting go of the link")
            disconnect()
        }
    }

    /** Opens the link to [device] again, a moment after it dropped. */
    private fun reconnect(device: BluetoothDevice) {
        synchronized(linkLock) {
            if (!bluetoothOn.value) {
                // It has gone off since the link ended, and may be waited for already
                if (!_state.value.isWaitingForBluetooth) waitForBluetooth()
                return
            }
            val triesLeft = reconnectPolicy.reconnectsLeft
            Log.i(TAG, "Reconnecting to the camera" + if (triesLeft == null) "" else ", $triesLeft more tries left after this one")
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                // Lets the Bluetooth stack finish with the old link first
                delay(RECONNECT_DELAY_MS)
                linkAgain(device)
            }
        }
    }

    /** Opens the link to [device] again, unless the job this runs on has been cancelled. */
    private fun CoroutineScope.linkAgain(device: BluetoothDevice) = coroutineContext.unlessCancelled {
        connectGatt(device, _state.value.deviceName ?: "")
    }

    /**
     * Runs [step] unless the job this runs on has been cancelled. [disconnect] cancels it under the
     * same lock, so it either comes first, and [step] does not run, or finds what it did and undoes it.
     */
    private inline fun <T> CoroutineContext.unlessCancelled(step: () -> T): T = synchronized(linkLock) {
        ensureActive()
        step()
    }

    /**
     * The phone's Bluetooth is going off or is off, which is told twice. Android does not
     * tell an app that its links end with it (seen on 2026-12-24), so the link is ended here. A
     * search for the camera ends with it too, and is left to be started again.
     */
    internal fun onBluetoothOff() {
        bluetoothOn.value = false
        val gatt = activeGatt
        val state = _state.value
        when {
            state.isWaitingForBluetooth -> Unit
            gatt != null -> onLinkEnded(gatt)
            // A link about to be opened again, or its camera being looked for
            state.connectionStatus == BleConnectionStatus.CONNECTING -> waitForBluetooth()
            state.connectionStatus == BleConnectionStatus.SCANNING -> {
                disconnect()
                _state.update { it.copy(lastError = BLUETOOTH_IS_OFF) }
            }
        }
    }

    internal fun onBluetoothOn() {
        _state.update { if (it.lastError == BLUETOOTH_IS_OFF) it.copy(lastError = null) else it }
        bluetoothOn.value = true
    }

    /**
     * Opens the link again once Bluetooth is back on. Unlike a link that drops by itself
     * ([ReconnectPolicy]), one that ended with Bluetooth says nothing against the camera, which is
     * still there and may still be recording, however long the link had held. Disconnecting from
     * the app ends the wait.
     */
    private fun waitForBluetooth(): Unit = synchronized(linkLock) {
        Log.i(TAG, "Bluetooth is off: the link is opened again once it is back on")
        reconnectJob?.cancel()
        stopScan()
        // A wake-up whose link was about to be tried again ends here too, as it does with a link
        wakeOnNextConnect = false
        _state.update {
            it.copy(
                connectionStatus = BleConnectionStatus.DISCONNECTED,
                isReconnecting = true,
                isWaitingForBluetooth = true,
                isWaking = false
            )
        }
        reconnectJob = scope.launch {
            if (!isBluetoothBackWithin(BLUETOOTH_RESTART_MS)) {
                // No longer about to be back, which is what makes it a link lost
                coroutineContext.unlessCancelled {
                    _state.update { it.copy(connectionStatus = BleConnectionStatus.DISCONNECTED, isReconnecting = false) }
                }
                val recording = _state.value.heldStreamStartAtMs != null
                if (!isBluetoothBackWithin(if (recording) BLUETOOTH_WAIT_RECORDING_MS else BLUETOOTH_WAIT_MS)) {
                    Log.i(TAG, "Bluetooth has stayed off: no longer waiting for it")
                    coroutineContext.unlessCancelled {
                        _state.update {
                            it.copy(
                                connectionStatus = BleConnectionStatus.DISCONNECTED,
                                isWaitingForBluetooth = false,
                                lastError = BLUETOOTH_IS_OFF
                            )
                        }
                    }
                    return@launch
                }
            }
            Log.i(TAG, "Bluetooth is back on: looking for the camera")
            coroutineContext.unlessCancelled {
                reconnectPolicy.keepTryingUntil(SystemClock.elapsedRealtime() + FIND_AGAIN_MS)
                _state.update {
                    it.copy(
                        connectionStatus = BleConnectionStatus.CONNECTING,
                        isReconnecting = true,
                        isWaitingForBluetooth = false
                    )
                }
            }
            delay(RECONNECT_DELAY_MS)
            if (!bluetoothOn.value) {
                // Off again at the moment it was found to be back
                coroutineContext.unlessCancelled { waitForBluetooth() }
                return@launch
            }
            // Looked for in two goes, as Android does not tell an app that it refuses a scan for
            // being one too many, as once Bluetooth has gone off and on again and again
            val device = findAgain(FILTERED_SCAN_MS) ?: findAgain(FIND_AGAIN_MS - FILTERED_SCAN_MS)
            if (device == null) {
                Log.w(TAG, "The camera was not found again")
                coroutineContext.unlessCancelled {
                    _state.update { it.copy(connectionStatus = BleConnectionStatus.DISCONNECTED, isReconnecting = false) }
                }
                return@launch
            }
            linkAgain(device)
        }
    }

    private suspend fun isBluetoothBackWithin(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { bluetoothOn.first { it } } != null

    /**
     * Looks for the camera last linked to, and gives it once it is seen. It has to be: a phone
     * whose Bluetooth has just come on may not know what kind of address the camera has, and
     * then cannot link to it, until it has seen its advertisement. The scan is filtered, as Android
     * stops one that is not while the screen is off. Null when the camera is not seen in time.
     */
    @SuppressLint("MissingPermission")
    private suspend fun findAgain(timeoutMs: Long): BluetoothDevice? {
        val device = linkedDevice ?: return null
        val seen = CompletableDeferred<BluetoothDevice>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                result?.device?.takeIf { it.address == device.address }?.let { seen.complete(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "Could not look for the camera (error $errorCode), linking to it as it was")
                seen.complete(device)
            }
        }
        currentCoroutineContext().unlessCancelled { activeScan.set(callback) }
        try {
            val scanner = bluetoothAdapter?.bluetoothLeScanner
            if (scanner != null) {
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanner.startScan(cameraScanFilters(), settings, callback)
            } else {
                seen.complete(device)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception starting BLE scan", e)
            seen.complete(device)
        }
        try {
            return withTimeoutOrNull(timeoutMs) { seen.await() }
        } finally {
            // Its own scan, also when a disconnect found it not yet begun and so not to be stopped
            stopScan(callback)
        }
    }

    /** What the camera's advertisement is known by, as BleScanMatcher knows it: its service, its maker or its name. */
    private fun cameraScanFilters(): List<ScanFilter> = buildList {
        BleScanMatcher.KNOWN_CAMERA_SERVICE_UUIDS.forEach {
            add(ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build())
        }
        add(ScanFilter.Builder().setManufacturerData(BleScanMatcher.MANUFACTURER_ID_INSTA360_OG, ByteArray(0)).build())
        _state.value.deviceName?.let { add(ScanFilter.Builder().setDeviceName(it).build()) }
    }

    private fun drainWriteQueue() {
        while (writeChannel.tryReceive().isSuccess) {
            // Discard packets queued for a link that has ended
        }
    }

    /**
     * The link on [gatt] has ended, as its callback says or because Bluetooth has gone off: it is
     * opened again by itself where [ReconnectPolicy] says so, or once Bluetooth is back on. Where
     * it is not, as when that would be of [noUse], [error] is shown, which says why the link could
     * not be used.
     */
    @SuppressLint("MissingPermission")
    private fun onLinkEnded(gatt: BluetoothGatt, error: String? = null, noUse: Boolean = false) {
        synchronized(linkLock) {
            if (gatt !== activeGatt) return
            activeGatt = null
        }
        gatt.close()
        writeCharacteristic = null
        attMtu = 23
        idleLinkJob?.cancel()
        stopKeepAlive()
        captureChangeTimeoutJob?.cancel()
        gpsFlushRetry?.cancel()
        pendingWriteAck?.complete(false)
        drainWriteQueue()
        gpsQueue.onLinkEnded()
        holdStream()
        forgetPhotoInProgress()
        registrationJob?.cancel()
        clockJob?.cancel()
        // Its callback can come before Bluetooth is heard to be off
        if (bluetoothAdapter?.isEnabled == false) bluetoothOn.value = false
        val waits = !bluetoothOn.value
        val answered = lastAnsweringSinceMs != null
        val reconnect = shouldReconnect() && !waits && !noUse
        // A wake-up ends with its link, unless that is tried again before the camera has
        // answered. Left over, it would switch the camera on over a later one, also where that is
        // only to link, as on opening the app
        val wakes = reconnect && !answered && _state.value.isWaking
        wakeJob?.cancel()
        wakeJob = null
        wakeOnNextConnect = wakes
        synchronized(subModeLock) {
            forgetPendingReplies()
            _state.update {
                it.copy(
                    // A reconnection is about to be tried; Disconnected would only flash up
                    connectionStatus = if (reconnect) BleConnectionStatus.CONNECTING else BleConnectionStatus.DISCONNECTED,
                    isReconnecting = reconnect || waits,
                    isWaitingForBluetooth = waits,
                    isWaking = wakes,
                    isLinkIdle = false,
                    isCameraAwake = false,
                    isRecording = false,
                    isCaptureStarting = false,
                    isCaptureStopping = false,
                    isTakingPhoto = false,
                    batteryPercent = null,
                    isCharging = false,
                    cameraClockAtBootMs = null,
                    cameraModel = null,
                    reportedDeviceType = null,
                    reportedSerialNumber = null,
                    isCameraWifiReady = false,
                    details = CameraDetails(),
                    wakeUpRegistration = it.wakeUpRegistration.afterLinkDown(),
                    lastError = if (reconnect || waits) it.lastError else error ?: it.lastError
                )
            }
        }
        if (reconnect) linkedDevice?.let { reconnect(it) } else if (waits) waitForBluetooth()
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.i(TAG, "onConnectionStateChange: status=$status, newState=$newState")
            if (gatt !== activeGatt) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) gatt.close()
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                _state.update { it.copy(connectionStatus = BleConnectionStatus.CONNECTING) }
                // Request MTU to support full GPS and protobuf packets
                gatt.requestMtu(247)
            } else {
                Log.w(TAG, "GATT disconnected or failed, status=$status, newState=$newState")
                onLinkEnded(gatt)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt !== activeGatt) return
            Log.i(TAG, "MTU changed to $mtu, status: $status. Discovering services...")
            if (status == BluetoothGatt.GATT_SUCCESS) attMtu = mtu
            gatt.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== activeGatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Service discovery failed: $status")
                onServicesNotRead(gatt, "Could not finish connecting to the camera (error $status)")
                return
            }

            Log.i(TAG, "Discovered ${gatt.services.size} services")
            statusRequested = false
            for (service in gatt.services) {
                Log.d(TAG, "Service ${service.uuid}")
                for (characteristic in service.characteristics) {
                    Log.d(TAG, "  characteristic ${characteristic.uuid} properties=0x${Integer.toHexString(characteristic.properties)}")
                }
            }
            val be80 = gatt.getService(SERVICE_BE80)
            val ce80 = gatt.getService(SERVICE_CE80)
            val ae00 = gatt.getService(BleScanMatcher.SERVICE_AE00)

            // Primary: BE81, fallback CE81 (legacy/remote), fallback AE01 (older accessory/camera service)
            writeCharacteristic = be80?.getCharacteristic(WRITE_BE81)
                ?: ce80?.getCharacteristic(WRITE_CE81)
                ?: ae00?.getCharacteristic(BleScanMatcher.WRITE_AE01)

            // Notifications: subscribe to BE82, CE82, or AE02
            val notifyChar = be80?.getCharacteristic(NOTIFY_BE82)
                ?: ce80?.getCharacteristic(NOTIFY_CE82)
                ?: ae00?.getCharacteristic(BleScanMatcher.NOTIFY_AE02)

            if (writeCharacteristic == null && notifyChar == null) {
                Log.w(TAG, "Camera control service not found")
                // With other services found, they were read, and would be the same another time
                onServicesNotRead(gatt, "Camera control service not found", noUse = gatt.services.isNotEmpty())
                return
            }

            if (notifyChar != null) {
                gatt.setCharacteristicNotification(notifyChar, true)
                val descriptor = notifyChar.getDescriptor(CCCD_UUID)
                if (descriptor != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(descriptor)
                    }
                    Log.i(TAG, "Subscribed to notifications on ${notifyChar.uuid}")
                }
            }

            _state.update { it.copy(connectionStatus = BleConnectionStatus.CONNECTED, isReconnecting = false) }
            startKeepAlive()
            letGoIfSilent(gatt)
            Log.i(TAG, "Camera BLE successfully connected. Ready for commands.")
        }

        /**
         * Ends a link whose services could not be read. It may have ended already: Android then
         * finishes the search first, with an error or with no services found, and tells of the
         * link's end after that. So it counts as a link that dropped, not as one to give up,
         * unless trying again is of [noUse].
         */
        @SuppressLint("MissingPermission")
        private fun onServicesNotRead(gatt: BluetoothGatt, error: String, noUse: Boolean = false) {
            gatt.disconnect()
            onLinkEnded(gatt, error, noUse)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (gatt !== activeGatt) return
            pendingWriteAck?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (gatt !== activeGatt) return
            val channel = descriptor.characteristic?.uuid
            Log.i(TAG, "Subscription to $channel finished, status=$status")
            if (channel == NOTIFY_BE82 || channel == NOTIFY_CE82 || channel == BleScanMatcher.NOTIFY_AE02) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    // Subscription complete: channel is open for writes. Nothing is asked until the
                    // camera answers (see requestStatusOnce), which one that is on does at once.
                    if (wakeOnNextConnect) {
                        wakeOnNextConnect = false
                        wakeCamera()
                    }
                } else {
                    wakeOnNextConnect = false
                    _state.update { it.copy(isWaking = false) }
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (gatt !== activeGatt) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                characteristic.value?.let { onNotification(characteristic, it) }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (gatt !== activeGatt) return
            onNotification(characteristic, value)
        }
    }

    private fun onNotification(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        if (characteristic.uuid == NOTIFY_BE82 ||
            characteristic.uuid == NOTIFY_CE82 ||
            characteristic.uuid == BleScanMatcher.NOTIFY_AE02
        ) {
            handleIncomingNotification(value)
        } else {
            // Nothing else is subscribed to; logged in case the camera sends on another channel
            Log.i(TAG, "Notification on ${characteristic.uuid}: ${value.toHex(96)}")
        }
    }

    /**
     * Switches on a camera that is connected but powered off, the way the Insta360 app was seen
     * to: the authorization id is written before anything else on a fresh link, the camera's
     * Bluetooth chip answers whether it accepts it, and about two seconds later the camera is on.
     */
    private fun wakeCamera() {
        if (writeCharacteristic == null) {
            _state.update { it.copy(isWaking = false) }
            return
        }
        wakeJob?.cancel()
        wakeJob = scope.launch {
            wakeInProgress = true
            try {
                // A camera that is on says so within a second of the link opening
                if (answersWithin(1000)) {
                    Log.i(TAG, "Wake: the camera is already on")
                    return@launch
                }
                val wakeStrategy = _state.value.resolvedModel?.wakeStrategy ?: BleWakeStrategy.BLE_AUTH_ID
                if (wakeStrategy == BleWakeStrategy.GO2_FIXED_PACKET) {
                    Log.i(TAG, "Wake: sending GO 2 fixed BLE wake packet")
                    queuePacket(Go2BleProtocol.buildGo2WakePacket())
                    if (answersWithin(WAKE_SWITCH_ON_MS)) {
                        Log.i(TAG, "Wake: GO 2 switched on")
                    } else {
                        Log.w(TAG, "Wake: GO 2 did not switch on after fixed wake packet")
                    }
                    return@launch
                }

                val id = getWakeAuthorizationId()
                if (id == null) {
                    if (wakeStrategy == BleWakeStrategy.IBEACON_ORBIT) {
                        Log.i(TAG, "Wake: falling back to iBeacon/ORBIT wake broadcast")
                        startWakeUpBroadcast(null)
                        return@launch
                    }
                    Log.w(TAG, "Wake: no authorization id has been set")
                    _state.update { it.copy(lastError = "Wake Up has not been set up for this camera") }
                    return@launch
                }

                val reply = CompletableDeferred<Boolean>()
                wakeReply = reply
                Log.i(TAG, "Wake: sending the authorization")
                queuePacket(Go2BleProtocol.buildWakeAuthorizationPacket(id))
                when (withTimeoutOrNull(WAKE_REPLY_MS) { reply.await() }) {
                    null -> {
                        if (wakeStrategy == BleWakeStrategy.IBEACON_ORBIT) {
                            Log.i(TAG, "Wake: auth timed out on iBeacon model, starting iBeacon/ORBIT broadcast")
                            startWakeUpBroadcast(null)
                            return@launch
                        }
                        Log.w(TAG, "Wake: the camera did not answer the authorization")
                        return@launch
                    }
                    false -> {
                        _state.update { it.copy(lastError = "The camera did not allow Wake Up. Set it up again in Settings.") }
                        return@launch
                    }
                    true -> Unit
                }

                if (answersWithin(WAKE_SWITCH_ON_MS)) {
                    Log.i(TAG, "Wake: the camera is on")
                } else {
                    Log.w(TAG, "Wake: the camera accepted the authorization but did not switch on")
                }
            } finally {
                wakeReply = null
                wakeInProgress = false
                // One that was cancelled ended with its link, or a newer one has taken its place
                if (isActive) _state.update { it.copy(isWaking = false) }
                // A camera that came on was asked for its status as it answered; one that did not is let go
                activeGatt?.let { letGoIfSilent(it) }
            }
        }
    }

    /**
     * Gets the camera to accept [id] for waking it, and reports where that stands in
     * [BleCameraState.wakeUpRegistration]. The camera is asked whether it has authorized the id,
     * as the Insta360 app does on every connection. For an id it does not know it answers
     * unauthorized and asks on its own screen whether to connect to a new app; once that is
     * answered there it sends its result. With the camera off there is nothing to ask.
     */
    fun registerWakeUpId(id: String) {
        registrationJob?.cancel()
        if (!cameraIsOn()) {
            setRegistration(WakeUpRegistration.NONE)
            return
        }
        // Said before the work starts, so that a caller looking straight after sees it under way
        setRegistration(WakeUpRegistration.CHECKING)
        registrationJob = scope.launch {
            // Listened for from before the check, so that a quick answer on the camera is not missed
            val outcome = CompletableDeferred<Go2BleProtocol.AuthorizationResult>()
            authorizationOutcome = outcome
            try {
                val status = checkAuthorization(id)
                if (status != Go2BleProtocol.AuthorizationStatus.UNAUTHORIZED) {
                    setRegistration(
                        when (status) {
                            Go2BleProtocol.AuthorizationStatus.AUTHORIZED -> WakeUpRegistration.AUTHORIZED
                            Go2BleProtocol.AuthorizationStatus.BUSY -> WakeUpRegistration.CAMERA_BUSY
                            else -> WakeUpRegistration.NO_ANSWER
                        }
                    )
                    return@launch
                }

                setRegistration(WakeUpRegistration.CONFIRM_ON_CAMERA)
                val result = withTimeoutOrNull(AUTHORIZATION_CONFIRM_MS) { outcome.await() }
                setRegistration(
                    when (result) {
                        Go2BleProtocol.AuthorizationResult.SUCCESS -> WakeUpRegistration.AUTHORIZED
                        Go2BleProtocol.AuthorizationResult.REJECTED -> WakeUpRegistration.REJECTED
                        Go2BleProtocol.AuthorizationResult.BUSY -> WakeUpRegistration.CAMERA_BUSY
                        Go2BleProtocol.AuthorizationResult.TIMED_OUT, null -> WakeUpRegistration.TIMED_OUT
                    }
                )
            } finally {
                if (authorizationOutcome === outcome) authorizationOutcome = null
            }
        }
    }

    /** Whether the set-up for Wake Up has been offered on this phone before. */
    fun wasWakeUpSetupOffered(): Boolean =
        context.getSharedPreferences("open360_ble_prefs", Context.MODE_PRIVATE).getBoolean(PREF_WAKE_SETUP_OFFERED, false)

    fun markWakeUpSetupOffered() {
        context.getSharedPreferences("open360_ble_prefs", Context.MODE_PRIVATE)
            .edit { putBoolean(PREF_WAKE_SETUP_OFFERED, true) }
    }

    /** Whether the card that leads to the set-up for Wake Up has been dismissed. */
    fun isWakeUpSetupCardDismissed(): Boolean =
        context.getSharedPreferences("open360_ble_prefs", Context.MODE_PRIVATE)
            .getBoolean(PREF_WAKE_SETUP_CARD_DISMISSED, false)

    fun setWakeUpSetupCardDismissed(dismissed: Boolean) {
        context.getSharedPreferences("open360_ble_prefs", Context.MODE_PRIVATE)
            .edit { putBoolean(PREF_WAKE_SETUP_CARD_DISMISSED, dismissed) }
    }

    /**
     * Sends the camera a command by its code, with a payload given in hex, for trying out
     * commands from a debug build. The camera's answer shows in the log under its sequence number.
     */
    fun sendCommandForTesting(commandCode: Int, payloadHex: String) {
        val clean = payloadHex.filterNot { it.isWhitespace() }
        if (clean.length % 2 != 0) {
            Log.w(TAG, "Invalid test payload hex (odd length): $payloadHex")
            return
        }
        val payload = ByteArray(clean.length / 2)
        for (i in payload.indices) {
            val byte = clean.substring(i * 2, i * 2 + 2).toIntOrNull(16)
            if (byte == null) {
                Log.w(TAG, "Invalid test payload hex: $payloadHex")
                return
            }
            payload[i] = byte.toByte()
        }
        val seq = nextSeq()
        Log.i(TAG, "Test command 0x${Integer.toHexString(commandCode)}, seq=$seq, payload=$clean")
        queuePacket(Go2BleProtocol.encodeMessagePacket(Go2BleProtocol.encodeInnerMessage(commandCode, seq, payload)))
    }

    private fun cameraIsOn(): Boolean {
        val current = _state.value
        return current.connectionStatus == BleConnectionStatus.CONNECTED && current.isCameraAwake
    }

    private fun setRegistration(registration: WakeUpRegistration) {
        Log.i(TAG, "Wake-up ID registration: $registration")
        _state.update { it.copy(wakeUpRegistration = registration) }
    }

    /** Asks the camera whether it has authorized [id]. Null when it gives no usable answer. */
    private suspend fun checkAuthorization(id: String): Go2BleProtocol.AuthorizationStatus? {
        val reply = CompletableDeferred<Go2BleProtocol.AuthorizationStatus?>()
        authorizationCheckReply = reply
        val seq = nextSeq()
        authorizationCheckSeq = seq
        queuePacket(
            Go2BleProtocol.encodeMessagePacket(
                Go2BleProtocol.encodeInnerMessage(
                    Go2BleProtocol.CMD_CHECK_AUTHORIZATION,
                    seq,
                    Go2BleProtocol.buildCheckAuthorizationPayload(id)
                )
            )
        )
        try {
            return withTimeoutOrNull(AUTHORIZATION_REPLY_MS) { reply.await() }
        } finally {
            // Also when cancelled, and only its own: a newer check may have started meanwhile
            if (authorizationCheckReply === reply) authorizationCheckReply = null
            if (authorizationCheckSeq == seq) authorizationCheckSeq = -1
        }
    }

    /**
     * Asks the camera for its Wi-Fi name and password, which it gives over Bluetooth, and keeps
     * them for when it is not connected. Null when the camera is not on or gives no usable
     * answer. The camera switches its Wi-Fi on by itself a few seconds after it comes on.
     */
    suspend fun requestWifiInfo(): Go2BleProtocol.WifiInfo? {
        if (!cameraIsOn()) return null
        val reply = CompletableDeferred<Go2BleProtocol.WifiInfo?>()
        wifiInfoReply = reply
        val seq = nextSeq()
        wifiInfoQuerySeq = seq
        queuePacket(
            Go2BleProtocol.encodeMessagePacket(
                Go2BleProtocol.encodeInnerMessage(Go2BleProtocol.CMD_GET_OPTIONS, seq, Go2BleProtocol.buildWifiInfoRequest())
            )
        )
        val info = try {
            withTimeoutOrNull(WIFI_INFO_REPLY_MS) { reply.await() }
        } finally {
            if (wifiInfoReply === reply) wifiInfoReply = null
            if (wifiInfoQuerySeq == seq) wifiInfoQuerySeq = -1
        }
        if (info == null) {
            Log.w(TAG, "The camera gave no Wi-Fi details")
            return null
        }
        Log.i(TAG, "Camera Wi-Fi network: ${info.ssid}")
        _state.update { it.copy(isCameraWifiReady = true) }
        context.getSharedPreferences("open360_ble_prefs", Context.MODE_PRIVATE).edit {
            putString(PREF_CAMERA_WIFI_SSID, info.ssid)
            putString(PREF_CAMERA_WIFI_PASSWORD, info.password)
        }
        return info
    }

    /** The camera's Wi-Fi name and password from its last answer, or null if it has not given them. */
    fun getSavedWifiInfo(): Go2BleProtocol.WifiInfo? {
        val prefs = context.getSharedPreferences("open360_ble_prefs", Context.MODE_PRIVATE)
        val ssid = prefs.getString(PREF_CAMERA_WIFI_SSID, null) ?: return null
        val password = prefs.getString(PREF_CAMERA_WIFI_PASSWORD, null) ?: return null
        return Go2BleProtocol.WifiInfo(ssid, password)
    }

    /**
     * Sends any command and waits for the reply that carries its sequence number, whatever its
     * status. Null at once when the camera is not on, and when no reply comes within [timeoutMs]
     * or the link ends first. A reply longer than one notification does not arrive whole (seen
     * from the PC at MTU 247: the link went silent until reopened), so callers keep their
     * replies within [commandChannel]'s limit.
     */
    suspend fun request(commandCode: Int, payload: ByteArray, timeoutMs: Long): CameraReply? {
        if (!cameraIsOn()) return null
        val reply = CompletableDeferred<CameraReply?>()
        // Registered under the same lock nextSeq() takes, so the number is never handed out again meanwhile
        val seq = synchronized(subModeLock) { nextSeq().also { commandReplies[it] = reply } }
        try {
            queuePacket(Go2BleProtocol.encodeMessagePacket(Go2BleProtocol.encodeInnerMessage(commandCode, seq, payload)))
            return withTimeoutOrNull(timeoutMs) { reply.await() }
        } finally {
            commandReplies.remove(seq, reply)
        }
    }

    /** [request] over this link, for the settings layer. */
    val commandChannel: CameraCommandChannel = object : CameraCommandChannel {
        // A reply must fit one notification: the ATT MTU less the 3-byte ATT header, less the
        // envelope's 5-byte header and 2-byte CRC, less the 16-byte inner header. 221 bytes at
        // the MTU of 247 a GO 3S takes; nothing fits before the MTU has been raised from 23.
        override val maxReplyBodyBytes: Int?
            get() = (attMtu - 3 - 7 - 16).coerceAtLeast(0)

        override suspend fun request(commandCode: Int, payload: ByteArray, timeoutMs: Long): CameraReply? =
            this@GpsRemoteBleManager.request(commandCode, payload, timeoutMs)
    }

    /**
     * Wakes a camera that is off by opening a fresh link to it, on which the wake-up
     * authorization is the first thing sent.
     */
    fun wakeByConnecting() {
        if (_state.value.connectionStatus != BleConnectionStatus.DISCONNECTED) {
            disconnect()
        }
        wakeOnNextConnect = true
        startScanAndConnect()
        // Nothing was started when Bluetooth is off or not allowed
        val started = _state.value.connectionStatus != BleConnectionStatus.DISCONNECTED
        wakeOnNextConnect = started
        _state.update { it.copy(isWaking = started) }
    }

    /**
     * Holds a link to a camera that is off, as the Wake-Up set-up needs to see it switched on, or
     * goes back to letting go of one; a link held for the set-up is let go once it closes, if the
     * camera is still off.
     */
    fun setHoldLinkWhileOff(hold: Boolean) {
        holdLinkWhileOff = hold
        val gatt = activeGatt ?: return
        if (hold) {
            if (answeringSinceMs == null && !_state.value.isLinkIdle) letGoIfSilent(gatt)
        } else {
            if (_state.value.isLinkIdle && answeringSinceMs == null && !wakeInProgress) {
                disconnect()
            } else {
                letGoIfSilent(gatt)
            }
        }
    }

    /**
     * Sends the status requests once per connection, once the camera is answering. A camera that
     * is off holds requests, even after the link ends, and answers them after its next wake-up
     * over Bluetooth under their old sequence numbers, which a request then may have again.
     */
    private fun requestStatusOnce() {
        if (statusRequested) return
        statusRequested = true
        queryCaptureStatus()
        queryStatusOptions()
        queryDeviceIdentity()
    }

    /** Gives the GPS time of a moment on the elapsedRealtime clock, null before any fix. */
    fun setGpsTimeSource(source: (Long) -> Long?) {
        gpsTimeAt = source
    }

    /**
     * Reads the camera's clock ([BleCameraState.cameraClockAtBootMs]) for stamping the GPS
     * records, which takes no fix. Once GPS time is known, and with nothing recording, it is set
     * when it is further than [CLOCK_SET_THRESHOLD_MS] out, and read again.
     */
    private fun scheduleClockSync() {
        clockJob?.cancel()
        clockJob = scope.launch {
            delay(CLOCK_SYNC_DELAY_MS)
            var clock = readClock()
            if (clock == null && cameraIsOn() && !isCapturing()) {
                delay(5000L)
                if (cameraIsOn() && !isCapturing()) clock = readClock()
            }
            val read = clock ?: return@launch
            _state.update { it.copy(cameraClockAtBootMs = read.ms) }

            val giveUpAt = SystemClock.elapsedRealtime() + CLOCK_WAIT_FOR_GPS_MS
            var gpsAtBoot = gpsTimeAtBoot()
            while (gpsAtBoot == null) {
                if (!cameraIsOn() || SystemClock.elapsedRealtime() > giveUpAt) {
                    Log.w(TAG, "Camera clock not checked: no GPS time")
                    return@launch
                }
                delay(2000)
                gpsAtBoot = gpsTimeAtBoot()
            }
            logClock(read, gpsAtBoot)
            val aheadMs = read.ms - gpsAtBoot
            if (abs(aheadMs) <= CLOCK_SET_THRESHOLD_MS || isCapturing()) return@launch
            val setAheadMs = setClock(aheadMs) ?: return@launch
            delay(CLOCK_SET_SETTLE_MS)
            val updated = readClock()?.also { logClock(it, gpsAtBoot) }
            if (!cameraIsOn()) return@launch
            // If it could not be read again it is taken to be where it was set
            _state.update { it.copy(cameraClockAtBootMs = updated?.ms ?: (gpsAtBoot + setAheadMs)) }
        }
    }

    /** What GPS time was when elapsedRealtime was 0, or null with no fix near to tell by. */
    private fun gpsTimeAtBoot(): Long? {
        val now = SystemClock.elapsedRealtime()
        return gpsTimeAt?.invoke(now)?.let { it - now }
    }

    private fun logClock(clock: CameraClock.Offset, gpsAtBootMs: Long) {
        Log.i(TAG, "Camera clock is ${clock.ms - gpsAtBootMs} ms ahead of GPS time " +
            "(${clock.lowMs - gpsAtBootMs} to ${clock.highMs - gpsAtBootMs} ms)")
    }

    /** Whether a recording is starting or may be running, when the camera's clock must not be changed. */
    private fun isCapturing(): Boolean =
        _state.value.let {
            it.isRecording || it.isCaptureStarting || it.gpsStreamStartAtMs != null || it.heldStreamStartAtMs != null
        }

    /**
     * Asks for the camera's clock [CLOCK_READINGS] times, across its ticks, and works out how far
     * it is from elapsedRealtime. Null when the answers do not pin it down.
     */
    private suspend fun readClock(): CameraClock.Offset? {
        clockQueries.clear()
        clockAnswers.clear()
        repeat(CLOCK_READINGS) {
            if (!cameraIsOn()) return null
            val seq = nextSeq()
            clockQueries[seq] = SystemClock.elapsedRealtime()
            queuePacket(
                Go2BleProtocol.encodeMessagePacket(
                    Go2BleProtocol.encodeInnerMessage(Go2BleProtocol.CMD_GET_OPTIONS, seq, Go2BleProtocol.buildClockRequest())
                )
            )
            delay(CLOCK_READING_INTERVAL_MS)
        }
        delay(CLOCK_LAST_ANSWER_MS)
        clockQueries.clear()
        val readings = clockAnswers.toList()
        val offset = CameraClock.offset(readings)
        if (offset == null || offset.uncertaintyMs > CLOCK_MAX_UNCERTAINTY_MS) {
            Log.w(TAG, "Camera clock not read: ${readings.size} answers, " +
                (offset?.let { "good to ${it.uncertaintyMs} ms" } ?: "not agreeing"))
            return null
        }
        Log.i(TAG, "Camera clock read, good to ${offset.uncertaintyMs} ms (${readings.size} answers)")
        return offset
    }

    /**
     * Sets the camera's clock, now [aheadMs] ahead of GPS time, as near it as its own fraction of
     * a second allows (CameraClock.planSet). Returns how far ahead it is then to be, or null when
     * it was not sent, as a recording started meanwhile.
     */
    private suspend fun setClock(aheadMs: Long): Long? {
        val nowUtc = gpsTimeAt?.invoke(SystemClock.elapsedRealtime()) ?: return null
        val plan = CameraClock.planSet(nowUtc, aheadMs, CLOCK_SET_LEAD_MS)
        delay(plan.handleAtUtcMs - nowUtc - CLOCK_SET_WRITE_AHEAD_MS)
        if (isCapturing() || !cameraIsOn()) return null
        // What was read no longer holds, so a recording started now waits for the next reading
        _state.update { it.copy(cameraClockAtBootMs = null) }
        val zone = TimeZone.getDefault()
        val payload = Go2BleProtocol.buildSetClockPayload(plan.utcSeconds, zone.getOffset(System.currentTimeMillis()) / 1000, zone.id)
        queuePacket(
            Go2BleProtocol.encodeMessagePacket(Go2BleProtocol.encodeInnerMessage(Go2BleProtocol.CMD_SET_OPTIONS, nextSeq(), payload))
        )
        Log.i(TAG, "Setting the camera's clock to ${plan.utcSeconds} UTC, to be ${plan.expectedOffsetMs} ms ahead of GPS time")
        return plan.expectedOffsetMs
    }

    private suspend fun answersWithin(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { state.first { it.isCameraAwake } } != null

    @androidx.annotation.VisibleForTesting
    fun setConnectionStatusForTesting(status: BleConnectionStatus, isCameraAwake: Boolean = true) {
        synchronized(subModeLock) {
            _state.update { it.copy(connectionStatus = status, isCameraAwake = isCameraAwake) }
        }
    }

    internal fun handleIncomingNotification(raw: ByteArray) {
        Log.v(TAG, "RX ${raw.toHex()}")

        // The camera's Bluetooth chip answers the wake-up authorization while the camera is off
        Go2BleProtocol.parseWakeAuthorizationReply(raw)?.let { accepted ->
            Log.i(TAG, if (accepted) "The camera accepted the wake-up authorization" else "The camera refused the wake-up authorization")
            wakeReply?.complete(accepted)
            return
        }

        val decoded = Go2BleProtocol.decodePacket(raw)
        if (decoded == null) {
            // Check for raw sync pattern: "AB BA"
            if (raw.size >= 4 && raw[0] == 0xAB.toByte() && raw[1] == 0xBA.toByte()) {
                Log.i(TAG, "Received raw AB BA sync pattern, sending 7-zero sync response")
                queuePacket(Go2BleProtocol.buildSyncResponsePacket())
            }
            return
        }

        // Anything valid from the camera, a keep-alive answer included, shows it is switched on
        lastHeardAtMs = SystemClock.elapsedRealtime()
        if (answeringSinceMs == null) {
            answeringSinceMs = lastHeardAtMs
            lastAnsweringSinceMs = lastHeardAtMs
            _state.update { it.copy(isLinkIdle = false) }
        }
        if (!_state.value.isCameraAwake) {
            Log.i(TAG, "Camera is answering")
            _state.update { it.copy(isCameraAwake = true) }
            requestStatusOnce()
            scheduleClockSync()
            // Shows whether Wake Up will work with this camera, and gets it to ask if not
            if (registrationJob?.isActive != true) getWakeAuthorizationId()?.let { registerWakeUpId(it) }
        }

        if (decoded.isSync) {
            Log.i(TAG, "Received camera sync packet (${decoded.innerData.size} bytes), replying with sync response")
            queuePacket(Go2BleProtocol.buildSyncResponsePacket())
            return
        }

        if (decoded.isMessage) {
            val inner = Go2BleProtocol.decodeInnerMessage(decoded.innerData) ?: return
            val hexPayload = inner.payload.joinToString("") { "%02x".format(it) }
            // 200 OK responses arrive for every GPS upload, ten times a second
            val level = if (inner.commandCode == 0xC8) Log.VERBOSE else Log.DEBUG
            Log.println(level, TAG, "Received camera message: code=0x${Integer.toHexString(inner.commandCode)}, seq=${inner.sequence}, size=${inner.payload.size}, payload=$hexPayload")

            when (inner.commandCode) {
                Go2BleProtocol.NOTIF_BATTERY_UPDATE -> {
                    Go2BleProtocol.parseBatteryUpdateNotification(inner.payload)?.let { battery ->
                        _state.update {
                            it.copy(batteryPercent = battery.levelPercent, isCharging = battery.onExternalPower)
                        }
                        // The low battery warning ends once the camera is charging or has charge again
                        if (battery.onExternalPower || battery.levelPercent > LOW_BATTERY_CLEARED_PERCENT) {
                            updateDetails { it.copy(batteryLow = false) }
                        }
                        Log.i(TAG, "Battery update: ${battery.levelPercent}%, external power=${battery.onExternalPower}")
                    }
                }

                Go2BleProtocol.NOTIF_BATTERY_LOW -> {
                    Log.w(TAG, "Camera reports its battery is low")
                    updateDetails { it.copy(batteryLow = true) }
                }

                Go2BleProtocol.NOTIF_STORAGE_FULL -> {
                    Log.w(TAG, "Camera reports its storage is full")
                    updateDetails { it.copy(cardState = Go2BleProtocol.CardState.FULL) }
                }

                Go2BleProtocol.NOTIF_TEMPERATURE -> {
                    val high = Go2BleProtocol.parseTemperatureIsHigh(inner.payload)
                    if (high) Log.w(TAG, "Camera reports it is hot")
                    updateDetails { it.copy(temperatureHigh = high) }
                }

                Go2BleProtocol.NOTIF_CAM_WIFI_START -> {
                    Log.i(TAG, "Camera Wi-Fi AP started (0x2017)")
                    _state.update { it.copy(isCameraWifiReady = true) }
                }

                Go2BleProtocol.NOTIF_SHUTDOWN -> {
                    // Kept as the error line, which stays on screen after the link drops
                    val reason = when (Go2BleProtocol.parseShutdown(inner.payload)) {
                        Go2BleProtocol.ShutdownReason.OVERHEATED -> "Camera shut down: too hot"
                        Go2BleProtocol.ShutdownReason.BATTERY_EMPTY -> "Camera shut down: battery empty"
                    }
                    Log.w(TAG, reason)
                    _state.update { it.copy(lastError = reason) }
                }

                Go2BleProtocol.NOTIF_CURRENT_CAPTURE_STATUS -> {
                    parseCaptureStatus(inner.payload)
                }

                Go2BleProtocol.NOTIF_AUTHORIZATION_RESULT -> {
                    val result = Go2BleProtocol.parseAuthorizationResult(inner.payload)
                    Log.i(TAG, "Authorization result from the camera: $result ($hexPayload)")
                    val waiting = authorizationOutcome
                    if (waiting != null) {
                        waiting.complete(result)
                    } else if (result == Go2BleProtocol.AuthorizationResult.SUCCESS) {
                        // Allowed on the camera after the app had stopped waiting
                        setRegistration(WakeUpRegistration.AUTHORIZED)
                    }
                }

                Go2BleProtocol.NOTIF_CAPTURE_TIME_LEFT -> {
                    Go2BleProtocol.parseCaptureTimeLeft(inner.payload)?.let { seconds ->
                        updateDetails { it.copy(captureSecondsLeft = seconds) }
                    }
                }

                Go2BleProtocol.NOTIF_STORAGE_UPDATE -> {
                    val cardState = Go2BleProtocol.parseStorageUpdate(inner.payload)
                    updateDetails { it.copy(cardState = cardState) }
                }

                Go2BleProtocol.NOTIF_SUB_MODE_CHANGE -> {
                    Go2BleProtocol.parseSubModeNotification(inner.payload)?.let { subModes ->
                        Log.i(TAG, "Camera mode: photo sub-mode ${subModes.photo}, video sub-mode ${subModes.video}")
                        onSubModes(subModes)
                    }
                }

                Go2BleProtocol.NOTIF_CHARGE_BOX_STATUS -> {
                    Go2BleProtocol.parseChargeBoxStatus(inner.payload)?.let { pod ->
                        updateDetails { it.copy(pod = pod) }
                    }
                }

                Go2BleProtocol.NOTIF_PERIODIC_STATUS -> {
                    when (Go2BleProtocol.parseCaptureStep(inner.payload)) {
                        Go2BleProtocol.CAPTURE_STEP_VIDEO_STARTING -> {
                            val startedByApp = startCommandAtMs?.let {
                                SystemClock.elapsedRealtime() - it <= START_COMMAND_NOTICE_WINDOW_MS
                            } == true
                            // A recording started from the app is already streamed from its command
                            if (!startedByApp || _state.value.gpsStreamStartAtMs == null) markRecordingStart(0L)
                            // The notice names the mode before the capture status does
                            Go2BleProtocol.parseCaptureStepState(inner.payload)
                                ?.takeIf { Go2BleProtocol.isRecordingCaptureState(it) }
                                ?.let { mode -> updateDetails { it.copy(recordingState = mode) } }
                        }
                        Go2BleProtocol.CAPTURE_STEP_STOPPING, Go2BleProtocol.CAPTURE_STEP_DONE ->
                            if (Go2BleProtocol.captureStepEndsRecording(inner.payload)) markRecordingStop()
                    }
                }

                0xC8 -> { // 200 OK Response
                    Log.v(TAG, "Camera returned 200 OK for seq ${inner.sequence}")
                    commandReplies.remove(inner.sequence)?.complete(CameraReply(inner.commandCode, inner.payload))
                    // Replies carry the sequence number of the request they answer
                    if (inner.sequence == captureStatusQuerySeq) {
                        captureStatusQuerySeq = -1
                        Go2BleProtocol.parseCaptureStatusReply(inner.payload)?.let { onCaptureStatusReply(it) }
                    }
                    if (inner.sequence == statusOptionsQuerySeq) {
                        statusOptionsQuerySeq = -1
                        Go2BleProtocol.parseStatusOptionsReply(inner.payload)?.let { onStatusOptionsReply(it) }
                    }
                    if (inner.sequence == authorizationCheckSeq) {
                        Log.i(TAG, "Authorization check reply: $hexPayload")
                        val status = Go2BleProtocol.parseCheckAuthorizationReply(inner.payload)
                        if (status != null) {
                            authorizationCheckSeq = -1
                            authorizationCheckReply?.complete(status)
                        } else {
                            // Another request's reply under the check's number; its own may still come
                            Log.w(TAG, "Not an answer to the authorization check, still waiting for one")
                        }
                    }
                    if (inner.sequence == wifiInfoQuerySeq) {
                        wifiInfoQuerySeq = -1
                        wifiInfoReply?.complete(Go2BleProtocol.parseWifiInfoReply(inner.payload))
                    }
                    if (inner.sequence == deviceIdentityQuerySeq) {
                        deviceIdentityQuerySeq = -1
                        Go2BleProtocol.parseDeviceIdentityReply(inner.payload)?.let { identity ->
                            _state.update { cur ->
                                val model = Insta360CameraModel.resolveByIdentity(
                                    deviceType = identity.cameraType,
                                    deviceName = cur.deviceName,
                                    serialNumber = identity.serialNumber
                                ) ?: cur.cameraModel
                                cur.copy(
                                    reportedDeviceType = identity.cameraType ?: cur.reportedDeviceType,
                                    reportedSerialNumber = identity.serialNumber ?: cur.reportedSerialNumber,
                                    cameraModel = model
                                )
                            }
                        }
                    }
                    clockQueries.remove(inner.sequence)?.let { sentAt ->
                        Go2BleProtocol.parseClockReply(inner.payload)?.let { seconds ->
                            clockAnswers.add(CameraClock.Reading(sentAt, SystemClock.elapsedRealtime(), seconds))
                        }
                    }
                    if (inner.sequence == startCaptureSeq) {
                        startCaptureSeq = -1
                    }
                    if (inner.sequence == takePictureSeq) {
                        takePictureSeq = -1
                        photoTimeoutJob?.cancel()
                        Log.i(TAG, "Camera took the photo")
                        _state.update { it.copy(photosTaken = it.photosTaken + 1, isTakingPhoto = false) }
                    }
                    if (inner.sequence == stopCaptureSeq) {
                        stopCaptureSeq = -1
                        Go2BleProtocol.parseCapturedFilePath(inner.payload)?.let { path ->
                            val name = path.substringAfterLast('/')
                            val seconds = Go2BleProtocol.parseCapturedFileSeconds(inner.payload)
                            Log.i(TAG, "Camera saved $name")
                            _state.update { it.copy(lastVideoFile = name, lastVideoSeconds = seconds) }
                        }
                    }
                    val confirmedSubModes = synchronized(subModeLock) {
                        val pending = pendingSubModeWrites.remove(inner.sequence)
                        if (pending != null && pending.generation > lastAppliedSubModeGeneration) {
                            pendingSubModeWrites.entries.removeAll { it.value.generation <= pending.generation }
                            val hasNewerPending = pendingSubModeWrites.values.any { it.generation > pending.generation }
                            if (!hasNewerPending) {
                                lastAppliedSubModeGeneration = pending.generation
                                deferredConfirmedSubMode = null
                                applySubModesLocked(pending.subModes)
                                pending.subModes
                            } else {
                                if (deferredConfirmedSubMode == null || pending.generation > deferredConfirmedSubMode!!.generation) {
                                    deferredConfirmedSubMode = pending
                                }
                                null
                            }
                        } else {
                            null
                        }
                    }
                    if (confirmedSubModes != null) {
                        Log.i(
                            TAG,
                            "Camera confirmed sub-mode switch seq=${inner.sequence}: photo=${confirmedSubModes.photo}, video=${confirmedSubModes.video}"
                        )
                    }
                }

                in 100..599 -> {
                    Log.w(TAG, "Camera returned status ${inner.commandCode} for seq ${inner.sequence}: $hexPayload")
                    commandReplies.remove(inner.sequence)?.complete(CameraReply(inner.commandCode, inner.payload))
                    synchronized(subModeLock) {
                        if (pendingSubModeWrites.remove(inner.sequence) != null) {
                            promoteDeferredSubModeIfReadyLocked()
                        }
                    }
                    if (inner.sequence == authorizationCheckSeq) {
                        authorizationCheckSeq = -1
                        authorizationCheckReply?.complete(null)
                    }
                    if (inner.sequence == wifiInfoQuerySeq) {
                        wifiInfoQuerySeq = -1
                        wifiInfoReply?.complete(null)
                    }
                    if (inner.sequence == takePictureSeq) {
                        takePictureSeq = -1
                        photoTimeoutJob?.cancel()
                        _state.update { it.copy(photosFailed = it.photosFailed + 1, isTakingPhoto = false) }
                    }
                    if (inner.sequence == startCaptureSeq) {
                        startCaptureSeq = -1
                        captureChangeTimeoutJob?.cancel()
                        markRecordingStop()
                        _state.update {
                            it.copy(
                                isCaptureStarting = false,
                                lastError = "Camera refused to start recording (status ${inner.commandCode})"
                            )
                        }
                    }
                    if (inner.sequence == stopCaptureSeq) {
                        stopCaptureSeq = -1
                        captureChangeTimeoutJob?.cancel()
                        _state.update { it.copy(isCaptureStopping = false) }
                        queryCaptureStatus()
                    }
                }
            }
        }
    }

    private fun updateDetails(change: (CameraDetails) -> CameraDetails) {
        _state.update { it.copy(details = change(it.details)) }
    }

    /** Keeps the camera's reported mode, and the sub-mode of that mode for switching back to it. */
    private fun onSubModes(subModes: Go2BleProtocol.SubModes) {
        synchronized(subModeLock) {
            onSubModesLocked(subModes)
        }
    }

    private fun onSubModesLocked(subModes: Go2BleProtocol.SubModes) {
        val maxPendingGen = pendingSubModeWrites.values.maxOfOrNull { it.generation }
        val matchingOlder = if (maxPendingGen != null) {
            pendingSubModeWrites.values
                .filter { it.subModes == subModes && it.generation < maxPendingGen }
                .maxByOrNull { it.generation }
        } else {
            null
        }
        if (matchingOlder != null) {
            pendingSubModeWrites.entries.removeAll { it.value.generation <= matchingOlder.generation }
            if (deferredConfirmedSubMode == null || matchingOlder.generation > deferredConfirmedSubMode!!.generation) {
                deferredConfirmedSubMode = matchingOlder
            }
        } else {
            val gen = ++subModeGeneration
            lastAppliedSubModeGeneration = gen
            deferredConfirmedSubMode = null
            pendingSubModeWrites.clear()
            applySubModesLocked(subModes)
        }
    }

    private fun promoteDeferredSubModeIfReadyLocked() {
        if (pendingSubModeWrites.isNotEmpty()) return
        val deferred = deferredConfirmedSubMode ?: return
        if (deferred.generation > lastAppliedSubModeGeneration) {
            lastAppliedSubModeGeneration = deferred.generation
            deferredConfirmedSubMode = null
            applySubModesLocked(deferred.subModes)
        } else {
            deferredConfirmedSubMode = null
        }
    }

    private fun applySubModesLocked(subModes: Go2BleProtocol.SubModes) {
        if (subModes.photo in 0 until Go2BleProtocol.SUB_MODE_NONE) lastPhotoSubMode = subModes.photo
        if (subModes.video in 0 until Go2BleProtocol.SUB_MODE_NONE) lastVideoSubMode = subModes.video
        updateDetails { it.copy(subModes = subModes) }
    }

    /**
     * Updates the camera's active sub-modes when reported by an auxiliary transport (e.g., TCP port
     * 6666 during Live View while BLE `0x2053` notifications are suppressed) and invalidates older
     * in-flight BLE sub-mode write expectations.
     */
    fun updateSubModesFromExternalTransport(subModes: Go2BleProtocol.SubModes) {
        synchronized(subModeLock) {
            if (_state.value.connectionStatus != BleConnectionStatus.CONNECTED) return
            Log.i(TAG, "External transport camera mode: photo sub-mode ${subModes.photo}, video sub-mode ${subModes.video}")
            onSubModesLocked(subModes)
        }
    }

    /**
     * Updates remaining recording time or photo count when reported by an auxiliary transport with
     * the same semantics as BLE `NOTIF_CAPTURE_TIME_LEFT`.
     */
    fun updateCaptureSecondsLeftFromExternalTransport(secondsLeft: Int) {
        if (secondsLeft < 0) return
        synchronized(subModeLock) {
            if (_state.value.connectionStatus != BleConnectionStatus.CONNECTED) return
            updateDetails { it.copy(captureSecondsLeft = secondsLeft) }
        }
    }

    /**
     * Returns the latest in-flight requested sub-modes if a mode switch is pending, or the last
     * confirmed `details.subModes` otherwise.
     */
    fun effectiveSubModes(): Go2BleProtocol.SubModes? = synchronized(subModeLock) {
        pendingSubModeWrites.values.maxByOrNull { it.generation }?.subModes
            ?: _state.value.details.subModes
    }

    /**
     * The camera's answer to the status request sent on connecting. It fills in what the camera
     * would otherwise only send when something next changes.
     */
    private fun onStatusOptionsReply(reply: Go2BleProtocol.StatusOptions) {
        Log.i(TAG, "Status on connecting: battery=${reply.battery}, time left=${reply.captureSecondsLeft} s, " +
            "storage=${reply.cardState}, pod=${reply.pod}, sub-modes=${reply.subModes}")
        reply.subModes?.let { onSubModes(it) }
        _state.update { state ->
            state.copy(
                batteryPercent = reply.battery?.levelPercent ?: state.batteryPercent,
                isCharging = reply.battery?.onExternalPower ?: state.isCharging,
                details = state.details.copy(
                    captureSecondsLeft = reply.captureSecondsLeft ?: state.details.captureSecondsLeft,
                    cardState = reply.cardState ?: state.details.cardState,
                    freeSpaceBytes = reply.freeSpaceBytes ?: state.details.freeSpaceBytes,
                    totalSpaceBytes = reply.totalSpaceBytes ?: state.details.totalSpaceBytes,
                    pod = reply.pod ?: state.details.pod
                )
            )
        }
    }

    /**
     * The camera's answer to the capture status request sent on connecting. If it is already
     * recording, the GPS stream starts from before the clip's first frame, worked back from the
     * time recorded so far, so the part that was missed is sent too, as records without a fix
     * where there are no remembered fixes. A recording whose stream was held goes on from where
     * it was instead.
     */
    private fun onCaptureStatusReply(reply: Go2BleProtocol.CaptureStatusReply) {
        Log.i(TAG, "Capture status on connecting: state=${reply.captureState}, recorded ${reply.captureSeconds} s")
        if (!Go2BleProtocol.isRecordingCaptureState(reply.captureState)) {
            forgetHeldStream()
            return
        }
        // A start notice may have arrived in the meantime; then the start was seen after all
        if (_state.value.gpsStreamStartAtMs != null) return

        val startInMs = -(reply.captureSeconds * 1000L + JOINED_RECORDING_STREAM_EXTRA_MS)
        if (!carryOnHeldStream(SystemClock.elapsedRealtime() + startInMs)) markRecordingStart(startInMs)
        _state.update {
            it.copy(
                isRecording = true,
                isCaptureStarting = false,
                joinedRecordingSeconds = reply.captureSeconds,
                details = it.details.copy(recordingState = reply.captureState)
            )
        }
    }

    private fun parseCaptureStatus(payload: ByteArray) {
        // Notification 0x2010 is CaptureStatus; field 1 (tag 0x08) is the CameraCaptureState.
        if (payload.isEmpty()) return
        try {
            val captureState = Go2BleProtocol.parseCaptureState(payload)
            val isRecording = Go2BleProtocol.isRecordingCaptureState(captureState)
            captureChangeTimeoutJob?.cancel()
            _state.update { it.copy(isRecording = isRecording, isCaptureStarting = false, isCaptureStopping = false) }
            Log.i(TAG, "Parsed capture status: isRecording=$isRecording (state=$captureState)")

            if (!isRecording) {
                markRecordingStop()
            } else {
                val current = _state.value
                if (current.gpsStreamStartAtMs == null && current.joinedRecordingSeconds == null &&
                    current.heldStreamStartAtMs == null
                ) {
                    // Recording without the start notice having been seen
                    markRecordingStart(-STREAM_START_BEFORE_CAPTURE_STATUS_MS)
                }
                updateDetails { it.copy(recordingState = captureState) }
            }
        } catch (_: Exception) {}
    }

    /**
     * Records the moment, [startInMs] from now, from which the recording now starting, or already
     * running, has its GPS streamed: a little before its first frame (STREAM_START_* and the
     * notes beside it).
     */
    private fun markRecordingStart(startInMs: Long) {
        val startAt = SystemClock.elapsedRealtime() + startInMs
        gpsQueue.clear()
        _state.update {
            it.copy(gpsStreamStartAtMs = startAt, heldStreamStartAtMs = null, lastVideoFile = null, lastVideoSeconds = null)
        }
        Log.i(TAG, "Recording start, GPS streamed from $startInMs ms from now")
    }

    private fun markRecordingStop() {
        val current = _state.value
        if (current.gpsStreamStartAtMs != null || current.heldStreamStartAtMs != null) {
            Log.i(TAG, "Recording stop")
            // Read again for the next recording, in case the clock has drifted or been set
            if (cameraIsOn()) scheduleClockSync()
        }
        _state.update {
            it.copy(
                gpsStreamStartAtMs = null,
                heldStreamStartAtMs = null,
                joinedRecordingSeconds = null,
                details = it.details.copy(recordingState = null)
            )
        }
        gpsQueue.clear()
    }

    /**
     * Stops sending the recording's GPS while it may still be running: the camera has stopped
     * answering, its link has ended, or it has been told to stop, which may not get through. The
     * records that have not reached it are kept until it says whether the recording goes on.
     */
    private fun holdStream() {
        if (_state.value.gpsStreamStartAtMs == null) return
        Log.i(TAG, "GPS stream held until the camera says whether its recording goes on")
        heardBeforeHoldAtMs = lastHeardAtMs
        _state.update {
            // The silence and the link's end can be noticed at the same moment, on two threads
            val startAt = it.gpsStreamStartAtMs ?: return@update it
            it.copy(
                gpsStreamStartAtMs = null,
                heldStreamStartAtMs = startAt,
                joinedRecordingSeconds = null,
                details = it.details.copy(recordingState = null)
            )
        }
    }

    /**
     * Goes on with the held GPS stream when the recording the camera is running, which began at
     * about [startedAtMs], is the one it was held for. Sent again from the beginning instead, as
     * for a recording joined late, the clip would hold the first part twice, which puts the rest
     * in the wrong place. Returns false when it is another recording, or no stream is held.
     */
    private fun carryOnHeldStream(startedAtMs: Long): Boolean {
        val heldStart = _state.value.heldStreamStartAtMs ?: return false
        if (!isSameRecording(startedAtMs, heldStart, heardBeforeHoldAtMs)) return false
        Log.i(TAG, "The same recording is still running: its GPS goes on, with ${gpsQueue.size} records waiting")
        _state.update { it.copy(gpsStreamStartAtMs = heldStart, heldStreamStartAtMs = null) }
        writeChannel.trySend(gpsReady)
        return true
    }

    /** Drops a held GPS stream: its recording has ended, or the other device sends its GPS now. */
    fun forgetHeldStream() {
        if (_state.value.heldStreamStartAtMs != null) markRecordingStop()
    }

    private fun queuePacket(packet: ByteArray) {
        onPacketQueuedForTesting?.let { hook ->
            hook(packet)
            if (activeGatt == null || writeCharacteristic == null) return
        }
        writeChannel.trySend(packet)
    }

    /**
     * What became of a write: confirmed by the camera's Bluetooth, sent but not confirmed in time,
     * or not sent, as the phone's refuses it while the one before is held up and fails it when the
     * link ends.
     */
    private enum class WriteResult { CONFIRMED, UNCONFIRMED, NOT_SENT }

    @SuppressLint("MissingPermission")
    private suspend fun performGattWrite(packet: ByteArray): WriteResult {
        val gatt = activeGatt
        val char = writeCharacteristic
        if (gatt == null || char == null) {
            clearPendingSubModeWriteForPacket(packet)
            return WriteResult.NOT_SENT
        }
        Log.v(TAG, "TX ${packet.toHex()}")

        var retries = 3
        while (retries > 0) {
            val ack = CompletableDeferred<Boolean>()
            pendingWriteAck = ack

            val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val status = gatt.writeCharacteristic(char, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                status == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.value = packet
                @Suppress("DEPRECATION")
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }

            if (initiated) {
                return when (withTimeoutOrNull(1000) { ack.await() }) {
                    true -> WriteResult.CONFIRMED
                    false -> WriteResult.NOT_SENT
                    null -> WriteResult.UNCONFIRMED
                }
            } else {
                retries--
                if (retries > 0) {
                    kotlinx.coroutines.delay(100)
                } else {
                    Log.w(TAG, "Failed to initiate GATT write on ${char.uuid} after retries")
                    clearPendingSubModeWriteForPacket(packet)
                }
            }
        }
        return WriteResult.NOT_SENT
    }

    private fun clearPendingSubModeWriteForPacket(packet: ByteArray) {
        synchronized(subModeLock) {
            if (pendingSubModeWrites.isEmpty()) return
        }
        val inner = Go2BleProtocol.decodePacket(packet)
            ?.takeIf { it.isMessage }
            ?.let { Go2BleProtocol.decodeInnerMessage(it.innerData) }
            ?: return
        synchronized(subModeLock) {
            if (pendingSubModeWrites.remove(inner.sequence) != null) {
                promoteDeferredSubModeIfReadyLocked()
            }
        }
    }

    /**
     * Switches the camera to Photo ([photo] true) or Video, in the sub-mode it was last seen in
     * for that mode. The camera confirms with `CMD_SET_OPTIONS` (0xC8) and/or a sub-mode notification.
     */
    fun setCameraMode(photo: Boolean) {
        val subMode = synchronized(subModeLock) {
            if (photo) lastPhotoSubMode else lastVideoSubMode
        }
        sendSubMode(photo, subMode)
    }

    /** Switches the camera to [mode]. The camera confirms with `CMD_SET_OPTIONS` (0xC8) and/or a sub-mode notification. */
    fun setCameraMode(mode: CameraMode) {
        sendSubMode(mode.isPhoto, mode.subMode)
    }

    private fun sendSubMode(photo: Boolean, subMode: Int) {
        if (onPacketQueuedForTesting == null && (activeGatt == null || writeCharacteristic == null)) {
            return
        }
        val targetSubModes = if (photo) {
            Go2BleProtocol.SubModes(photo = subMode, video = Go2BleProtocol.SUB_MODE_NONE)
        } else {
            Go2BleProtocol.SubModes(photo = Go2BleProtocol.SUB_MODE_NONE, video = subMode)
        }
        val payload = Go2BleProtocol.buildSetSubModePayload(photo, subMode)
        synchronized(subModeLock) {
            val seq = nextSeq()
            val gen = ++subModeGeneration
            pendingSubModeWrites[seq] = PendingSubModeWrite(targetSubModes, gen)
            Log.i(TAG, "Switching the camera to ${if (photo) "Photo" else "Video"}, sub-mode $subMode, seq=$seq")
            queuePacket(
                Go2BleProtocol.encodeMessagePacket(
                    Go2BleProtocol.encodeInnerMessage(Go2BleProtocol.CMD_SET_OPTIONS, seq, payload)
                )
            )
        }
    }

    /**
     * Takes a photo, or an HDR set when [mode] is HDR Photo. A plain take-picture command puts
     * a GO 3S back in single Photo first.
     */
    fun takePhoto(mode: CameraMode? = null) {
        val command = mode?.startCommand ?: Go2BleProtocol.CMD_TAKE_PICTURE
        val seq = nextSeq()
        takePictureSeq = seq
        val inner = Go2BleProtocol.encodeInnerMessage(command, seq, mode?.startPayload() ?: ByteArray(0))
        val packet = Go2BleProtocol.encodeMessagePacket(inner)
        queuePacket(packet)

        // Also queue Architecture A fallback if write characteristic is CE81
        if (writeCharacteristic?.uuid == WRITE_CE81) {
            queuePacket(Go2BleProtocol.REMOTE_CMD_SHUTTER)
        }

        _state.update { it.copy(isTakingPhoto = true) }
        photoTimeoutJob?.cancel()
        photoTimeoutJob = scope.launch {
            delay(PHOTO_ANSWER_TIMEOUT_MS)
            if (takePictureSeq == seq) {
                takePictureSeq = -1
                Log.w(TAG, "No answer to the photo command after ${PHOTO_ANSWER_TIMEOUT_MS / 1000} s")
                _state.update { it.copy(isTakingPhoto = false) }
            }
        }
    }

    /** A photo waiting for its answer when the link ends gets none; the state's flag is cleared with the rest. */
    private fun forgetPhotoInProgress() {
        takePictureSeq = -1
        photoTimeoutJob?.cancel()
    }

    /**
     * Lets go of the sequence numbers of requests still waiting for a reply when a link ends, as
     * none will come on it. Left set, one could take the reply to a later request that reuses
     * the number once the count wraps.
     */
    internal fun forgetPendingReplies() {
        captureStatusQuerySeq = -1
        statusOptionsQuerySeq = -1
        authorizationCheckSeq = -1
        wifiInfoQuerySeq = -1
        deviceIdentityQuerySeq = -1
        startCaptureSeq = -1
        stopCaptureSeq = -1
        clockQueries.clear()
        for (seq in commandReplies.keys) commandReplies.remove(seq)?.complete(null)
        synchronized(subModeLock) {
            pendingSubModeWrites.clear()
            deferredConfirmedSubMode = null
            subModeGeneration++
            lastAppliedSubModeGeneration = subModeGeneration
        }
    }

    /**
     * Starts a recording in [mode], or a timelapse, interval or starlapse run; normal video when
     * it is null. A plain start command puts a GO 3S back in normal Video first.
     */
    fun startRecording(mode: CameraMode? = null) {
        val command = mode?.startCommand ?: Go2BleProtocol.CMD_START_CAPTURE
        val seq = nextSeq()
        startCaptureSeq = seq
        val inner = Go2BleProtocol.encodeInnerMessage(command, seq, mode?.startPayload() ?: ByteArray(0))
        val packet = Go2BleProtocol.encodeMessagePacket(inner)
        queuePacket(packet)

        if (writeCharacteristic?.uuid == WRITE_CE81) {
            queuePacket(Go2BleProtocol.REMOTE_CMD_SHUTTER)
        }

        startCommandAtMs = SystemClock.elapsedRealtime()
        markRecordingStart(0L)

        // The camera takes a few seconds to start. isRecording is set when its capture status
        // notification arrives, so the timer lines up with the clip.
        _state.update { it.copy(isCaptureStarting = true) }
        captureChangeTimeoutJob?.cancel()
        captureChangeTimeoutJob = scope.launch {
            delay(CAPTURE_CHANGE_TIMEOUT_MS)
            if (startCaptureSeq == seq) startCaptureSeq = -1
            if (!_state.value.isRecording) markRecordingStop()
            _state.update { it.copy(isCaptureStarting = false) }
        }
    }

    /**
     * Stops the recording or run, with the stop command of the mode the camera is in, so one
     * started with the camera's own button stops too.
     */
    fun stopRecording() {
        val mode = _state.value.details.recordingState?.let { CameraMode.ofCaptureState(it) }
            ?: _state.value.details.subModes?.let { CameraMode.of(it) }?.takeIf { it.isContinuous }
        // The camera's reply to this command carries the name of the video file
        val seq = nextSeq()
        stopCaptureSeq = seq
        val command = mode?.stopCommand ?: Go2BleProtocol.CMD_STOP_CAPTURE
        val inner = Go2BleProtocol.encodeInnerMessage(command, seq, mode?.stopPayload() ?: ByteArray(0))
        val packet = Go2BleProtocol.encodeMessagePacket(inner)
        queuePacket(packet)

        if (writeCharacteristic?.uuid == WRITE_CE81) {
            queuePacket(Go2BleProtocol.REMOTE_CMD_SHUTTER)
        }

        // Its GPS ends here, unless the command does not get through and it goes on recording
        holdStream()

        // As with start, the camera's capture status ends the recording state. If it never
        // arrives, the timeout clears it.
        _state.update { it.copy(isCaptureStopping = true) }
        captureChangeTimeoutJob?.cancel()
        captureChangeTimeoutJob = scope.launch {
            delay(CAPTURE_CHANGE_TIMEOUT_MS)
            _state.update { it.copy(isRecording = false, isCaptureStopping = false) }
            // The camera is answering but has not said that it stopped, so it is asked
            if (_state.value.heldStreamStartAtMs != null) queryCaptureStatus()
        }
    }

    /**
     * Asks the camera whether it is recording. Sent on connecting, to notice a recording that
     * was started before the app was there to see it.
     */
    private fun queryCaptureStatus() {
        val seq = nextSeq()
        captureStatusQuerySeq = seq
        val inner = Go2BleProtocol.encodeInnerMessage(Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS, seq)
        queuePacket(Go2BleProtocol.encodeMessagePacket(inner))
    }

    /**
     * Asks the camera for its battery, recording time left, storage state and Action Pod. Sent
     * on connecting, because the camera otherwise reports these only when they next change.
     */
    private fun queryStatusOptions() {
        val seq = nextSeq()
        statusOptionsQuerySeq = seq
        val inner = Go2BleProtocol.encodeInnerMessage(
            Go2BleProtocol.CMD_GET_OPTIONS,
            seq,
            Go2BleProtocol.buildStatusOptionsRequest()
        )
        queuePacket(Go2BleProtocol.encodeMessagePacket(inner))
    }

    private fun queryDeviceIdentity() {
        val seq = nextSeq()
        deviceIdentityQuerySeq = seq
        val inner = Go2BleProtocol.encodeInnerMessage(
            Go2BleProtocol.CMD_GET_OPTIONS,
            seq,
            Go2BleProtocol.buildDeviceIdentityRequest()
        )
        queuePacket(Go2BleProtocol.encodeMessagePacket(inner))
    }

    /**
     * Queues one GPS sample for the camera.
     *
     * Every sample is sent, in order, and samples that are waiting go out at a steady pace, not
     * all together: the camera drops records that arrive in a burst.
     */
    fun addGpsFix(
        timestampMs: Long,
        latitude: Double,
        longitude: Double,
        speedMps: Double,
        bearingDegrees: Double,
        altitudeMeters: Double,
        hasFix: Boolean = true
    ) {
        val current = _state.value
        // One made as the stream is being held is kept with the others
        if (current.gpsStreamStartAtMs == null && current.heldStreamStartAtMs == null) return
        val added = gpsQueue.add(
            Go2BleProtocol.buildGpsRecord(timestampMs, latitude, longitude, speedMps, bearingDegrees, altitudeMeters, hasFix)
        )
        if (!added) Log.w(TAG, "GPS queue full, dropped the oldest sample")
        writeChannel.trySend(gpsReady)
    }

    /** How many GPS samples are waiting to be sent. */
    fun gpsBacklog(): Int = gpsQueue.size

    private suspend fun flushGps() {
        // Nothing goes out while the stream is held
        if (_state.value.gpsStreamStartAtMs == null) return
        val waiting = gpsQueue.size
        if (waiting == 0) return

        val max = gpsPacer.take(
            SystemClock.elapsedRealtime(),
            minOf(waiting, Go2BleProtocol.gpsRecordsPerPacket(attMtu))
        )
        val batch = gpsQueue.take(max)

        if (batch.isNotEmpty()) {
            val seq = nextSeq()
            val inner = Go2BleProtocol.encodeInnerMessage(
                Go2BleProtocol.CMD_UPLOAD_GPS,
                seq,
                Go2BleProtocol.buildUploadGpsPayload(batch)
            )
            Log.v(TAG, "UploadGps seq=$seq records=${batch.size}")
            when (performGattWrite(Go2BleProtocol.encodeMessagePacket(inner))) {
                WriteResult.CONFIRMED -> gpsQueue.onConfirmed()
                WriteResult.UNCONFIRMED -> gpsQueue.onUnconfirmed()
                WriteResult.NOT_SENT -> gpsQueue.onNotSent()
            }
            _state.update { it.copy(lastGpsSentTimeMs = System.currentTimeMillis()) }
        }

        // Come back for the samples still waiting once the pace allows the next one
        if (gpsQueue.size > 0 && gpsFlushRetry?.isActive != true) {
            val waitMs = gpsPacer.waitMs(SystemClock.elapsedRealtime())
            gpsFlushRetry = scope.launch {
                delay(waitMs)
                writeChannel.trySend(gpsReady)
            }
        }
    }

    /**
     * Whether an app on this device has a link to the camera last linked to. With this app's let
     * go of, that is another app that uses it too, and the camera's link stays up for as long as
     * that one does. For the first seconds Android can still name a link that is about to end.
     */
    @SuppressLint("MissingPermission")
    fun isLinkUp(): Boolean {
        val device = linkedDevice ?: return false
        return try {
            bluetoothManager?.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED
        } catch (_: SecurityException) {
            false
        }
    }

    /** Lets go of the link and stops listening for Bluetooth, once the app is done with it. */
    fun close() {
        try {
            context.unregisterReceiver(bluetoothReceiver)
        } catch (_: IllegalArgumentException) {
            // Closed already
        }
        disconnect()
    }

    /**
     * Cleanly disconnects and releases Bluetooth resources.
     */
    @SuppressLint("MissingPermission")
    fun disconnect() {
        // Cleared first, so that the link ending here is not taken for one that dropped
        synchronized(linkLock) { reconnectJob?.cancel() }
        idleLinkJob?.cancel()
        clockJob?.cancel()
        captureChangeTimeoutJob?.cancel()
        gpsFlushRetry?.cancel()
        wakeJob?.cancel()
        wakeJob = null
        wakeOnNextConnect = false
        answeringSinceMs = null
        lastAnsweringSinceMs = null
        stopScan()
        stopKeepAlive()
        pendingWriteAck?.complete(false)
        drainWriteQueue()
        gpsQueue.onLinkEnded()
        // A stream already held stays held, as when the link opened again to look for the camera
        // is let go because it does not answer
        if (_state.value.gpsStreamStartAtMs != null) markRecordingStop()
        forgetPhotoInProgress()
        val oldGatt = activeGatt
        activeGatt = null
        oldGatt?.disconnect()
        oldGatt?.close()
        if (oldGatt != null) letGoAtMs = SystemClock.elapsedRealtime()
        writeCharacteristic = null
        attMtu = 23
        registrationJob?.cancel()
        synchronized(subModeLock) {
            forgetPendingReplies()
            _state.update {
                it.copy(
                    connectionStatus = BleConnectionStatus.DISCONNECTED,
                    isReconnecting = false,
                    isWaitingForBluetooth = false,
                    isWaking = false,
                    isLinkIdle = false,
                    isCameraAwake = false,
                    isRecording = false,
                    isCaptureStarting = false,
                    isCaptureStopping = false,
                    isTakingPhoto = false,
                    batteryPercent = null,
                    isCharging = false,
                    cameraClockAtBootMs = null,
                    cameraModel = null,
                    reportedDeviceType = null,
                    reportedSerialNumber = null,
                    isCameraWifiReady = false,
                    details = CameraDetails(),
                    wakeUpRegistration = it.wakeUpRegistration.afterLinkDown()
                )
            }
        }
    }

    /** What the camera last said about the ID stays when the link goes down; a question cut short does not. */
    private fun WakeUpRegistration.afterLinkDown(): WakeUpRegistration = when (this) {
        WakeUpRegistration.CHECKING, WakeUpRegistration.CONFIRM_ON_CAMERA -> WakeUpRegistration.NONE
        else -> this
    }
}
