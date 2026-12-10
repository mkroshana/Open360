package com.open360.core.control

import com.open360.core.ble.Go2BleProtocol
import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraFilesTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private class Sent(val command: Int, val payload: ByteArray)

    /** Answers each request with [answer], recording what was sent. */
    private class FakeChannel(
        override val maxReplyBodyBytes: Int? = null,
        val answer: (Sent) -> CameraReply?
    ) : CameraCommandChannel {
        val sent = ArrayList<Sent>()

        override suspend fun request(commandCode: Int, payload: ByteArray, timeoutMs: Long): CameraReply? {
            val request = Sent(commandCode, payload)
            sent.add(request)
            return answer(request)
        }
    }

    private fun listReply(paths: List<String>, total: Int = paths.size): CameraReply {
        val writer = ProtoWriter()
        for (path in paths) writer.string(1, path)
        return CameraReply(200, writer.varint(2, total.toLong()).toByteArray())
    }

    private fun deletedPaths(request: Sent): List<String> =
        ProtoReader.parse(request.payload)!!.map { it.bytes.toString(Charsets.UTF_8) }

    // A FreeFrame clip's metadata as a GO 3S fills it in: 4000x3000 at 30000/1001, 589 s, flat, MegaView
    private fun videoMetadata(): ByteArray = ProtoWriter()
        .string(1, "SERIAL").string(2, "Insta360 GO 3S")
        .varint(9, 6459228160L).varint(10, 589)
        .message(19) { varint(1, 4000); varint(2, 3000) }
        .varint(20, 30).string(22, "flat").varint(47, 15).varint(63, 0)
        .message(78) { varint(1, 30000); varint(2, 1001) }
        .toByteArray()

    // A photo's: no length, no frame rate, saved with a DNG
    private fun photoMetadata(): ByteArray = ProtoWriter()
        .varint(9, 2097152)
        .message(19) { varint(1, 4000); varint(2, 3000) }
        .string(22, "standard").varint(47, 3).varint(63, 3)
        .toByteArray()

    @Test
    fun theRequestsAreTheBytesThePublishedDefinitionsGive() {
        assertArrayEquals(
            hex("0a062f612e6a70671001"),
            CameraFileCodec.fileExtraRequest("/a.jpg", CameraFileCodec.EXTRA_METADATA)
        )
        assertArrayEquals(
            hex("0a062f612e6a70670a062f622e6a7067"),
            CameraFileCodec.deleteFilesRequest(listOf("/a.jpg", "/b.jpg"))
        )
    }

    @Test
    fun aDeleteReplyNamesTheFilesNotDeleted() {
        assertEquals(emptyList<String>(), CameraFileCodec.parseDeleteFilesReply(ByteArray(0)))
        assertEquals(listOf("/a.jpg"), CameraFileCodec.parseDeleteFilesReply(hex("0a062f612e6a7067")))
        assertNull(CameraFileCodec.parseDeleteFilesReply(hex("0a09")))
    }

    @Test
    fun aVideosDetailsAreRead() {
        val details = CameraFileCodec.parseFileDetails(videoMetadata())!!
        assertEquals(4000, details.width)
        assertEquals(3000, details.height)
        assertEquals(29.97, details.frameRate!!, 0.001)
        assertEquals(589, details.lengthSeconds)
        assertEquals(15, details.fieldOfView)
        assertEquals("flat", details.colourProfile)
        assertEquals(0, details.rawCaptureType)
    }

    @Test
    fun aPhotoHasNoFrameRateOrLength() {
        val details = CameraFileCodec.parseFileDetails(photoMetadata())!!
        assertNull(details.frameRate)
        assertNull(details.lengthSeconds)
        assertEquals(3, details.rawCaptureType)
    }

    @Test
    fun theWholeFrameRateIsUsedWhenTheExactOneIsMissing() {
        val metadata = ProtoWriter().message(19) { varint(1, 1920); varint(2, 1080) }.varint(20, 200).toByteArray()
        assertEquals(200.0, CameraFileCodec.parseFileDetails(metadata)!!.frameRate!!, 0.0)
    }

    @Test
    fun metadataThatIsCutShortOrHasNoSizeGivesNothing() {
        val whole = videoMetadata()
        assertNull(CameraFileCodec.parseFileDetails(whole.copyOf(whole.size - 3)))
        assertNull(CameraFileCodec.parseFileDetails(ProtoWriter().varint(10, 5).toByteArray()))
        assertNull(CameraFileCodec.parseFileDetails(ProtoWriter().message(19) { varint(1, 0); varint(2, 0) }.toByteArray()))
        assertNull(CameraFileCodec.parseFileDetails(ByteArray(0)))
    }

    @Test
    fun theListIsReadPageByPage() = runTest {
        val all = (1..620).map { "/DCIM/Camera01/IMG_$it.jpg" }
        val channel = FakeChannel { request ->
            assertEquals(Go2BleProtocol.CMD_GET_FILE_LIST, request.command)
            val fields = ProtoReader.parse(request.payload)!!
            val start = ProtoReader.first(fields, 2)!!.numeric.toInt()
            val limit = ProtoReader.first(fields, 3)!!.numeric.toInt()
            listReply(all.drop(start).take(limit), all.size)
        }
        assertEquals(all, CameraFileClient(channel).list())
        assertEquals(2, channel.sent.size)
    }

    @Test
    fun aListTheCameraRefusesOrDoesNotAnswerIsNotRead() = runTest {
        assertNull(CameraFileClient(FakeChannel { CameraReply(500, ByteArray(0)) }).list())
        assertNull(CameraFileClient(FakeChannel { null }).list())
    }

    @Test
    fun detailsAreAskedForByPathAndRead() = runTest {
        val channel = FakeChannel { CameraReply(200, videoMetadata()) }
        val details = CameraFileClient(channel).details("/a.jpg")
        assertEquals(589, details?.lengthSeconds)
        assertEquals(CameraFileCodec.CMD_GET_FILE_EXTRA, channel.sent.single().command)
        assertArrayEquals(hex("0a062f612e6a70671001"), channel.sent.single().payload)
    }

    @Test
    fun detailsAreNotAskedForOverBluetooth() = runTest {
        val channel = FakeChannel(maxReplyBodyBytes = 221) { CameraReply(200, videoMetadata()) }
        assertNull(CameraFileClient(channel).details("/a.jpg"))
        assertTrue(channel.sent.isEmpty())
    }

    @Test
    fun detailsTheCameraDoesNotGiveAreNull() = runTest {
        assertNull(CameraFileClient(FakeChannel { CameraReply(500, ByteArray(0)) }).details("/a.jpg"))
        assertNull(CameraFileClient(FakeChannel { null }).details("/a.jpg"))
    }

    @Test
    fun aDeleteIsCheckedAgainstTheListReadAfterwards() = runTest {
        // The camera answers 200 and keeps b, as a GO 3S did with a broken clip's index files
        val onCamera = mutableListOf("/a.mp4", "/a.lrv", "/b.IDX", "/c.jpg")
        val channel = FakeChannel { request ->
            when (request.command) {
                CameraFileCodec.CMD_DELETE_FILES -> {
                    onCamera.removeAll(deletedPaths(request).filter { it != "/b.IDX" })
                    CameraReply(200, ByteArray(0))
                }
                else -> listReply(onCamera)
            }
        }
        val result = CameraFileClient(channel).delete(listOf("/a.mp4", "/a.lrv", "/b.IDX", "/a.mp4"))
        assertEquals(CameraDeleteResult.Checked(listOf("/a.mp4", "/a.lrv"), listOf("/b.IDX")), result)
        assertEquals(listOf("/c.jpg", "/b.IDX").sorted(), onCamera.sorted())
        // Each path is sent once
        assertEquals(listOf("/a.mp4", "/a.lrv", "/b.IDX"), deletedPaths(channel.sent.first()))
    }

    @Test
    fun manyFilesAreDeletedAFewAtATime() = runTest {
        val paths = (1..45).map { "/IMG_$it.jpg" }
        val asked = ArrayList<List<String>>()
        val channel = FakeChannel { request ->
            if (request.command == CameraFileCodec.CMD_DELETE_FILES) {
                asked += deletedPaths(request)
                CameraReply(200, ByteArray(0))
            } else {
                listReply(emptyList())
            }
        }
        assertEquals(CameraDeleteResult.Checked(paths, emptyList()), CameraFileClient(channel).delete(paths))
        assertEquals(listOf(20, 20, 5), asked.map { it.size })
        assertEquals(paths, asked.flatten())
    }

    @Test
    fun aDeleteTheCameraDoesNotTakeSaysSo() = runTest {
        assertEquals(
            CameraDeleteResult.Refused(500),
            CameraFileClient(FakeChannel { CameraReply(500, ByteArray(0)) }).delete(listOf("/a.jpg"))
        )
        assertEquals(CameraDeleteResult.NoAnswer, CameraFileClient(FakeChannel { null }).delete(listOf("/a.jpg")))
    }

    @Test
    fun aDeleteWhoseListCannotBeReadIsUnconfirmed() = runTest {
        val channel = FakeChannel { request ->
            if (request.command == CameraFileCodec.CMD_DELETE_FILES) CameraReply(200, ByteArray(0)) else null
        }
        assertEquals(CameraDeleteResult.Unconfirmed, CameraFileClient(channel).delete(listOf("/a.jpg")))
    }

    @Test
    fun deletingNothingSendsNothing() = runTest {
        val channel = FakeChannel { null }
        assertEquals(CameraDeleteResult.Checked(emptyList(), emptyList()), CameraFileClient(channel).delete(emptyList()))
        assertTrue(channel.sent.isEmpty())
    }

    @Test
    fun aVideosLines() {
        val lines = CameraFileDetailLines.lines(CameraFileCodec.parseFileDetails(videoMetadata()), "6.03 GB", isVideo = true)
        assertEquals(
            listOf(
                "Size" to "6.03 GB", "Resolution" to "4000 x 3000", "Frame Rate" to "29.97 fps",
                "Length" to "9:49", "Field of View" to "MegaView", "Filter" to "Flat"
            ),
            lines.map { it.label to it.value }
        )
    }

    @Test
    fun aPhotosLines() {
        val lines = CameraFileDetailLines.lines(CameraFileCodec.parseFileDetails(photoMetadata()), null, isVideo = false)
        assertEquals(
            listOf(
                "Resolution" to "4000 x 3000", "Format" to "JPG + DNG",
                "Field of View" to "UltraWide", "Filter" to "Standard"
            ),
            lines.map { it.label to it.value }
        )
    }

    @Test
    fun withNoDetailsOnlyTheSizeIsShown() {
        assertEquals(listOf("Size" to "2.2 MB"), CameraFileDetailLines.lines(null, "2.2 MB", false).map { it.label to it.value })
        assertTrue(CameraFileDetailLines.lines(null, null, true).isEmpty())
    }

    @Test
    fun ratesAndLengthsAreWorded() {
        assertEquals("200 fps", CameraFileDetailLines.frameRate(200.0))
        assertEquals("29.97 fps", CameraFileDetailLines.frameRate(30000.0 / 1001))
        assertEquals("0:08", CameraFileDetailLines.length(8))
        assertEquals("30:00", CameraFileDetailLines.length(1800))
        assertEquals("1:02:09", CameraFileDetailLines.length(3729))
    }

    @Test
    fun anUnknownFieldOfViewHasNoLineAndAnUnknownFilterKeepsItsName() {
        val metadata = ProtoWriter().message(19) { varint(1, 1920); varint(2, 1080) }
            .string(22, "Glow_9").varint(47, 9).toByteArray()
        val lines = CameraFileDetailLines.lines(CameraFileCodec.parseFileDetails(metadata), null, isVideo = true)
        assertEquals(listOf("Resolution" to "1920 x 1080", "Filter" to "Glow_9"), lines.map { it.label to it.value })
    }
}
