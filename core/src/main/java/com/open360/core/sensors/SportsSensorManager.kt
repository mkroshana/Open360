package com.open360.core.sensors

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
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import kotlin.concurrent.thread

enum class SensorKind { HEART_RATE, CADENCE, POWER }

/** A sports sensor the app knows: its address, its name and what it measures. */
data class SensorDevice(
    val address: String,
    val name: String,
    val kinds: Set<SensorKind>,
    // Whether the address is a random one, as the sensor's advertisement said; null when not known
    val randomAddress: Boolean? = null
) {
    /** As it is saved: address, name and kinds, then the kind of address when that is known. */
    fun toEntry(): String = listOfNotNull(
        address,
        name.replace('|', ' '),
        kinds.joinToString(",") { it.name },
        randomAddress?.let { if (it) RANDOM else PUBLIC }
    ).joinToString("|")

    companion object {
        private const val RANDOM = "RANDOM"
        private const val PUBLIC = "PUBLIC"

        fun fromEntry(entry: String): SensorDevice? {
            val parts = entry.split('|')
            // Entries saved by earlier versions do not have the kind of address
            if (parts.size !in 3..4) return null
            val kinds = parts[2].split(',').mapNotNull { name -> SensorKind.entries.firstOrNull { it.name == name } }.toSet()
            val random = when (parts.getOrNull(3)) {
                RANDOM -> true
                PUBLIC -> false
                else -> null
            }
            return SensorDevice(parts[0], parts[1], kinds, random)
        }
    }
}

/** A saved sensor as it is now: whether it is linked and its latest readings. */
data class SensorStatus(
    val device: SensorDevice,
    val connected: Boolean = false,
    val reconnecting: Boolean = false,
    val heartRateBpm: Int? = null,
    val cadenceRpm: Int? = null,
    val powerWatts: Int? = null
)

data class SportsSensorsState(
    val saved: List<SensorStatus> = emptyList(),
    val scanning: Boolean = false,
    val found: List<SensorDevice> = emptyList()
)

/**
 * Keeps links to the sports sensors the user has added (heart rate, cadence, power, over the
 * standard Bluetooth profiles in [SensorProfiles]) and logs their readings with the time they
 * arrived, so a recording's FIT file can be given the readings taken during it.
 *
 * Each saved sensor gets its own link, opened with autoConnect so Android links again whenever
 * it is in range and sending. When Android refuses to wait for an address (status 135), a direct
 * link is tried once instead; if that does not come up, the sensor is left unlinked for [reconnect].
 * These are separate from the camera's link. [reconnect] tries a direct link instead, which links
 * within seconds when the sensor is sending.
 *
 * The links end when Bluetooth goes off and are opened again once it is back on.
 */
class SportsSensorManager(private val context: Context) {

