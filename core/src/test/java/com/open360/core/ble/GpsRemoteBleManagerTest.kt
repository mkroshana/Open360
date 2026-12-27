package com.open360.core.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

class GpsRemoteBleManagerTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            data[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }

    private class FakeBleContext : ContextWrapper(null) {
        private val prefs = HashMap<String, InMemorySharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = null
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            prefs.getOrPut(name) { InMemorySharedPreferences() }
        override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
            PackageManager.PERMISSION_GRANTED
        override fun checkSelfPermission(permission: String): Int = PackageManager.PERMISSION_GRANTED
    }

    private fun createManager(
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): Pair<GpsRemoteBleManager, CopyOnWriteArrayList<Go2BleProtocol.DecodedInnerMessage>> {
        val manager = GpsRemoteBleManager(FakeBleContext(), dispatcher)
        manager.setConnectionStatusForTesting(BleConnectionStatus.CONNECTED, isCameraAwake = true)
        val queued = CopyOnWriteArrayList<Go2BleProtocol.DecodedInnerMessage>()
        manager.onPacketQueuedForTesting = { packet ->
            val envelope = Go2BleProtocol.decodePacket(packet)
            if (envelope != null && envelope.isMessage) {
                Go2BleProtocol.decodeInnerMessage(envelope.innerData)?.let { queued.add(it) }
            }
        }
        return manager to queued
    }

    private fun bleMessagePacket(commandCode: Int, sequence: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        Go2BleProtocol.encodeMessagePacket(Go2BleProtocol.encodeInnerMessage(commandCode, sequence, payload))

    private fun encodeVarintField(field: Int, value: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeVarint(v0: Int) {
            var v = v0
            while ((v and 0x7F.inv()) != 0) {
                out.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            out.write(v and 0x7F)
        }
        writeVarint(field shl 3)
        writeVarint(value)
        return out.toByteArray()
    }

    private fun subModesPayload(photo: Int, video: Int): ByteArray =
        encodeVarintField(1, photo) + encodeVarintField(2, video)

    private fun setOptionsMessages(queued: List<Go2BleProtocol.DecodedInnerMessage>): List<Go2BleProtocol.DecodedInnerMessage> =
        queued.filter { it.commandCode == Go2BleProtocol.CMD_SET_OPTIONS }

    @Test
    fun cmdSetOptions200UpdatesSubModesAndRemembersLastSubModePerGroup() {
        val (manager, queued) = createManager()

        // Switch to FreeFrame Video (PRO) -> 0xC8 confirms and updates lastVideoSubMode = 5
        manager.setCameraMode(CameraMode.FREEFRAME_PRO)
        val freeframeReq = setOptionsMessages(queued).last()
        assertEquals(Go2BleProtocol.SubModes(100, 5), manager.effectiveSubModes())

        manager.handleIncomingNotification(bleMessagePacket(0xC8, freeframeReq.sequence))
        assertEquals(Go2BleProtocol.SubModes(100, 5), manager.state.value.details.subModes)

        // Switch to HDR Photo -> 0xC8 confirms and updates lastPhotoSubMode = 1
        manager.setCameraMode(CameraMode.HDR_PHOTO)
        val hdrReq = setOptionsMessages(queued).last()
        manager.handleIncomingNotification(bleMessagePacket(0xC8, hdrReq.sequence))
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.state.value.details.subModes)

        // Switching capture group back to Video remembers sub-mode 5 (FREEFRAME_PRO)
        manager.setCameraMode(photo = false)
        val backToVideoReq = setOptionsMessages(queued).last()
        assertTrue(Go2BleProtocol.buildSetSubModePayload(false, 5).contentEquals(backToVideoReq.payload))
        manager.handleIncomingNotification(bleMessagePacket(0xC8, backToVideoReq.sequence))
        assertEquals(Go2BleProtocol.SubModes(100, 5), manager.state.value.details.subModes)

        // Switching capture group back to Photo remembers sub-mode 1 (HDR_PHOTO)
        manager.setCameraMode(photo = true)
        val backToPhotoReq = setOptionsMessages(queued).last()
        assertTrue(Go2BleProtocol.buildSetSubModePayload(true, 1).contentEquals(backToPhotoReq.payload))
        manager.handleIncomingNotification(bleMessagePacket(0xC8, backToPhotoReq.sequence))
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.state.value.details.subModes)
    }

    @Test
    fun non200ReplyDropsPendingWithoutCorruptingSubModesOrRememberedModes() {
        val (manager, queued) = createManager()

        manager.setCameraMode(CameraMode.VIDEO)
        val initReq = setOptionsMessages(queued).last()
        manager.handleIncomingNotification(bleMessagePacket(0xC8, initReq.sequence))
        assertEquals(Go2BleProtocol.SubModes(100, 0), manager.state.value.details.subModes)

        // Request HDR Photo and simulate camera returning status 500
        manager.setCameraMode(CameraMode.HDR_PHOTO)
        val failedReq = setOptionsMessages(queued).last()
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.effectiveSubModes())

        manager.handleIncomingNotification(bleMessagePacket(500, failedReq.sequence))
        assertEquals(Go2BleProtocol.SubModes(100, 0), manager.state.value.details.subModes)
        assertEquals(Go2BleProtocol.SubModes(100, 0), manager.effectiveSubModes())

        // Subsequent late 0xC8 with the removed sequence is ignored
        manager.handleIncomingNotification(bleMessagePacket(0xC8, failedReq.sequence))
        assertEquals(Go2BleProtocol.SubModes(100, 0), manager.state.value.details.subModes)

        // lastPhotoSubMode must still be 0 (not corrupted to 1)
        manager.setCameraMode(photo = true)
        val photoGroupReq = setOptionsMessages(queued).last()
        assertTrue(Go2BleProtocol.buildSetSubModePayload(true, 0).contentEquals(photoGroupReq.payload))
    }

    @Test
    fun rapidAndOutOfOrderRepliesNeverOverwriteNewerRequestedMode() {
        val (manager, queued) = createManager()

        manager.setCameraMode(CameraMode.FREEFRAME_PRO)
        val seq1 = setOptionsMessages(queued).last().sequence

        manager.setCameraMode(CameraMode.HDR_PHOTO)
        val seq2 = setOptionsMessages(queued).last().sequence

        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.effectiveSubModes())

        // Older seq1 reply arriving while seq2 is newer does NOT overwrite effective/confirmed mode
        manager.handleIncomingNotification(bleMessagePacket(0xC8, seq1))
        assertNull(manager.state.value.details.subModes)
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.effectiveSubModes())

        // Newer seq2 reply applies HDR_PHOTO
        manager.handleIncomingNotification(bleMessagePacket(0xC8, seq2))
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.state.value.details.subModes)

        // Rapid pair where newer reply arrives first and older reply arrives second
        manager.setCameraMode(CameraMode.TIMELAPSE)
        val seq3 = setOptionsMessages(queued).last().sequence
        manager.setCameraMode(CameraMode.STARLAPSE)
        val seq4 = setOptionsMessages(queued).last().sequence

        manager.handleIncomingNotification(bleMessagePacket(0xC8, seq4))
        assertEquals(Go2BleProtocol.SubModes(7, 100), manager.state.value.details.subModes)
        assertEquals(Go2BleProtocol.SubModes(7, 100), manager.effectiveSubModes())

        manager.handleIncomingNotification(bleMessagePacket(0xC8, seq3))
        assertEquals(Go2BleProtocol.SubModes(7, 100), manager.state.value.details.subModes)
        assertEquals(Go2BleProtocol.SubModes(7, 100), manager.effectiveSubModes())
    }

    @Test
    fun seq1SuccessThenSeq2ErrorPromotesSeq1ConfirmedMode() {
        val (manager, queued) = createManager()

        manager.setCameraMode(CameraMode.FREEFRAME_PRO)
        val seq1 = setOptionsMessages(queued).last().sequence
        manager.setCameraMode(CameraMode.HDR_PHOTO)
        val seq2 = setOptionsMessages(queued).last().sequence

        // Earlier write succeeds while newer write is still in-flight, then newer write fails with 500
        manager.handleIncomingNotification(bleMessagePacket(0xC8, seq1))
        assertNull(manager.state.value.details.subModes)
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.effectiveSubModes())

        manager.handleIncomingNotification(bleMessagePacket(500, seq2))
        assertEquals(Go2BleProtocol.SubModes(100, 5), manager.state.value.details.subModes)
        assertEquals(Go2BleProtocol.SubModes(100, 5), manager.effectiveSubModes())
    }

    @Test
    fun seq2ErrorThenSeq1SuccessAppliesSeq1Mode() {
        val (manager, queued) = createManager()

        manager.setCameraMode(CameraMode.FREEFRAME_PRO)
        val seq1 = setOptionsMessages(queued).last().sequence
        manager.setCameraMode(CameraMode.HDR_PHOTO)
        val seq2 = setOptionsMessages(queued).last().sequence

        // Newer write fails first, then older write succeeds
        manager.handleIncomingNotification(bleMessagePacket(500, seq2))
        assertEquals(Go2BleProtocol.SubModes(100, 5), manager.effectiveSubModes())

        manager.handleIncomingNotification(bleMessagePacket(0xC8, seq1))
        assertEquals(Go2BleProtocol.SubModes(100, 5), manager.state.value.details.subModes)
        assertEquals(Go2BleProtocol.SubModes(100, 5), manager.effectiveSubModes())
    }

    @Test
    fun earlierTcpNotificationWhileNewerWriteInFlightPreservesNewerPendingAndAppliesOnConfirm() {
        val (manager, queued) = createManager()

        manager.setCameraMode(CameraMode.FREEFRAME_PRO)
        manager.setCameraMode(CameraMode.HDR_PHOTO)
        val seq2 = setOptionsMessages(queued).last().sequence

        // TCP 0x2053 arrives for seq1 (FREEFRAME_PRO) while seq2 (HDR_PHOTO) is still pending
        manager.updateSubModesFromExternalTransport(Go2BleProtocol.SubModes(100, 5))
        assertNull(manager.state.value.details.subModes)
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.effectiveSubModes())

        // Once seq2 confirms 0xC8, details.subModes becomes HDR_PHOTO
        manager.handleIncomingNotification(bleMessagePacket(0xC8, seq2))
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.state.value.details.subModes)
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.effectiveSubModes())
    }

    @Test
    fun externalTransportUpdatesAreIgnoredAfterDisconnect() {
        val (manager, _) = createManager()
        manager.disconnect()

        manager.updateSubModesFromExternalTransport(Go2BleProtocol.SubModes(1, 100))
        manager.updateCaptureSecondsLeftFromExternalTransport(1105)

        assertNull(manager.state.value.details.subModes)
        assertNull(manager.state.value.details.captureSecondsLeft)
    }

    @Test
    fun sequenceWrapClearsStaleUnansweredPendingWrite() {
        val (manager, queued) = createManager()

        manager.setCameraMode(CameraMode.FREEFRAME_PRO)
        val initialSeq = setOptionsMessages(queued).last().sequence

        // Wrap sequence numbers through another 254 operations so initialSeq is recycled
        repeat(254) {
            manager.takePhoto()
        }

        // Receiving 0xC8 on the recycled sequence must NOT confirm the stale FREEFRAME_PRO write
        manager.handleIncomingNotification(bleMessagePacket(0xC8, initialSeq))
        assertNull(manager.state.value.details.subModes)
    }

    @Test
    fun externalTransportUpdatesAreAuthoritativeAndInvalidateOlderPendingWrites() {
        val (manager, queued) = createManager()

        manager.setCameraMode(CameraMode.FREEFRAME_PRO)
        val pendingSeq = setOptionsMessages(queued).last().sequence

        // External TCP 0x2053 arrives with HDR Photo -> supersedes in-flight BLE write
        manager.updateSubModesFromExternalTransport(Go2BleProtocol.SubModes(1, 100))
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.state.value.details.subModes)
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.effectiveSubModes())

        // Late 0xC8 from the earlier pending write must NOT overwrite HDR Photo
        manager.handleIncomingNotification(bleMessagePacket(0xC8, pendingSeq))
        assertEquals(Go2BleProtocol.SubModes(1, 100), manager.state.value.details.subModes)

        // External TCP 0x2021 updates captureSecondsLeft (and rejects negative values)
        manager.updateCaptureSecondsLeftFromExternalTransport(1105)
        assertEquals(1105, manager.state.value.details.captureSecondsLeft)
        manager.updateCaptureSecondsLeftFromExternalTransport(-1)
        assertEquals(1105, manager.state.value.details.captureSecondsLeft)

        // BLE 0x2053 notification also updates subModes and remembered sub-modes
        manager.handleIncomingNotification(
            bleMessagePacket(Go2BleProtocol.NOTIF_SUB_MODE_CHANGE, 99, subModesPayload(photo = 100, video = 4))
        )
        assertEquals(Go2BleProtocol.SubModes(100, 4), manager.state.value.details.subModes)

        manager.setCameraMode(photo = true)
        val rememberedPhotoReq = setOptionsMessages(queued).last()
        assertTrue(Go2BleProtocol.buildSetSubModePayload(true, 1).contentEquals(rememberedPhotoReq.payload))
    }

    @Test
    fun forgetPendingRepliesClearsPendingSubModeWrites() {
        val (manager, queued) = createManager()

        manager.setCameraMode(CameraMode.INTERVAL_PHOTO)
        val req = setOptionsMessages(queued).last()
        assertNotNull(manager.effectiveSubModes())

        manager.forgetPendingReplies()
        assertNull(manager.effectiveSubModes())

        // Reply arriving after link reset/forget must be ignored
        manager.handleIncomingNotification(bleMessagePacket(0xC8, req.sequence))
        assertNull(manager.state.value.details.subModes)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun requestIsCompletedByTheReplyWithItsSequenceNumber() = runTest {
        val (manager, queued) = createManager()

        val first = async { manager.request(Go2BleProtocol.CMD_GET_OPTIONS, byteArrayOf(0x0a, 0x01, 0x4c), 3_000L) }
        val second = async { manager.request(10, byteArrayOf(0x0a, 0x01, 0x21, 0x10, 0x07), 3_000L) }
        runCurrent()
        val firstSent = queued.first { it.commandCode == Go2BleProtocol.CMD_GET_OPTIONS }
        val secondSent = queued.first { it.commandCode == 10 }
        assertTrue(firstSent.sequence != secondSent.sequence)
        assertArrayEquals(byteArrayOf(0x0a, 0x01, 0x21, 0x10, 0x07), secondSent.payload)

        // Answered in the other order: each reply goes to the request with its number
        val secondBody = byteArrayOf(0x08, 0x21)
        val firstBody = byteArrayOf(0x08, 0x4c, 0x12, 0x03, 0xe0.toByte(), 0x04, 0x02)
        manager.handleIncomingNotification(bleMessagePacket(0xC8, secondSent.sequence, secondBody))
        manager.handleIncomingNotification(bleMessagePacket(0xC8, firstSent.sequence, firstBody))

        val secondReply = second.await()!!
        val firstReply = first.await()!!
        assertEquals(200, secondReply.status)
        assertArrayEquals(secondBody, secondReply.body)
        assertTrue(firstReply.isOk)
        assertArrayEquals(firstBody, firstReply.body)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun requestIsGivenAnErrorStatusWithItsBody() = runTest {
        val (manager, queued) = createManager()

        val pending = async { manager.request(16, byteArrayOf(0x0a, 0x00), 3_000L) }
        runCurrent()
        val sent = queued.last()
        val body = "msg execute err.".toByteArray()
        manager.handleIncomingNotification(bleMessagePacket(500, sent.sequence, body))

        val reply = pending.await()!!
        assertEquals(500, reply.status)
        assertFalse(reply.isOk)
        assertArrayEquals(body, reply.body)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun requestWithNoReplyTimesOutWithNull() = runTest {
        val (manager, queued) = createManager()

        val pending = async { manager.request(Go2BleProtocol.CMD_GET_OPTIONS, byteArrayOf(0x0a, 0x01, 0x4c), 3_000L) }
        runCurrent()
        val sent = queued.last()
        advanceTimeBy(3_001L)
        assertNull(pending.await())

        // A late reply finds nobody waiting and is ignored
        manager.handleIncomingNotification(bleMessagePacket(0xC8, sent.sequence, byteArrayOf(0x08, 0x4c)))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun forgetPendingRepliesReleasesAWaitingRequest() = runTest {
        val (manager, _) = createManager()

        val pending = async { manager.request(Go2BleProtocol.CMD_GET_OPTIONS, byteArrayOf(0x0a, 0x01, 0x4c), 60_000L) }
        runCurrent()
        manager.forgetPendingReplies()
        runCurrent()
        assertTrue(pending.isCompleted)
        assertNull(pending.await())
    }

    @Test
    fun requestIsNullAtOnceWhenTheCameraIsOff() = runTest {
        val (manager, queued) = createManager()
        manager.setConnectionStatusForTesting(BleConnectionStatus.CONNECTED, isCameraAwake = false)

        assertNull(manager.request(Go2BleProtocol.CMD_GET_OPTIONS, byteArrayOf(0x0a, 0x01, 0x4c), 3_000L))
        assertTrue(queued.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sequenceNumbersSkipOneARequestIsWaitingOn() = runTest {
        val (manager, queued) = createManager()

        val pending = async { manager.request(Go2BleProtocol.CMD_GET_OPTIONS, byteArrayOf(0x0a, 0x01, 0x4c), 600_000L) }
        runCurrent()
        val waitingSeq = queued.last().sequence

        // Through more than a full wrap of the count, nothing else gets the waiting number
        repeat(300) { manager.takePhoto() }
        val others = queued.filter { it.commandCode != Go2BleProtocol.CMD_GET_OPTIONS }
        assertTrue(others.size >= 254)
        assertTrue(others.none { it.sequence == waitingSeq })

        manager.handleIncomingNotification(bleMessagePacket(0xC8, waitingSeq, byteArrayOf(0x08, 0x4c)))
        assertEquals(200, pending.await()!!.status)
    }

    private val videoStarting = bleMessagePacket(
        Go2BleProtocol.NOTIF_PERIODIC_STATUS,
        1,
        encodeVarintField(1, Go2BleProtocol.CAPTURE_STEP_VIDEO_STARTING) + encodeVarintField(4, FREEFRAME_CAPTURE_STATE)
    )

    /**
     * The camera is heard from again and answers the status request that follows: its capture
     * state and how long it has been recording. The clock stands still in these tests, so a
     * recording's start is worked back from 0.
     */
    private fun answersAgain(
        manager: GpsRemoteBleManager,
        queued: MutableList<Go2BleProtocol.DecodedInnerMessage>,
        captureState: Int,
        recordedSeconds: Int
    ) {
        queued.clear()
        manager.handleIncomingNotification(bleMessagePacket(Go2BleProtocol.NOTIF_CAM_WIFI_START, 2))
        answerCaptureStatusRequest(manager, queued, captureState, recordedSeconds)
    }

    /** The camera answers the one status request that is [queued]. */
    private fun answerCaptureStatusRequest(
        manager: GpsRemoteBleManager,
        queued: List<Go2BleProtocol.DecodedInnerMessage>,
        captureState: Int,
        recordedSeconds: Int
    ) {
        val asked = queued.single { it.commandCode == Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS }
        val status = encodeVarintField(1, captureState) + encodeVarintField(2, recordedSeconds)
        manager.handleIncomingNotification(
            bleMessagePacket(0xC8, asked.sequence, byteArrayOf(0x0a, status.size.toByte()) + status)
        )
    }

    @Test
    fun aCameraMarkedAsOffJustBeforeItsLinkEndsIsReconnectedTo() {
        val (manager, _) = createManager()
        manager.handleIncomingNotification(videoStarting)

        // The order seen on a GO 3S on 2026-12-11: silent for 7 s, and the link ended 0.04 s later
        manager.onCameraSilent()
        assertFalse(manager.state.value.isCameraAwake)
        assertTrue(manager.shouldReconnect())
    }

    private fun addGpsRecords(manager: GpsRemoteBleManager, count: Int) = repeat(count) {
        manager.addGpsFix(1_760_000_000_000L + it * 100L, 6.9, 79.9, 10.0, 90.0, 5.0)
    }

    /** Asserts how many GPS records are waiting. The writer, with no link to write on, puts back what it takes. */
    private fun assertWaiting(expected: Int, manager: GpsRemoteBleManager) {
        val giveUpAt = System.nanoTime() + 2_000_000_000L
        var waiting = manager.gpsBacklog()
        while (waiting != expected && System.nanoTime() < giveUpAt) {
            Thread.sleep(5)
            waiting = manager.gpsBacklog()
        }
        assertEquals(expected, waiting)
    }

    private fun captureStatus(captureState: Int) =
        bleMessagePacket(Go2BleProtocol.NOTIF_CURRENT_CAPTURE_STATUS, 3, encodeVarintField(1, captureState))

    @Test
    fun aRecordingLostWithTheCameraGoesOnFromWhereItsGpsWas() {
        val (manager, queued) = createManager()
        manager.handleIncomingNotification(videoStarting)
        assertEquals(0L, manager.state.value.gpsStreamStartAtMs)
        addGpsRecords(manager, 3)

        manager.onCameraSilent()
        assertNull(manager.state.value.gpsStreamStartAtMs)
        assertEquals(0L, manager.state.value.heldStreamStartAtMs)
        assertFalse(manager.state.value.isRecording)
        // One that was being made as the camera went silent is kept with the others
        addGpsRecords(manager, 1)
        assertWaiting(4, manager)

        // Worked back from the 2 s it reports, the recording started 3.5 s ago: the same one
        answersAgain(manager, queued, FREEFRAME_CAPTURE_STATE, recordedSeconds = 2)
        val found = manager.state.value
        assertEquals(0L, found.gpsStreamStartAtMs)
        assertNull(found.heldStreamStartAtMs)
        assertTrue(found.isRecording)
        assertEquals(2, found.joinedRecordingSeconds)
        assertWaiting(4, manager)
        manager.disconnect()
    }

    @Test
    fun aRecordingIsTheSameWhenItBeganBeforeTheCameraWasLastHeard() {
        fun same(foundStart: Long, streamStart: Long, lastHeard: Long) =
            GpsRemoteBleManager.isSameRecording(foundStart, streamStart, lastHeard)

        // Streamed from 10 s, heard until 100 s
        assertTrue(same(11_600L, streamStart = 10_000L, lastHeard = 100_000L))
        // A long recording is saved as more than one file, and the count may start again with each
        assertTrue(same(60_000L, streamStart = 10_000L, lastHeard = 100_000L))
        // Begun while the camera was out of hearing: another one
        assertFalse(same(104_500L, streamStart = 10_000L, lastHeard = 100_000L))
        // Lost as it was being started, before the camera had said anything
        assertTrue(same(102_300L, streamStart = 100_000L, lastHeard = 98_000L))
    }

    @Test
    fun aLostRecordingFoundEndedIsForgotten() {
        val (manager, queued) = createManager()
        manager.handleIncomingNotification(videoStarting)
        addGpsRecords(manager, 3)
        manager.onCameraSilent()

        answersAgain(manager, queued, captureState = 0, recordedSeconds = 0)
        assertNull(manager.state.value.gpsStreamStartAtMs)
        assertNull(manager.state.value.heldStreamStartAtMs)
        assertFalse(manager.state.value.isRecording)
        assertWaiting(0, manager)
        manager.disconnect()
    }

    @Test
    fun aRecordingFoundRunningWithNoneLostIsJoinedFromItsStart() {
        val (manager, queued) = createManager()
        manager.onCameraSilent()

        answersAgain(manager, queued, FREEFRAME_CAPTURE_STATE, recordedSeconds = 60)
        assertEquals(-61_500L, manager.state.value.gpsStreamStartAtMs)
        manager.disconnect()
    }

    @Test
    fun aLostRecordingIsKeptWhenASilentLinkIsLetGoButNotWhenARunningOneIs() {
        val (manager, _) = createManager()
        manager.handleIncomingNotification(videoStarting)
        addGpsRecords(manager, 3)
        manager.onCameraSilent()
        manager.disconnect()
        assertEquals(0L, manager.state.value.heldStreamStartAtMs)
        assertWaiting(3, manager)

        // Disconnected by hand during a recording: nothing is kept of it
        val (other, _) = createManager()
        other.handleIncomingNotification(videoStarting)
        addGpsRecords(other, 3)
        other.disconnect()
        assertNull(other.state.value.gpsStreamStartAtMs)
        assertNull(other.state.value.heldStreamStartAtMs)
        assertWaiting(0, other)
    }

    @Test
    fun aCameraGoingSilentTwiceKeepsTheRecordingItWasRunning() {
        val (manager, _) = createManager()
        manager.handleIncomingNotification(videoStarting)
        manager.onCameraSilent()
        manager.onCameraSilent()
        assertEquals(0L, manager.state.value.heldStreamStartAtMs)
    }

    @Test
    fun aStopTheCameraConfirmsEndsTheRecordingsGps() {
        val (manager, _) = createManager()
        manager.handleIncomingNotification(videoStarting)
        addGpsRecords(manager, 3)

        manager.stopRecording()
        assertNull(manager.state.value.gpsStreamStartAtMs)
        assertEquals(0L, manager.state.value.heldStreamStartAtMs)
        // Its report of the recording can still arrive, and does not start the GPS again
        manager.handleIncomingNotification(captureStatus(FREEFRAME_CAPTURE_STATE))
        assertNull(manager.state.value.gpsStreamStartAtMs)
        assertWaiting(3, manager)

        manager.handleIncomingNotification(captureStatus(0))
        assertNull(manager.state.value.gpsStreamStartAtMs)
        assertNull(manager.state.value.heldStreamStartAtMs)
        assertWaiting(0, manager)
        manager.disconnect()
    }

    @Test
    fun aRecordingStillRunningAfterAStopThatDidNotGetThroughKeepsItsGps() {
        val (manager, queued) = createManager()
        manager.handleIncomingNotification(videoStarting)
        addGpsRecords(manager, 3)
        manager.stopRecording()
        manager.onCameraSilent()

        answersAgain(manager, queued, FREEFRAME_CAPTURE_STATE, recordedSeconds = 2)
        assertEquals(0L, manager.state.value.gpsStreamStartAtMs)
        assertTrue(manager.state.value.isRecording)
        assertWaiting(3, manager)
        manager.disconnect()
    }

    @Test
    fun aRecordingTheCameraRefusesToStopKeepsItsGps() {
        val (manager, queued) = createManager()
        manager.handleIncomingNotification(videoStarting)
        addGpsRecords(manager, 3)
        manager.stopRecording()
        val stop = queued.single { it.commandCode == Go2BleProtocol.CMD_STOP_CAPTURE }

        queued.clear()
        manager.handleIncomingNotification(bleMessagePacket(500, stop.sequence))
        answerCaptureStatusRequest(manager, queued, FREEFRAME_CAPTURE_STATE, recordedSeconds = 2)
        assertEquals(0L, manager.state.value.gpsStreamStartAtMs)
        assertTrue(manager.state.value.isRecording)
        assertWaiting(3, manager)
        manager.disconnect()
    }

    // The phone's Bluetooth going off, with which Android does not tell the app that its link ends

    /** A manager whose link is up and whose waits run on the test's own time. */
    private fun TestScope.linkedManager(): GpsRemoteBleManager {
        val (manager, _) = createManager(StandardTestDispatcher(testScheduler))
        fun <T> stub(type: Class<T>): T = type.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        field("activeGatt").set(manager, stub(BluetoothGatt::class.java))
        field("linkedDevice").set(manager, stub(BluetoothDevice::class.java))
        return manager
    }

    private fun field(name: String) =
        GpsRemoteBleManager::class.java.getDeclaredField(name).apply { isAccessible = true }

    /** Whether a link has been opened since, which is what gives the camera its name. */
    private fun isOpenedAgain(manager: GpsRemoteBleManager) = manager.state.value.deviceName != null

    @Test
    fun bluetoothGoingOffEndsTheLinkAndKeepsTheRecordingsGps() = runTest {
        val manager = linkedManager()
        manager.handleIncomingNotification(videoStarting)
        manager.onBluetoothOff()

        val waiting = manager.state.value
        assertEquals(BleConnectionStatus.DISCONNECTED, waiting.connectionStatus)
        assertTrue(waiting.isWaitingForBluetooth)
        assertTrue(waiting.isReconnecting)
        assertFalse(waiting.isCameraAwake)
        assertFalse(waiting.isRecording)
        assertEquals(0L, waiting.heldStreamStartAtMs)
        manager.close()
    }

    @Test
    fun theLinkIsOpenedAgainOnceBluetoothIsBack() = runTest {
        val manager = linkedManager()
        manager.handleIncomingNotification(videoStarting)
        manager.onBluetoothOff()
        advanceTimeBy(3_000L)
        assertTrue(manager.state.value.isWaitingForBluetooth)

        manager.onBluetoothOn()
        runCurrent()
        val looking = manager.state.value
        assertEquals(BleConnectionStatus.CONNECTING, looking.connectionStatus)
        assertTrue(looking.isReconnecting)
        assertFalse(looking.isWaitingForBluetooth)
        assertFalse(isOpenedAgain(manager))

        advanceTimeBy(1_001L)
        assertTrue(isOpenedAgain(manager))
        assertEquals(0L, manager.state.value.heldStreamStartAtMs)
        manager.close()
    }

    @Test
    fun aLinkCountsAsLostOnceBluetoothHasBeenOffForTenSeconds() = runTest {
        val manager = linkedManager()
        manager.onBluetoothOff()
        advanceTimeBy(10_000L)
        assertTrue(manager.state.value.isReconnecting)
        advanceTimeBy(1L)
        assertFalse(manager.state.value.isReconnecting)
        // It is still opened again when Bluetooth comes back later
        assertTrue(manager.state.value.isWaitingForBluetooth)
        manager.onBluetoothOn()
        advanceTimeBy(1_001L)
        assertTrue(isOpenedAgain(manager))
        manager.close()
    }

    @Test
    fun bluetoothIsWaitedForAMinuteAndWithARecordingTenMinutes() = runTest {
        for ((recording, limitMs) in listOf(false to 60_000L, true to 600_000L)) {
            val manager = linkedManager()
            if (recording) manager.handleIncomingNotification(videoStarting)
            manager.onBluetoothOff()
            advanceTimeBy(limitMs)
            assertTrue(manager.state.value.isWaitingForBluetooth)
            advanceTimeBy(1L)
            assertFalse(manager.state.value.isWaitingForBluetooth)
            assertNotNull(manager.state.value.lastError)

            // From then on it is linked again only from the app
            manager.onBluetoothOn()
            advanceTimeBy(60_000L)
            assertEquals(BleConnectionStatus.DISCONNECTED, manager.state.value.connectionStatus)
            assertNull(manager.state.value.lastError)
            manager.close()
        }
    }

    @Test
    fun aLinkTheUserEndedIsNotOpenedAgainWithBluetooth() = runTest {
        // Before Bluetooth went off, while it was off, and as the camera was about to be looked for
        val endings = listOf<(GpsRemoteBleManager) -> Unit>(
            { it.disconnect(); it.onBluetoothOff(); it.onBluetoothOn() },
            { it.onBluetoothOff(); advanceTimeBy(3_000L); it.disconnect(); it.onBluetoothOn() },
            { it.onBluetoothOff(); it.onBluetoothOn(); advanceTimeBy(500L); it.disconnect() }
        )
        for (end in endings) {
            val manager = linkedManager()
            end(manager)
            advanceTimeBy(60_000L)
            val state = manager.state.value
            assertEquals(BleConnectionStatus.DISCONNECTED, state.connectionStatus)
            assertFalse(state.isWaitingForBluetooth)
            assertFalse(state.isReconnecting)
            assertFalse(isOpenedAgain(manager))
            manager.close()
        }
    }

    @Test
    fun bluetoothGoingOffAgainIsWaitedForAgain() = runTest {
        val manager = linkedManager()
        manager.onBluetoothOff()
        manager.onBluetoothOn()
        // About to look for the camera
        advanceTimeBy(500L)
        assertEquals(BleConnectionStatus.CONNECTING, manager.state.value.connectionStatus)
        manager.onBluetoothOff()
        advanceTimeBy(5_000L)
        assertTrue(manager.state.value.isWaitingForBluetooth)
        assertFalse(isOpenedAgain(manager))

        manager.onBluetoothOn()
        advanceTimeBy(1_001L)
        assertTrue(isOpenedAgain(manager))
        manager.close()
    }

    @Test
    fun aSearchForTheCameraEndsWithBluetoothAndSaysWhy() = runTest {
        val (manager, _) = createManager(StandardTestDispatcher(testScheduler))
        manager.setConnectionStatusForTesting(BleConnectionStatus.SCANNING, isCameraAwake = false)
        manager.onBluetoothOff()
        assertEquals(BleConnectionStatus.DISCONNECTED, manager.state.value.connectionStatus)
        assertFalse(manager.state.value.isWaitingForBluetooth)
        assertNotNull(manager.state.value.lastError)

        manager.onBluetoothOn()
        assertNull(manager.state.value.lastError)
        manager.close()
    }

    // Links that end while they are being set up

    /** What Android tells the app about the link that is up. */
    private fun tell(manager: GpsRemoteBleManager, what: BluetoothGattCallback.(BluetoothGatt) -> Unit) =
        (field("gattCallback").get(manager) as BluetoothGattCallback).what(field("activeGatt").get(manager) as BluetoothGatt)

    /** A link that ends before the camera has answered is tried again from now on, or no longer. */
    private fun setTimeToTry(manager: GpsRemoteBleManager, left: Boolean) =
        // The clock stands at 0 in these tests
        (field("reconnectPolicy").get(manager) as ReconnectPolicy).keepTryingUntil(if (left) 1L else 0L)

    private fun turnAway(manager: GpsRemoteBleManager) =
        tell(manager) { onConnectionStateChange(it, 147, BluetoothProfile.STATE_DISCONNECTED) }

    /** As Wake Up leaves it while its link is being opened. */
    private fun beginWakeUp(manager: GpsRemoteBleManager) {
        field("wakeOnNextConnect").setBoolean(manager, true)
        @Suppress("UNCHECKED_CAST")
        (field("_state").get(manager) as MutableStateFlow<BleCameraState>).update { it.copy(isWaking = true) }
    }

    private fun isWakeUpLeft(manager: GpsRemoteBleManager) =
        field("wakeOnNextConnect").getBoolean(manager) || manager.state.value.isWaking

    @Test
    fun aLinkTheCameraTurnsAwayIsOpenedAgainWhileThereIsTime() = runTest {
        val manager = linkedManager()
        setTimeToTry(manager, left = true)
        turnAway(manager)
        val trying = manager.state.value
        assertEquals(BleConnectionStatus.CONNECTING, trying.connectionStatus)
        assertTrue(trying.isReconnecting)
        assertFalse(isOpenedAgain(manager))
        advanceTimeBy(1_001L)
        assertTrue(isOpenedAgain(manager))
        manager.close()
    }

    @Test
    fun aLinkTheCameraTurnsAwayIsGivenUpOnceItsTimeIsOver() = runTest {
        val manager = linkedManager()
        setTimeToTry(manager, left = false)
        turnAway(manager)
        advanceTimeBy(60_000L)
        assertEquals(BleConnectionStatus.DISCONNECTED, manager.state.value.connectionStatus)
        assertFalse(manager.state.value.isReconnecting)
        assertFalse(isOpenedAgain(manager))
        manager.close()
    }

    @Test
    fun aLinkToBeTriedAgainIsNotOnceTheUserHasStoppedIt() = runTest {
        val manager = linkedManager()
        setTimeToTry(manager, left = true)
        turnAway(manager)
        advanceTimeBy(500L)
        manager.disconnect()
        advanceTimeBy(60_000L)
        assertEquals(BleConnectionStatus.DISCONNECTED, manager.state.value.connectionStatus)
        assertFalse(isOpenedAgain(manager))
        manager.close()
    }

    @Test
    fun aLinkThatEndsWhileItsServicesAreReadCountsAsOneThatDropped() = runTest {
        val manager = linkedManager()
        manager.handleIncomingNotification(videoStarting)
        // It ends with Bluetooth, which the app has yet to hear, so it is one to open again
        @Suppress("UNCHECKED_CAST")
        (field("bluetoothOn").get(manager) as MutableStateFlow<Boolean>).value = false
        tell(manager) { onServicesDiscovered(it, 129) }

        val waiting = manager.state.value
        assertTrue(waiting.isReconnecting)
        assertTrue(waiting.isWaitingForBluetooth)
        assertEquals(0L, waiting.heldStreamStartAtMs)
        assertNull(waiting.lastError)
        manager.close()
    }

    @Test
    fun aLinkWhoseServicesCannotBeReadSaysWhyWhenItIsNotOpenedAgain() = runTest {
        val manager = linkedManager()
        setTimeToTry(manager, left = false)
        tell(manager) { onServicesDiscovered(it, 129) }
        val ended = manager.state.value
        assertEquals(BleConnectionStatus.DISCONNECTED, ended.connectionStatus)
        assertFalse(ended.isReconnecting)
        assertEquals("Could not finish connecting to the camera (error 129)", ended.lastError)
        manager.close()
    }

    @Test
    fun aWakeUpGoesOnWithTheLinkOpenedAgainForIt() = runTest {
        val manager = linkedManager()
        setTimeToTry(manager, left = true)
        beginWakeUp(manager)
        turnAway(manager)
        advanceTimeBy(1_001L)
        assertTrue(isOpenedAgain(manager))
        assertTrue(field("wakeOnNextConnect").getBoolean(manager))
        assertTrue(manager.state.value.isWaking)
        manager.close()
    }

    @Test
    fun aWakeUpEndsWithItsLink() = runTest {
        // Given up, with Bluetooth going off, also between two tries, and stopped between them
        val endings = listOf<(GpsRemoteBleManager) -> Unit>(
            { setTimeToTry(it, left = false); turnAway(it) },
            { it.onBluetoothOff() },
            { turnAway(it); it.onBluetoothOff() },
            { turnAway(it); it.disconnect() }
        )
        for (end in endings) {
            val manager = linkedManager()
            setTimeToTry(manager, left = true)
            beginWakeUp(manager)
            end(manager)
            // Left over, it would switch the camera on over the next link
            assertFalse(isWakeUpLeft(manager))
            manager.close()
        }
    }

    @Test
    fun aWakeUpIsOverOnceTheCameraHasAnswered() = runTest {
        // It is on, and its link drops a moment later: the link opened again is only to link
        val manager = linkedManager()
        setTimeToTry(manager, left = true)
        beginWakeUp(manager)
        manager.handleIncomingNotification(videoStarting)
        turnAway(manager)
        assertTrue(manager.state.value.isReconnecting)
        assertFalse(isWakeUpLeft(manager))
        manager.close()
    }

    @Test
    fun aWakeUpEndingWithItsLinkLeavesOneBegunSinceShowing() = runTest {
        val manager = linkedManager()
        manager.setConnectionStatusForTesting(BleConnectionStatus.CONNECTED, isCameraAwake = false)
        field("writeCharacteristic").set(manager, BluetoothGattCharacteristic(GpsRemoteBleManager.WRITE_BE81, 0, 0))
        GpsRemoteBleManager::class.java.getDeclaredMethod("wakeCamera").apply { isAccessible = true }.invoke(manager)
        runCurrent()
        tell(manager) { onConnectionStateChange(it, 147, BluetoothProfile.STATE_DISCONNECTED) }

        // Wake Up is tapped again before the first one has finished ending
        @Suppress("UNCHECKED_CAST")
        (field("_state").get(manager) as MutableStateFlow<BleCameraState>).update { it.copy(isWaking = true) }
        runCurrent()
        assertTrue(manager.state.value.isWaking)
        manager.close()
    }

    @Test
    fun aWakeUpThatIsOverAtOnceNoLongerShows() {
        // The camera is on already, and the wake-up has ended before the call that starts it returns
        val (manager, _) = createManager(Dispatchers.Unconfined)
        field("writeCharacteristic").set(manager, BluetoothGattCharacteristic(GpsRemoteBleManager.WRITE_BE81, 0, 0))
        @Suppress("UNCHECKED_CAST")
        (field("_state").get(manager) as MutableStateFlow<BleCameraState>).update { it.copy(isWaking = true) }
        GpsRemoteBleManager::class.java.getDeclaredMethod("wakeCamera").apply { isAccessible = true }.invoke(manager)
        assertFalse(manager.state.value.isWaking)
        manager.close()
    }

    @Test
    fun bluetoothGoingOffAsADroppedLinkIsToBeOpenedAgainIsWaitedFor() = runTest {
        // Dealt with just before the link is opened again, or on the way to it
        @Suppress("UNCHECKED_CAST")
        val goingOff = listOf<(GpsRemoteBleManager) -> Unit>(
            { it.onBluetoothOff() },
            { (field("bluetoothOn").get(it) as MutableStateFlow<Boolean>).value = false }
        )
        for (goesOff in goingOff) {
            val manager = linkedManager()
            goesOff(manager)
            // What is left to be done for the dropped link, on the thread that was told of its end
            GpsRemoteBleManager::class.java.getDeclaredMethod("reconnect", BluetoothDevice::class.java)
                .apply { isAccessible = true }.invoke(manager, field("linkedDevice").get(manager))
            advanceTimeBy(5_000L)
            assertTrue(manager.state.value.isWaitingForBluetooth)
            assertFalse(isOpenedAgain(manager))

            manager.onBluetoothOn()
            advanceTimeBy(1_001L)
            assertTrue(isOpenedAgain(manager))
            assertFalse(manager.state.value.isWaitingForBluetooth)
            manager.close()
        }
    }

    @Test
    fun commandChannelLimitIsOneNotificationLessTheHeaders() {
        val (manager, _) = createManager()
        // Before the MTU is raised from 23 nothing fits
        assertEquals(0, manager.commandChannel.maxReplyBodyBytes)
    }

    private companion object {
        // CameraCaptureState of a FreeFrame Video (PRO) recording
        const val FREEFRAME_CAPTURE_STATE = 17
    }
}
