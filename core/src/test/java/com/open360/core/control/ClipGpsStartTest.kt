package com.open360.core.control

import com.open360.core.ble.Go2BleProtocol
import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ClipGpsStartTest {

    private val baseMs = 1_765_360_753_000L // 2025-12-10
    private val proPath = "/DCIM/Camera01/PRO_VID_20251210_100000_00_248.mp4"
    private val vidPath = "/DCIM/Camera01/VID_20251210_100000_00_074.mp4"

    private class Sent(val command: Int, val payload: ByteArray)

    private class FakeChannel(
        override val maxReplyBodyBytes: Int? = null,
        val answer: suspend (Sent) -> CameraReply?
    ) : CameraCommandChannel {
        val sent = ArrayList<Sent>()

        override suspend fun request(commandCode: Int, payload: ByteArray, timeoutMs: Long): CameraReply? {
            val req = Sent(commandCode, payload)
            sent.add(req)
            return answer(req)
        }
    }

    private fun metadata(
        firstGpsMs: Long? = baseMs + 172_000L,
        lengthSec: Int? = 172,
        includeGroup: Boolean = true,
        groupIndex: Int? = 0,
        cameraType: String? = ClipGpsStart.CAMERA_TYPE_GO_3S,
        hasPosition: Boolean = true
    ): ByteArray {
        val w = ProtoWriter()
            .string(1, "SERIAL")
        if (cameraType != null) w.string(2, cameraType)
        w.varint(9, 645_922_816L)
        if (lengthSec != null) w.varint(10, lengthSec.toLong())
        if (hasPosition) w.bytes(11, ByteArray(24))
        w.message(19) { varint(1, 4000); varint(2, 3000) }
            .varint(20, 30)
            .string(22, "flat")
        if (includeGroup) {
            w.message(26) {
                varint(1, 1)
                if (groupIndex != null) varint(2, groupIndex.toLong())
                string(3, "GROUP_001")
            }
        }
        if (firstGpsMs != null) w.varint(36, firstGpsMs)
        w.varint(47, 15)
            .message(78) { varint(1, 30000); varint(2, 1001) }
        return w.toByteArray()
    }

    private fun gpsRecords(vararg timesMs: Long, hasFix: Boolean = true): ByteArray {
        val out = ByteArray(timesMs.size * Go2BleProtocol.GPS_RECORD_SIZE)
        timesMs.forEachIndexed { i, t ->
            val rec = Go2BleProtocol.buildGpsRecord(
                timestampMs = t,
                latitude = 6.9,
                longitude = 79.9,
                speedMps = 10.0,
                bearingDegrees = 90.0,
                altitudeMeters = 20.0,
                hasFix = hasFix
            )
            System.arraycopy(rec, 0, out, i * Go2BleProtocol.GPS_RECORD_SIZE, rec.size)
        }
        return out
    }

    private fun gpsSpan(firstMs: Long, count: Int, stepMs: Long = 100L): ByteArray {
        val times = LongArray(count) { i -> firstMs + i * stepMs }
        return gpsRecords(*times)
    }

    private fun idleCaptureReply(): CameraReply =
        CameraReply(200, ProtoWriter().message(1) { varint(1, 0); varint(2, 0) }.toByteArray())

    private fun recordingCaptureReply(state: Int = 17): CameraReply =
        CameraReply(200, ProtoWriter().message(1) { varint(1, state.toLong()); varint(2, 12) }.toByteArray())

    @Test
    fun candidatePathsAndOffsets() {
        assertEquals(900L, ClipGpsStart.firstFrameOffsetMs("/DCIM/Camera01/PRO_VID_20251210_100000_00_248.mp4"))
        assertEquals(2000L, ClipGpsStart.firstFrameOffsetMs("/DCIM/Camera01/VID_20251210_100000_00_074.mp4"))
        assertEquals(900L, ClipGpsStart.firstFrameOffsetMs("pro_vid_test.MP4"))
        assertEquals(null, ClipGpsStart.firstFrameOffsetMs("/DCIM/Camera01/PRO_LRV_20251210_100000_01_248.lrv"))
        assertEquals(null, ClipGpsStart.firstFrameOffsetMs("/DCIM/Camera01/LRV_20251210_100000_01_074.lrv"))
        assertEquals(null, ClipGpsStart.firstFrameOffsetMs("/DCIM/Camera01/IMG_20251210_100000_00_001.jpg"))
        assertEquals(null, ClipGpsStart.firstFrameOffsetMs("/DCIM/Camera01/VID_20251210_100000_00_074.insv"))
        assertEquals(null, ClipGpsStart.firstFrameOffsetMs("/DCIM/Camera01/PRO_LRV_20251210_100000_01_248.mp4"))
    }

    @Test
    fun wrongProVidAndVidClipsAreFixedWithOnlyField36BytesChanged() {
        val lastMs = baseMs + 171_900L
        val wrongStart = lastMs + 100L
        val original = metadata(firstGpsMs = wrongStart, lengthSec = 172)
        val gps = gpsSpan(baseMs, 1720)

        val proFix = (ClipGpsStart.judge(proPath, original, gps) as ClipGpsStart.Decision.Fix).fix
        assertEquals(wrongStart, proFix.oldStartMs)
        assertEquals(baseMs + 900L, proFix.newStartMs)
        assertEquals(baseMs, proFix.firstGpsMs)
        assertEquals(lastMs, proFix.lastGpsMs)
        assertEquals(original.size, proFix.metadata.size)

        val parsedBefore = ProtoReader.parse(original)!!
        val field36Before = ProtoReader.first(parsedBefore, 36)!!
        val parsedAfter = ProtoReader.parse(proFix.metadata)!!
        assertEquals(baseMs + 900L, ProtoReader.first(parsedAfter, 36)!!.numeric)
        // Every byte outside field 36's value range is identical
        for (i in original.indices) {
            if (i !in field36Before.valueStart until field36Before.valueEnd) {
                assertEquals("byte $i must not change", original[i], proFix.metadata[i])
            }
        }
        assertFalse(original.contentEquals(proFix.metadata))

        // VID_ gets +2000 ms
        val vidFix = (ClipGpsStart.judge(vidPath, original, gps) as ClipGpsStart.Decision.Fix).fix
        assertEquals(baseMs + 2000L, vidFix.newStartMs)
        assertEquals(original.size, vidFix.metadata.size)
        assertEquals(baseMs + 2000L, ProtoReader.first(ProtoReader.parse(vidFix.metadata)!!, 36)!!.numeric)
    }

    @Test
    fun voidGpsRecordsCountToo() {
        val lastMs = baseMs + 20_000L
        val meta = metadata(firstGpsMs = lastMs + 100L, lengthSec = 20)
        val gps = gpsRecords(baseMs, lastMs, hasFix = false)
        val fix = (ClipGpsStart.judge(proPath, meta, gps) as ClipGpsStart.Decision.Fix).fix
        assertEquals(baseMs + 900L, fix.newStartMs)
    }

    @Test
    fun storedStartLimitsOnBothSides() {
        val lastMs = baseMs + 172_000L
        val gps = gpsRecords(baseMs, lastMs)
        // Good clips near the first record
        assertEquals(ClipGpsStart.Decision.Fine, ClipGpsStart.judge(proPath, metadata(baseMs, 172), gps))
        assertEquals(ClipGpsStart.Decision.Fine, ClipGpsStart.judge(proPath, metadata(baseMs + 3_300L, 172), gps))
        // Just below lower limit (last - 1001 ms) -> Fine
        assertEquals(ClipGpsStart.Decision.Fine, ClipGpsStart.judge(proPath, metadata(lastMs - 1_001L, 172), gps))
        // Exactly at lower limit (last - 1000 ms) -> Fix
        assertTrue(ClipGpsStart.judge(proPath, metadata(lastMs - 1_000L, 172), gps) is ClipGpsStart.Decision.Fix)
        // Exactly at upper limit (last + 60,000 ms) -> Fix
        assertTrue(ClipGpsStart.judge(proPath, metadata(lastMs + 60_000L, 172), gps) is ClipGpsStart.Decision.Fix)
        // Just above upper limit (last + 60,001 ms) -> Fine
        assertEquals(ClipGpsStart.Decision.Fine, ClipGpsStart.judge(proPath, metadata(lastMs + 60_001L, 172), gps))
    }

    @Test
    fun spanLimitsOnBothSides() {
        // 10 s exact -> Fix; 9.999 s -> NotApplicable
        val meta10 = metadata(firstGpsMs = baseMs + 10_000L, lengthSec = 10)
        assertTrue(ClipGpsStart.judge(proPath, meta10, gpsRecords(baseMs, baseMs + 10_000L)) is ClipGpsStart.Decision.Fix)
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(baseMs + 9_999L, 10), gpsRecords(baseMs, baseMs + 9_999L))
        )
        // Negative span (last < first) -> NotApplicable
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(baseMs, 60), gpsRecords(baseMs + 20_000L, baseMs))
        )
        // Upper span: length + 60 s exact -> Fix; length + 60.001 s -> NotApplicable
        val lenSec = 30
        val maxSpan = lenSec * 1000L + 60_000L
        assertTrue(
            ClipGpsStart.judge(
                proPath,
                metadata(baseMs + maxSpan, lenSec),
                gpsRecords(baseMs, baseMs + maxSpan)
            ) is ClipGpsStart.Decision.Fix
        )
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(
                proPath,
                metadata(baseMs + maxSpan + 1L, lenSec),
                gpsRecords(baseMs, baseMs + maxSpan + 1L)
            )
        )
    }

    @Test
    fun timeYearLimitsOnBothSides() {
        val min = ClipGpsStart.MIN_TIME_MS
        val max = ClipGpsStart.MAX_TIME_MS
        assertTrue(
            ClipGpsStart.judge(proPath, metadata(min + 20_000L, 20), gpsRecords(min, min + 20_000L))
                is ClipGpsStart.Decision.Fix
        )
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(min + 20_000L, 20), gpsRecords(min - 1L, min + 20_000L))
        )
        assertTrue(
            ClipGpsStart.judge(proPath, metadata(max, 20), gpsRecords(max - 20_000L, max))
                is ClipGpsStart.Decision.Fix
        )
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(max + 1L, 20), gpsRecords(max - 20_000L, max + 1L))
        )
    }

    @Test
    fun malformedMetadataAndGpsAreLeftAlone() {
        val lastMs = baseMs + 20_000L
        val goodGps = gpsRecords(baseMs, lastMs)
        val goodMeta = metadata(lastMs + 100L, 20)

        // Cut short metadata
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, goodMeta.copyOf(goodMeta.size - 3), goodGps)
        )
        // Missing field 36, or field 36 == 0
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(firstGpsMs = null, lengthSec = 20), goodGps)
        )
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(firstGpsMs = 0L, lengthSec = 20), goodGps)
        )
        // Field 36 twice
        val dupField36 = ProtoWriter()
            .string(2, ClipGpsStart.CAMERA_TYPE_GO_3S)
            .varint(10, 20)
            .message(26) { varint(2, 0) }
            .varint(36, lastMs + 100L)
            .varint(36, lastMs + 100L)
            .toByteArray()
        assertEquals(ClipGpsStart.Decision.NotApplicable, ClipGpsStart.judge(proPath, dupField36, goodGps))

        // Camera type (field 2): another name, no name, name twice, non-LEN wire type
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(lastMs + 100L, 20, cameraType = "Insta360 X4"), goodGps)
        )
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(lastMs + 100L, 20, cameraType = null), goodGps)
        )
        val dupCamera = ProtoWriter()
            .string(2, ClipGpsStart.CAMERA_TYPE_GO_3S)
            .string(2, ClipGpsStart.CAMERA_TYPE_GO_3S)
            .varint(10, 20)
            .message(26) { varint(2, 0) }
            .varint(36, lastMs + 100L)
            .toByteArray()
        assertEquals(ClipGpsStart.Decision.NotApplicable, ClipGpsStart.judge(proPath, dupCamera, goodGps))
        val nonLenCamera = ProtoWriter()
            .varint(2, 1)
            .varint(10, 20)
            .message(26) { varint(2, 0) }
            .varint(36, lastMs + 100L)
            .toByteArray()
        assertEquals(ClipGpsStart.Decision.NotApplicable, ClipGpsStart.judge(proPath, nonLenCamera, goodGps))

        // Missing file_group_info
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(lastMs + 100L, 20, includeGroup = false), goodGps)
        )
        // Omitted index in file_group_info defaults to 0 (proto3) -> Fix
        assertTrue(
            ClipGpsStart.judge(proPath, metadata(lastMs + 100L, 20, includeGroup = true, groupIndex = null), goodGps)
                is ClipGpsStart.Decision.Fix
        )
        // Later split parts (index 2, 4) -> NotApplicable
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(lastMs + 100L, 20, groupIndex = 2), goodGps)
        )
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(lastMs + 100L, 20, groupIndex = 4), goodGps)
        )
        // Missing or zero clip length (field 10)
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(lastMs + 100L, lengthSec = null), goodGps)
        )
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, metadata(lastMs + 100L, lengthSec = 0), goodGps)
        )

        // GPS body: 1 record, not a multiple of 53, invalid millis (>= 1000)
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, goodMeta, gpsRecords(baseMs))
        )
        assertEquals(
            ClipGpsStart.Decision.NotApplicable,
            ClipGpsStart.judge(proPath, goodMeta, goodGps + byteArrayOf(0))
        )
        val badMillis = goodGps.copyOf()
        badMillis[8] = 0xE8.toByte() // 1000 ms (0x03E8 LE)
        badMillis[9] = 0x03.toByte()
        assertEquals(ClipGpsStart.Decision.NotApplicable, ClipGpsStart.judge(proPath, goodMeta, badMillis))

        // Non-canonical 7-byte varint for field 36 (trailing 0x00 byte): length would change -> do not write
        val sixBytes = ProtoWriter.encodeVarint(lastMs + 100L)
        val sevenBytes = sixBytes.copyOf(7).also {
            it[5] = (it[5].toInt() or 0x80).toByte()
            it[6] = 0x00
        }
        val nonCanonical = ProtoWriter()
            .string(2, ClipGpsStart.CAMERA_TYPE_GO_3S)
            .varint(10, 20)
            .message(26) { varint(2, 0) }
            .toByteArray() + byteArrayOf(0xA0.toByte(), 0x02.toByte()) + sevenBytes
        assertEquals(ClipGpsStart.Decision.NotApplicable, ClipGpsStart.judge(proPath, nonCanonical, goodGps))
    }

    @Test
    fun setFileExtraRequestEncodesPathTypeAndData() {
        val payload = CameraFileCodec.setFileExtraRequest("/a.mp4", CameraFileCodec.EXTRA_METADATA, byteArrayOf(1, 2, 3))
        val fields = ProtoReader.parse(payload)!!
        assertEquals("/a.mp4", ProtoReader.first(fields, 1)!!.bytes.toString(Charsets.UTF_8))
        assertEquals(1L, ProtoReader.first(fields, 2)!!.numeric)
        assertArrayEquals(byteArrayOf(1, 2, 3), ProtoReader.first(fields, 3)!!.bytes)
    }

    @Test
    fun commandOrderForCorrectionAndReadBack() = runTest {
        val lastMs = baseMs + 171_900L
        var storedMeta = metadata(lastMs + 100L, 172)
        val gps = gpsSpan(baseMs, 1720)

        val channel = FakeChannel { req ->
            when (req.command) {
                CameraFileCodec.CMD_GET_FILE_EXTRA -> {
                    val type = ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric.toInt()
                    CameraReply(200, if (type == CameraFileCodec.EXTRA_METADATA) storedMeta else gps)
                }
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> idleCaptureReply()
                CameraFileCodec.CMD_SET_FILE_EXTRA -> {
                    storedMeta = ProtoReader.first(ProtoReader.parse(req.payload)!!, 3)!!.bytes
                    CameraReply(200, ByteArray(0))
                }
                else -> error("unexpected command ${req.command}")
            }
        }

        val result = CameraFileClient(channel).correctGpsStart(proPath)
        assertEquals(
            GpsStartCheckResult.Corrected(lastMs + 100L, baseMs + 900L, baseMs, lastMs),
            result
        )
        assertTrue(result.markChecked)
        assertEquals(
            listOf(
                CameraFileCodec.CMD_GET_FILE_EXTRA to 1,
                CameraFileCodec.CMD_GET_FILE_EXTRA to 7,
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS to 0,
                CameraFileCodec.CMD_SET_FILE_EXTRA to 1,
                CameraFileCodec.CMD_GET_FILE_EXTRA to 1
            ),
            channel.sent.map { req ->
                val type = if (req.payload.isEmpty()) 0
                else ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)?.numeric?.toInt() ?: 0
                req.command to type
            }
        )
    }

    @Test
    fun bluetoothLinkIsNotUsedAndNotMarkedChecked() = runTest {
        val channel = FakeChannel(maxReplyBodyBytes = 221) { error("must not send over Bluetooth") }
        val result = CameraFileClient(channel).correctGpsStart(proPath)
        assertEquals(GpsStartCheckResult.NoAnswer, result)
        assertFalse(result.markChecked)
        assertTrue(channel.sent.isEmpty())
    }

    @Test
    fun recordingCameraBlocksWrite() = runTest {
        val lastMs = baseMs + 20_000L
        val meta = metadata(lastMs + 100L, 20)
        val gps = gpsRecords(baseMs, lastMs)
        val channel = FakeChannel { req ->
            when (req.command) {
                CameraFileCodec.CMD_GET_FILE_EXTRA -> {
                    val type = ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric.toInt()
                    CameraReply(200, if (type == 1) meta else gps)
                }
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> recordingCaptureReply(17)
                else -> error("must not write while capturing")
            }
        }
        val result = CameraFileClient(channel).correctGpsStart(proPath)
        assertEquals(GpsStartCheckResult.CameraBusy, result)
        assertFalse(result.markChecked)
        assertEquals(
            listOf(CameraFileCodec.CMD_GET_FILE_EXTRA, CameraFileCodec.CMD_GET_FILE_EXTRA, Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS),
            channel.sent.map { it.command }
        )
    }

    @Test
    fun noAnswerOnSetStillReadsBackAndCountsWhenItMatches() = runTest {
        val lastMs = baseMs + 20_000L
        var storedMeta = metadata(lastMs + 100L, 20)
        val gps = gpsRecords(baseMs, lastMs)
        val channel = FakeChannel { req ->
            when (req.command) {
                CameraFileCodec.CMD_GET_FILE_EXTRA -> {
                    val type = ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric.toInt()
                    CameraReply(200, if (type == 1) storedMeta else gps)
                }
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> idleCaptureReply()
                CameraFileCodec.CMD_SET_FILE_EXTRA -> {
                    // Camera took the write, reply was lost
                    storedMeta = ProtoReader.first(ProtoReader.parse(req.payload)!!, 3)!!.bytes
                    null
                }
                else -> error("unexpected")
            }
        }
        val result = CameraFileClient(channel).correctGpsStart(proPath)
        assertTrue(result is GpsStartCheckResult.Corrected)
        assertTrue(result.markChecked)
        assertEquals(5, channel.sent.size)
    }

    @Test
    fun aWriteRefusedNotTakenOrNotReadBackIsNotMarkedChecked() = runTest {
        val lastMs = baseMs + 20_000L
        val meta = metadata(lastMs + 100L, 20)
        val gps = gpsRecords(baseMs, lastMs)

        // Refused set (500)
        val refused = CameraFileClient(FakeChannel { req ->
            when (req.command) {
                CameraFileCodec.CMD_GET_FILE_EXTRA -> CameraReply(200, if (ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric == 1L) meta else gps)
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> idleCaptureReply()
                CameraFileCodec.CMD_SET_FILE_EXTRA -> CameraReply(500, ByteArray(0))
                else -> error("unexpected")
            }
        }).correctGpsStart(proPath)
        assertEquals(GpsStartCheckResult.Refused(500), refused)
        assertFalse(refused.markChecked)

        // Answered 200, but the clip still holds the old metadata
        val notTaken = CameraFileClient(FakeChannel { req ->
            when (req.command) {
                CameraFileCodec.CMD_GET_FILE_EXTRA -> CameraReply(200, if (ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric == 1L) meta else gps)
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> idleCaptureReply()
                CameraFileCodec.CMD_SET_FILE_EXTRA -> CameraReply(200, ByteArray(0))
                else -> error("unexpected")
            }
        }).correctGpsStart(proPath)
        assertEquals(GpsStartCheckResult.NotTaken, notTaken)
        assertFalse(notTaken.markChecked)

        // Link lost between set and read-back
        var setSent = false
        val lost = CameraFileClient(FakeChannel { req ->
            when (req.command) {
                CameraFileCodec.CMD_GET_FILE_EXTRA -> {
                    if (setSent) null
                    else CameraReply(200, if (ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric == 1L) meta else gps)
                }
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> idleCaptureReply()
                CameraFileCodec.CMD_SET_FILE_EXTRA -> {
                    setSent = true
                    CameraReply(200, ByteArray(0))
                }
                else -> error("unexpected")
            }
        }).correctGpsStart(proPath)
        assertEquals(GpsStartCheckResult.WriteUnconfirmed, lost)
        assertFalse(lost.markChecked)

        // Not answered in time, and still the old metadata: the camera may be at it yet
        val unanswered = CameraFileClient(FakeChannel { req ->
            when (req.command) {
                CameraFileCodec.CMD_GET_FILE_EXTRA -> CameraReply(200, if (ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric == 1L) meta else gps)
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> idleCaptureReply()
                CameraFileCodec.CMD_SET_FILE_EXTRA -> null
                else -> error("unexpected")
            }
        }).correctGpsStart(proPath)
        assertEquals(GpsStartCheckResult.WriteUnconfirmed, unanswered)
    }

    @Test
    fun aLinkThatEndsAfterTheWriteLeavesItUnconfirmed() = runTest {
        val lastMs = baseMs + 20_000L
        val meta = metadata(lastMs + 100L, 20)
        val gps = gpsRecords(baseMs, lastMs)
        var setSent = false
        val result = CameraFileClient(FakeChannel { req ->
            when (req.command) {
                CameraFileCodec.CMD_GET_FILE_EXTRA -> {
                    if (setSent) throw IOException("Broken pipe")
                    CameraReply(200, if (ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric == 1L) meta else gps)
                }
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> idleCaptureReply()
                CameraFileCodec.CMD_SET_FILE_EXTRA -> {
                    setSent = true
                    CameraReply(200, ByteArray(0))
                }
                else -> error("unexpected")
            }
        }).correctGpsStart(proPath)
        assertEquals(GpsStartCheckResult.WriteUnconfirmed, result)
    }

    @Test
    fun metadataStoredAsNeitherTheOldNorTheNewIsPutBack() = runTest {
        val lastMs = baseMs + 20_000L
        val original = metadata(lastMs + 100L, 20)
        val gps = gpsRecords(baseMs, lastMs)

        // [store] is what the camera keeps of each write in turn, and [setStatus] what it answers to the
        // first. The link ends as the write [linkEndsAtWrite] goes out
        suspend fun run(
            setStatus: Int,
            linkEndsAtWrite: Int = 0,
            store: (Int, ByteArray) -> ByteArray
        ): Triple<GpsStartCheckResult, ByteArray, List<ByteArray>> {
            var held = original
            val written = ArrayList<ByteArray>()
            val result = CameraFileClient(FakeChannel { req ->
                if (req.command == CameraFileCodec.CMD_SET_FILE_EXTRA) {
                    written += ProtoReader.first(ProtoReader.parse(req.payload)!!, 3)!!.bytes
                }
                if (linkEndsAtWrite in 1..written.size) throw IOException("Broken pipe")
                when (req.command) {
                    CameraFileCodec.CMD_GET_FILE_EXTRA ->
                        CameraReply(200, if (ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric == 1L) held else gps)
                    Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> idleCaptureReply()
                    CameraFileCodec.CMD_SET_FILE_EXTRA -> {
                        held = store(written.size, written.last())
                        CameraReply(if (written.size == 1) setStatus else 200, ByteArray(0))
                    }
                    else -> error("unexpected")
                }
            }).correctGpsStart(proPath)
            return Triple(result, held, written)
        }

        for (status in listOf(200, 500)) {
            val (result, held, written) = run(status) { n, sent -> if (n == 1) sent.copyOf(sent.size / 2) else sent }
            assertEquals(GpsStartCheckResult.PutBack(restored = true), result)
            assertTrue("the clip is left alone from then on", result.markChecked)
            assertArrayEquals(original, held)
            assertEquals("written once, and put back once", 2, written.size)
            assertArrayEquals(original, written[1])
        }

        val (result, _, written) = run(200) { _, sent -> sent.copyOf(sent.size / 2) }
        assertEquals(GpsStartCheckResult.PutBack(restored = false), result)
        assertEquals("not tried over and over", 2, written.size)

        val (linkEnded) = run(200, linkEndsAtWrite = 2) { _, sent -> sent.copyOf(sent.size / 2) }
        assertEquals("the old one could not be written back", GpsStartCheckResult.PutBack(restored = false), linkEnded)
    }

    @Test
    fun noGpsIsMarkedCheckedWhileStillBeingWrittenIsNot() = runTest {
        val lastMs = baseMs + 20_000L
        val meta = metadata(lastMs + 100L, 20)

        // Metadata 500 -> clip still being written -> NOT marked checked
        val writing = CameraFileClient(FakeChannel { CameraReply(500, ByteArray(0)) }).correctGpsStart(proPath)
        assertEquals(GpsStartCheckResult.StillBeingWritten, writing)
        assertFalse(writing.markChecked)

        // Metadata 200, GPS 500 -> clip has no GPS -> marked checked
        val noGps = CameraFileClient(FakeChannel { req ->
            val type = ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric.toInt()
            if (type == 1) CameraReply(200, meta) else CameraReply(500, ByteArray(0))
        }).correctGpsStart(proPath)
        assertEquals(GpsStartCheckResult.NoGps, noGps)
        assertTrue(noGps.markChecked)
    }

    @Test
    fun clipWithoutPositionIsNotAskedForItsGps() = runTest {
        val channel = FakeChannel { req ->
            val type = ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric.toInt()
            if (type == CameraFileCodec.EXTRA_METADATA) CameraReply(200, metadata(hasPosition = false)) else null
        }

        val result = CameraFileClient(channel).correctGpsStart(proPath)

        assertEquals(GpsStartCheckResult.NoGps, result)
        assertTrue(result.markChecked)
        assertEquals("only the metadata is asked for", 1, channel.sent.size)
    }

    @Test
    fun cancellationDuringWriteDoesNotSeparateWriteFromReadBack() = runTest {
        val lastMs = baseMs + 20_000L
        var storedMeta = metadata(lastMs + 100L, 20)
        val gps = gpsRecords(baseMs, lastMs)
        val setStarted = CompletableDeferred<Unit>()
        val allowSetReply = CompletableDeferred<Unit>()
        var readBackCompleted = false
        var finalResult: GpsStartCheckResult? = null

        val channel = FakeChannel { req ->
            when (req.command) {
                CameraFileCodec.CMD_GET_FILE_EXTRA -> {
                    val type = ProtoReader.first(ProtoReader.parse(req.payload)!!, 2)!!.numeric.toInt()
                    if (type == 1 && setStarted.isCompleted) readBackCompleted = true
                    CameraReply(200, if (type == 1) storedMeta else gps)
                }
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> idleCaptureReply()
                CameraFileCodec.CMD_SET_FILE_EXTRA -> {
                    storedMeta = ProtoReader.first(ProtoReader.parse(req.payload)!!, 3)!!.bytes
                    setStarted.complete(Unit)
                    allowSetReply.await()
                    CameraReply(200, ByteArray(0))
                }
                else -> error("unexpected")
            }
        }

        val job = launch {
            finalResult = CameraFileClient(channel).correctGpsStart(proPath)
        }
        setStarted.await()
        job.cancel()
        allowSetReply.complete(Unit)
        job.join()

        assertTrue("read-back must still run after write", readBackCompleted)
        assertTrue(finalResult is GpsStartCheckResult.Corrected)
    }
}