    companion object {
        private const val TAG = "SportsSensors"
        private const val PREFS = "open360_sensors"
        private const val PREF_SAVED = "saved_sensors"
        private const val SCAN_MS = 20_000L

        // Android refuses an app's sixth scan in 30 s. One at most for the saved sensors in that
        // time leaves four for the camera, which is looked for too each time Bluetooth is back
        private const val SEARCH_APART_MS = 31_000L

        // Readings are kept this long, enough for any recording
        private const val KEEP_READINGS_MS = 4 * 60 * 60 * 1000L

        // A reading older than this no longer shows as the sensor's current value
        private const val CURRENT_FOR_MS = 5_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(SportsSensorsState(saved = loadSaved().map { SensorStatus(it) }))
    val state: StateFlow<SportsSensorsState> = _state.asStateFlow()

    // Used on the main thread only, where the links' callbacks and Bluetooth going off are told
    // too, so a link cannot be put in after it has ended
    private val links = HashMap<String, Link>()
    // Sensors whose automatic direct link has been used up, cleared by a reading, endLinks and start
    private val directTried = HashSet<String>()
    private val lastReadingMs = HashMap<Pair<String, SensorKind>, Long>()
    private var started = false

    // What ends the scan that is running, for Add Sensor and for the saved sensors in `search`
    private var endScan: (() -> Unit)? = null
    private val scanTimeout = Runnable { stopScan() }
    private val search = SensorSearch(SEARCH_APART_MS)
    private var endSearch: (() -> Unit)? = null
    private val searchStart = Runnable { startSearch() }
    private val searchTimeout = Runnable { stopSearch() }

    // Android does not tell an app that its links end when Bluetooth goes off (seen with the
    // camera's on 2026-12-24)
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> endLinks()
                BluetoothAdapter.STATE_ON -> start()
            }
        }
    }

    // Readings by kind, in time order; guarded by `log`
    private val log = mapOf(
        SensorKind.HEART_RATE to ArrayList<SensorReading>(),
        SensorKind.CADENCE to ArrayList<SensorReading>(),
        SensorKind.POWER to ArrayList<SensorReading>()
    )

    /**
     * Starts linking to the saved sensors. Safe to call again, for example once Bluetooth
     * permission has been given: sensors already being linked to are left as they are.
     */
    fun start() {
        if (!started) {
            started = true
            // Only Android itself can send it; exported, as its Bluetooth may be the one that does
            ContextCompat.registerReceiver(
                context,
                bluetoothReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
        }
        directTried.retainAll(links.keys)
        _state.value.saved.forEach { connect(it.device) }
    }

    fun stop() {
        if (started) context.unregisterReceiver(bluetoothReceiver)
        started = false
        endLinks()
        handler.removeCallbacksAndMessages(null)
    }

    /**
     * Ends all links and scans. Android is told from a thread of its own, as a Bluetooth that is
     * going away can hold up whoever tells it.
     */
    private fun endLinks() {
        links.values.forEach { it.cancelRetry() }
        val ends = links.values.map { it::close } + listOfNotNull(endScan, endSearch)
        thread { ends.forEach { it() } }
        links.clear()
        directTried.clear()
        lastReadingMs.clear()
        endScan = null
        endSearch = null
        stopScan()
        stopSearch()
        _state.update { s ->
            s.copy(
                saved = s.saved.map {
                    it.copy(
                        connected = false,
                        reconnecting = false,
                        heartRateBpm = null,
                        cadenceRpm = null,
                        powerWatts = null
                    )
                }
            )
        }
    }

    /** The readings taken between [fromElapsedMs] and [toElapsedMs] on the monotonic clock. */
    fun readings(fromElapsedMs: Long, toElapsedMs: Long): SensorTrack = synchronized(log) {
        fun between(kind: SensorKind) = log.getValue(kind).filter { it.elapsedMs in fromElapsedMs..toElapsedMs }
        SensorTrack(between(SensorKind.HEART_RATE), between(SensorKind.CADENCE), between(SensorKind.POWER))
    }

    /** Looks for sensors advertising any of the three services, for [SCAN_MS]. */
    @SuppressLint("MissingPermission")
    fun startScan() {
        if (endScan != null) return
        endScan = scan(ScanSettings.SCAN_MODE_LOW_LATENCY, object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val uuids = result.scanRecord?.serviceUuids?.map { it.uuid }.orEmpty()
                val kinds = kindsOf(uuids)
                if (kinds.isEmpty()) return
                val name = result.scanRecord?.deviceName ?: result.device.name ?: result.device.address
                val device = SensorDevice(result.device.address, name, kinds, hasRandomAddress(result.device))
                _state.update { s ->
                    val existing = s.found.firstOrNull { it.address == device.address }
                    if (existing == null) {
                        s.copy(found = s.found + device)
                    } else if (device.kinds.all { it in existing.kinds }) {
                        s
                    } else {
                        s.copy(found = s.found.map {
                            if (it.address == device.address) it.copy(kinds = it.kinds + device.kinds) else it
                        })
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "Sensor scan failed: $errorCode")
                stopScan()
            }
        }) ?: return
        _state.update { it.copy(scanning = true, found = emptyList()) }
        handler.postDelayed(scanTimeout, SCAN_MS)
        Log.i(TAG, "Looking for sports sensors")
    }

    fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        endScan?.invoke()
        endScan = null
        _state.update { it.copy(scanning = false) }
    }

    /**
     * Starts a scan for sensors and gives what ends it, or null when it could not be started. It is
     * filtered, as Android stops a scan that is not while the screen is off.
     */
    @SuppressLint("MissingPermission")
    private fun scan(mode: Int, callback: ScanCallback): (() -> Unit)? {
        if (!canUseBluetooth() || !isBluetoothOn()) return null
        val scanner = bluetoothManager?.adapter?.bluetoothLeScanner ?: return null
        val filters = listOf(SensorProfiles.HEART_RATE_SERVICE, SensorProfiles.CSC_SERVICE, SensorProfiles.CYCLING_POWER_SERVICE)
            .map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build() }
        val settings = ScanSettings.Builder().setScanMode(mode).build()
        try {
            scanner.startScan(filters, settings, callback)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start the sensor scan", e)
            return null
        }
        // With the same scanner, as Android may give none any more while Bluetooth is going off
        return {
            try {
                scanner.stopScan(callback)
            } catch (_: Exception) {}
        }
    }

    /** Saves [device] and links to it. */
    fun add(device: SensorDevice) {
        if (_state.value.saved.any { it.device.address == device.address }) return
        _state.update { s -> s.copy(saved = s.saved + SensorStatus(device)) }
        save()
        if (started) connect(device)
    }

    /**
     * Drops [address]'s link and opens a direct one, for a sensor that has not linked again by
     * itself. If that fails (Android gives up after about 30 s) it goes back to waiting in the background.
     */
    fun reconnect(address: String) {
        val device = _state.value.saved.firstOrNull { it.device.address == address }?.device ?: return
        if (!started) start()
        links.remove(address)?.close()
        setConnected(address, false)
        if (connect(device, direct = true)) setReconnecting(address, true)
    }

    fun remove(address: String) {
        stopLookingFor(address)
        directTried -= address
        links.remove(address)?.close()
        _state.update { s -> s.copy(saved = s.saved.filterNot { it.device.address == address }) }
        save()
    }

    private fun kindsOf(services: List<UUID>): Set<SensorKind> = buildSet {
        if (SensorProfiles.HEART_RATE_SERVICE in services) add(SensorKind.HEART_RATE)
        if (SensorProfiles.CSC_SERVICE in services) add(SensorKind.CADENCE)
        if (SensorProfiles.CYCLING_POWER_SERVICE in services) {
            add(SensorKind.POWER)
            add(SensorKind.CADENCE)
        }
    }

    private fun canUseBluetooth(): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return needed.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    }

    // Android's own Bluetooth scanning can leave parts of Bluetooth working while it is off
    private fun isBluetoothOn() = bluetoothManager?.adapter?.isEnabled == true

    /**
     * Opens a link to [device] unless one is open already; true if it opened one. A sensor Android
     * no longer knows is linked to by the kind of address it was seen to have, and looked for as
     * well when that is not known either ([SensorSearch]).
     */
    @SuppressLint("MissingPermission")
    private fun connect(device: SensorDevice, direct: Boolean = false): Boolean {
        val adapter = bluetoothManager?.adapter ?: return false
        if (!canUseBluetooth() || links.containsKey(device.address)) return false
        val remote = try {
            adapter.getRemoteDevice(device.address)
        } catch (e: IllegalArgumentException) {
            return false
        }
        if (remote.type != BluetoothDevice.DEVICE_TYPE_UNKNOWN) return open(device, remote, direct)
        if (device.randomAddress == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return open(device, adapter.getRemoteLeDevice(device.address, BluetoothDevice.ADDRESS_TYPE_RANDOM), direct)
        }
        if (!open(device, remote, direct)) return false
        if (device.randomAddress == null) lookFor(device.address)
        return true
    }

    /** Opens a link to [device] at [remote]; false when it cannot be, as while Bluetooth is off, and then none is kept. */
    private fun open(device: SensorDevice, remote: BluetoothDevice, direct: Boolean): Boolean {
        if (!isBluetoothOn()) return false
        val link = Link(device, remote, direct)
        if (!link.isOpen) return false
        links[device.address] = link
        if (direct) directTried += device.address
        return true
    }

    private fun lookFor(address: String) {
        search.add(address)
        handler.removeCallbacks(searchStart)
        handler.removeCallbacks(searchTimeout)
        if (endSearch != null) {
            handler.postDelayed(searchTimeout, SCAN_MS)
        } else {
            handler.postDelayed(searchStart, search.waitMs(SystemClock.elapsedRealtime()))
        }
    }

    /**
     * Looks for the sensors in [search] until none is left, for [SCAN_MS] at most, as a sensor can
     * be out of range for hours. It listens only part of the time, so as not to be in the way of
     * the camera's link, which may be coming up at the same moment.
     */
    private fun startSearch() {
        endSearch = scan(ScanSettings.SCAN_MODE_BALANCED, object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                onSeen(result.device)
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "Search for the saved sensors failed: $errorCode")
                stopSearch()
            }
        }) ?: return stopSearch()
        search.onStart(SystemClock.elapsedRealtime())
        handler.postDelayed(searchTimeout, SCAN_MS)
        Log.i(TAG, "Looking for the saved sensors")
    }

    private fun stopSearch() {
        search.clear()
        handler.removeCallbacks(searchStart)
        handler.removeCallbacks(searchTimeout)
        endSearch?.invoke()
        endSearch = null
    }

    private fun stopLookingFor(address: String) {
        search.drop(address)
        if (search.isOver) stopSearch()
    }

    /**
     * A sensor being looked for is there. Its link is opened again, as Android goes by the kind of
     * address it took the sensor to have when the link was opened, and directly, as it is sending now.
     */
    private fun onSeen(remote: BluetoothDevice) {
        val address = remote.address
        if (address !in search) return
        stopLookingFor(address)
        hasRandomAddress(remote)?.let { random ->
            _state.update { s ->
                s.copy(saved = s.saved.map {
                    if (it.device.address == address) it.copy(device = it.device.copy(randomAddress = random)) else it
                })
            }
            save()
        }
        val device = _state.value.saved.firstOrNull { it.device.address == address }?.device ?: return
        links.remove(address)?.close()
        if (!open(device, remote, direct = true)) setReconnecting(address, false)
    }

    /** Whether a sensor seen in a scan has a random address; null when Android does not say, as before Android 15. */
    private fun hasRandomAddress(seen: BluetoothDevice): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null
        return when (seen.addressType) {
            BluetoothDevice.ADDRESS_TYPE_RANDOM -> true
            BluetoothDevice.ADDRESS_TYPE_PUBLIC -> false
            else -> null
        }
    }

    /**
     * Logs a reading from a sensor of the device itself, such as a watch's heart rate, with the
     * Bluetooth sensors' readings, so a recording's FIT file is given it the same way.
     */
    fun recordOwn(kind: SensorKind, value: Int) {
        addToLog(kind, value)
    }

    private fun addToLog(kind: SensorKind, value: Int) {
        val now = SystemClock.elapsedRealtime()
        synchronized(log) {
            val list = log.getValue(kind)
            list += SensorReading(now, value)
            while (list.isNotEmpty() && now - list.first().elapsedMs > KEEP_READINGS_MS) list.removeAt(0)
        }
    }

    private fun record(kind: SensorKind, address: String, value: Int) {
        directTried -= address
        lastReadingMs[address to kind] = SystemClock.elapsedRealtime()
        addToLog(kind, value)
        _state.update { s ->
            s.copy(saved = s.saved.map { status ->
                if (status.device.address != address) status else when (kind) {
                    SensorKind.HEART_RATE -> status.copy(heartRateBpm = value)
                    SensorKind.CADENCE -> status.copy(cadenceRpm = value)
                    SensorKind.POWER -> status.copy(powerWatts = value)
                }
            })
        }
        // A value stops showing once the sensor has gone quiet
        handler.postDelayed({ clearIfStale(kind, address) }, CURRENT_FOR_MS + 100)
    }

    private fun clearIfStale(kind: SensorKind, address: String) {
        val newest = lastReadingMs[address to kind] ?: return
        if (SystemClock.elapsedRealtime() - newest < CURRENT_FOR_MS) return
        _state.update { s ->
            s.copy(saved = s.saved.map { status ->
                if (status.device.address != address) status else when (kind) {
                    SensorKind.HEART_RATE -> status.copy(heartRateBpm = null)
                    SensorKind.CADENCE -> status.copy(cadenceRpm = null)
                    SensorKind.POWER -> status.copy(powerWatts = null)
                }
            })
        }
    }

    private fun setConnected(address: String, connected: Boolean) {
        _state.update { s ->
            s.copy(saved = s.saved.map {
                if (it.device.address == address) {
                    if (connected) it.copy(connected = true)
                    else it.copy(connected = false, heartRateBpm = null, cadenceRpm = null, powerWatts = null)
                } else it
            })
        }
    }

    private fun setReconnecting(address: String, reconnecting: Boolean) {
        _state.update { s ->
            s.copy(saved = s.saved.map {
                if (it.device.address == address) it.copy(reconnecting = reconnecting) else it
            })
        }
    }

    private fun loadSaved(): List<SensorDevice> =
        prefs.getStringSet(PREF_SAVED, emptySet()).orEmpty().mapNotNull { SensorDevice.fromEntry(it) }.sortedBy { it.name }

    private fun save() {
        val entries = _state.value.saved.map { it.device.toEntry() }.toSet()
        prefs.edit { putStringSet(PREF_SAVED, entries) }
    }

    /**
     * The link to one sensor. It subscribes to each measurement the sensor offers, one at a time
     * as Android allows only one descriptor write at a time, and turns the notifications into readings.
     */
    @SuppressLint("MissingPermission")
    private inner class Link(
        private val device: SensorDevice,
        private val remote: BluetoothDevice,
        private val direct: Boolean
    ) : BluetoothGattCallback() {
        // Null when Android's side of it is not there, as while Bluetooth is off
        private val gatt: BluetoothGatt? = remote.connectGatt(
            context, !direct, this, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler
        )
        val isOpen: Boolean get() = gatt != null
        private val pendingSubscriptions = ArrayDeque<BluetoothGattCharacteristic>()
        private val cadence = CadenceCalculator()
        private var wasUp = false
        private val retryWait = Runnable {
            if (links[device.address] === this && started && isBluetoothOn()) gatt?.connect()
        }
        @Volatile private var heardFrom = false

        init {
            Log.i(TAG, "Linking to ${device.name} (${device.address})${if (direct) " directly" else ""}")
        }

        fun cancelRetry() {
            handler.removeCallbacks(retryWait)
        }

        fun close() {
            cancelRetry()
            try {
                gatt?.disconnect()
                gatt?.close()
            } catch (_: Exception) {}
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (links[device.address] !== this) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) gatt.close()
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                wasUp = true
                cancelRetry()
                Log.i(TAG, "${device.name} linked")
                stopLookingFor(device.address)
                setConnected(device.address, true)
                setReconnecting(device.address, false)
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val cameUp = wasUp
                wasUp = false
                cancelRetry()
                setConnected(device.address, false)
                setReconnecting(device.address, false)
                if (!started) {
                    Log.i(TAG, "${device.name} unlinked, status $status")
                    return
                }
                when (SensorLinkPolicy.onDisconnected(direct, cameUp, status, device.address !in directTried)) {
                    SensorLinkPolicy.Action.WAIT_AGAIN -> {
                        Log.i(TAG, "${device.name} unlinked, status $status")
                        gatt.connect()
                    }
                    SensorLinkPolicy.Action.WAIT_LATER -> {
                        Log.i(TAG, "${device.name} unlinked, status $status; trying again in ${SensorLinkPolicy.RETRY_WAIT_MS / 1000} s")
                        handler.postDelayed(retryWait, SensorLinkPolicy.RETRY_WAIT_MS)
                    }
                    SensorLinkPolicy.Action.OPEN_WAITING -> {
                        Log.i(TAG, "${device.name} unlinked, status $status")
                        links.remove(device.address)?.close()
                        open(device, remote, direct = false)
                    }
                    SensorLinkPolicy.Action.OPEN_DIRECT -> {
                        Log.i(TAG, "${device.name}: Android will not wait for this address (status $status), trying a direct link")
                        links.remove(device.address)?.close()
                        open(device, remote, direct = true)
                    }
                    SensorLinkPolicy.Action.STOP -> {
                        Log.i(TAG, "${device.name}: Android will not wait for this address (status $status), leaving it unlinked")
                        links.remove(device.address)?.close()
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (links[device.address] !== this || status != BluetoothGatt.GATT_SUCCESS) return
            pendingSubscriptions.clear()
            for ((service, measurement) in SensorProfiles.MEASUREMENTS) {
                gatt.getService(service)?.getCharacteristic(measurement)?.let { pendingSubscriptions += it }
            }
            Log.i(TAG, "${device.name}: ${pendingSubscriptions.size} measurements to subscribe to")
            subscribeNext(gatt)
        }

        // A Pixel Watch can change its services after the link is up, which leaves what was
        // subscribed to on linking out of date, so the services are looked up and subscribed to again
        override fun onServiceChanged(gatt: BluetoothGatt) {
            if (links[device.address] !== this) return
            Log.i(TAG, "${device.name}: services changed, looking again")
            gatt.discoverServices()
        }

        private fun subscribeNext(gatt: BluetoothGatt) {
            val characteristic = pendingSubscriptions.removeFirstOrNull() ?: return
            gatt.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(SensorProfiles.CLIENT_CONFIG) ?: return subscribeNext(gatt)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (links[device.address] !== this) return
            Log.i(TAG, "${device.name}: subscribed to ${descriptor.characteristic.uuid}, status $status")
            subscribeNext(gatt)
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (links[device.address] !== this) return
            handle(characteristic.uuid, value)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (links[device.address] !== this) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) handle(characteristic.uuid, characteristic.value ?: return)
        }

        private fun handle(uuid: UUID, value: ByteArray) {
            val now = SystemClock.elapsedRealtime()
            if (!heardFrom) {
                heardFrom = true
                Log.i(TAG, "${device.name}: first notification on $uuid: ${value.joinToString("") { "%02x".format(it) }}")
            }
            when (uuid) {
                SensorProfiles.HEART_RATE_MEASUREMENT ->
                    SensorProfiles.parseHeartRate(value)?.takeIf { it > 0 }?.let { record(SensorKind.HEART_RATE, device.address, it) }
                SensorProfiles.CSC_MEASUREMENT ->
                    SensorProfiles.parseCscCrank(value)?.let { crank ->
                        cadence.update(crank, now)?.let { record(SensorKind.CADENCE, device.address, it) }
                    }
                SensorProfiles.CYCLING_POWER_MEASUREMENT ->
                    SensorProfiles.parseCyclingPower(value)?.let { power ->
                        record(SensorKind.POWER, device.address, power.watts)
                        power.crank?.let { crank -> cadence.update(crank, now)?.let { record(SensorKind.CADENCE, device.address, it) } }
                    }
            }
        }
    }
}
