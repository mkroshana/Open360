package com.open360.core.control

import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CameraSettingsClientTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private class Sent(val command: Int, val payload: ByteArray)

    /** Records each request and answers it with the next reply given, or with [answer] when set. */
    private class FakeChannel(override val maxReplyBodyBytes: Int? = null) : CameraCommandChannel {
        val sent = ArrayList<Sent>()
        val replies = ArrayDeque<CameraReply?>()
        var answer: (suspend (Sent) -> CameraReply?)? = null

        override suspend fun request(commandCode: Int, payload: ByteArray, timeoutMs: Long): CameraReply? {
            val request = Sent(commandCode, payload)
            sent.add(request)
            answer?.let { return it(request) }
            return replies.removeFirstOrNull()
        }
    }

    private fun ok(body: String) = CameraReply(200, hex(body))

    private val flicker = CameraOptions.FLICKER

    // GET_OPTIONS replies for flicker, as the camera writes them
    private fun flickerReply(value: Int) = CameraReply(
        200,
        ProtoWriter().varint(1, 76).message(2) { varint(76, value.toLong()) }.toByteArray()
    )

    @Test
    fun readsOptionsInOneRequestWithNoLimit() = runTest {
        val channel = FakeChannel()
        channel.replies.add(flickerReply(2))
        val client = CameraSettingsClient { channel }

        assertEquals(mapOf(flicker to CameraValue.Number(2)), client.readOptions(listOf(flicker)))
        assertEquals(1, channel.sent.size)
        assertEquals(CameraOptionCodec.CMD_GET_OPTIONS, channel.sent[0].command)
        assertArrayEquals(hex("0a014c"), channel.sent[0].payload)
    }

    @Test
    fun anEmptyReadSendsNothing() = runTest {
        val channel = FakeChannel()
        val client = CameraSettingsClient { channel }
        assertEquals(emptyMap<ParameterSpec, CameraValue>(), client.readOptions(emptyList()))
        assertEquals(emptyMap<ParameterSpec, CameraValue>(), client.readShootingParameters(7, emptyList()))
        assertTrue(channel.sent.isEmpty())
    }

    @Test
    fun aReadIsNullWithNoLinkNoReplyOrAnErrorStatus() = runTest {
        assertNull(CameraSettingsClient { null }.readOptions(listOf(flicker)))

        val silent = FakeChannel()
        silent.replies.add(null)
        assertNull(CameraSettingsClient { silent }.readOptions(listOf(flicker)))

        val refusing = FakeChannel()
        refusing.replies.add(CameraReply(400, "unknown msg code.".toByteArray()))
        assertNull(CameraSettingsClient { refusing }.readOptions(listOf(flicker)))
    }

    @Test
    fun aSplitReadMergesItsGroupsAndFailsIfOneFails() = runTest {
        val specs = ShootingParameters.all
        val channel = FakeChannel(maxReplyBodyBytes = 221)
        // Each group is answered by listing its types with no values: every one the kind's zero
        channel.answer = { request ->
            val fields = ProtoReader.parse(request.payload)!!
            val types = ProtoReader.repeatedVarints(fields, 1)!!
            val w = ProtoWriter()
            for (t in types) w.varint(1, t)
            CameraReply(200, w.toByteArray())
        }
        val values = CameraSettingsClient { channel }.readShootingParameters(7, specs)!!
        assertTrue(channel.sent.size >= 2)
        assertEquals(specs.filterNot { it.unbounded }.toSet(), values.keys)
        // No request on the limited link asked for the repeated field, and each named mode 7
        for (request in channel.sent) {
            assertEquals(CameraOptionCodec.CMD_GET_PHOTOGRAPHY_OPTIONS, request.command)
            val fields = ProtoReader.parse(request.payload)!!
            assertTrue(ShootingParameters.RES_REC_LIMIT.type.toLong() !in ProtoReader.repeatedVarints(fields, 1)!!)
            assertEquals(7L, ProtoReader.first(fields, 2)!!.numeric)
        }

        var count = 0
        channel.sent.clear()
        channel.answer = { if (++count == 2) null else CameraReply(200, ByteArray(0)) }
        assertNull(CameraSettingsClient { channel }.readShootingParameters(7, specs))
    }

    @Test
    fun aWriteTheCameraKeepsIsKept() = runTest {
        val channel = FakeChannel()
        channel.replies.add(ok("084c"))
        channel.replies.add(flickerReply(2))
        val outcome = CameraSettingsClient { channel }.writeOption(flicker, CameraValue.Number(2))

        assertEquals(WriteOutcome.Kept(CameraValue.Number(2)), outcome)
        assertEquals(listOf(CameraOptionCodec.CMD_SET_OPTIONS, CameraOptionCodec.CMD_GET_OPTIONS), channel.sent.map { it.command })
        assertArrayEquals(hex("084c1203e00402"), channel.sent[0].payload)
        assertArrayEquals(hex("0a014c"), channel.sent[1].payload)
    }

    @Test
    fun aValueTheCameraReplacesIsChanged() = runTest {
        // Field of view LINEAR (1) is kept as DEWARP (13)
        val fov = ShootingParameters.FOV_TYPE
        val channel = FakeChannel()
        channel.replies.add(ok("0821"))
        channel.replies.add(CameraReply(200, ProtoWriter().varint(1, 33).message(2) { varint(33, 13) }.toByteArray()))
        val outcome = CameraSettingsClient { channel }.writeShootingParameter(7, fov, CameraValue.Number(1))

        assertEquals(WriteOutcome.Changed(CameraValue.Number(13)), outcome)
        assertEquals(
            listOf(CameraOptionCodec.CMD_SET_PHOTOGRAPHY_OPTIONS, CameraOptionCodec.CMD_GET_PHOTOGRAPHY_OPTIONS),
            channel.sent.map { it.command }
        )
        assertArrayEquals(hex("0a012112038802011807"), channel.sent[0].payload)
        assertArrayEquals(hex("0a01211007"), channel.sent[1].payload)
    }

    @Test
    fun aDoubleReadBackWithinRoundingIsKept() = runTest {
        val zoom = ShootingParameters.ZOOM_SCALE
        val channel = FakeChannel()
        channel.replies.add(ok("0835"))
        channel.replies.add(CameraReply(200, ProtoWriter().varint(1, 53).message(2) { double(53, 1.5 + 1e-12) }.toByteArray()))
        val outcome = CameraSettingsClient { channel }.writeShootingParameter(7, zoom, CameraValue.Real(1.5))
        assertTrue(outcome is WriteOutcome.Kept)
    }

    @Test
    fun anErrorStatusOrAReplyNotNamingTheTypeIsRefused() = runTest {
        val refusing = FakeChannel()
        refusing.replies.add(CameraReply(500, "msg execute err.".toByteArray()))
        assertEquals(WriteOutcome.Refused(500), CameraSettingsClient { refusing }.writeOption(flicker, CameraValue.Number(2)))
        assertEquals(1, refusing.sent.size)

        val otherType = FakeChannel()
        otherType.replies.add(ok("086f"))
        assertEquals(WriteOutcome.Refused(200), CameraSettingsClient { otherType }.writeOption(flicker, CameraValue.Number(2)))
        assertEquals(1, otherType.sent.size)

        val empty = FakeChannel()
        empty.replies.add(ok(""))
        assertEquals(WriteOutcome.Refused(200), CameraSettingsClient { empty }.writeShootingParameter(7, ShootingParameters.FOV_TYPE, CameraValue.Number(2)))
    }

    @Test
    fun aWriteWithNoReadBackIsUnconfirmed() = runTest {
        val channel = FakeChannel()
        channel.replies.add(ok("084c"))
        channel.replies.add(null)
        assertEquals(WriteOutcome.Unconfirmed, CameraSettingsClient { channel }.writeOption(flicker, CameraValue.Number(2)))

        // A read-back that does not list the type is no confirmation either
        val unlisted = FakeChannel()
        unlisted.replies.add(ok("084c"))
        unlisted.replies.add(ok(""))
        assertEquals(WriteOutcome.Unconfirmed, CameraSettingsClient { unlisted }.writeOption(flicker, CameraValue.Number(2)))
    }

    @Test
    fun aWriteWithNoLinkOrNoReplyHasNoAnswer() = runTest {
        assertEquals(WriteOutcome.NoAnswer, CameraSettingsClient { null }.writeOption(flicker, CameraValue.Number(2)))
        val silent = FakeChannel()
        silent.replies.add(null)
        assertEquals(WriteOutcome.NoAnswer, CameraSettingsClient { silent }.writeOption(flicker, CameraValue.Number(2)))
        assertEquals(1, silent.sent.size)
    }

    @Test
    fun aValueOfTheWrongKindIsNotSent() = runTest {
        val channel = FakeChannel()
        assertEquals(WriteOutcome.Invalid, CameraSettingsClient { channel }.writeOption(flicker, CameraValue.Flag(true)))
        assertEquals(0, channel.sent.size)
    }

    @Test
    fun concurrentWritesKeepEachSetBesideItsReadBack() = runTest {
        val channel = FakeChannel()
        val gate = CompletableDeferred<Unit>()
        // The first set is held until the second write has been started
        channel.answer = { request ->
            val fields = ProtoReader.parse(request.payload)!!
            val type = ProtoReader.repeatedVarints(fields, 1)!!.single()
            when (request.command) {
                CameraOptionCodec.CMD_SET_OPTIONS -> {
                    if (type == 76L) gate.await()
                    CameraReply(200, ProtoWriter().varint(1, type).toByteArray())
                }
                else -> CameraReply(200, ProtoWriter().varint(1, type).message(2) { varint(type.toInt(), 1) }.toByteArray())
            }
        }
        val client = CameraSettingsClient { channel }
        val first = async { client.writeOption(flicker, CameraValue.Number(1)) }
        runCurrent()
        val second = async { client.writeOption(CameraOptions.LED_SWITCH, CameraValue.Number(1)) }
        runCurrent()
        // The second waits for the first, which is still waiting for its set's reply
        assertEquals(1, channel.sent.size)
        gate.complete(Unit)

        assertEquals(WriteOutcome.Kept(CameraValue.Number(1)), first.await())
        assertEquals(WriteOutcome.Kept(CameraValue.Number(1)), second.await())
        val order = channel.sent.map { it.command to ProtoReader.repeatedVarints(ProtoReader.parse(it.payload)!!, 1)!!.single() }
        assertEquals(
            listOf(
                CameraOptionCodec.CMD_SET_OPTIONS to 76L,
                CameraOptionCodec.CMD_GET_OPTIONS to 76L,
                CameraOptionCodec.CMD_SET_OPTIONS to 120L,
                CameraOptionCodec.CMD_GET_OPTIONS to 120L
            ),
            order
        )
    }

    @Test
    fun readsATimelapseInterval() = runTest {
        val channel = FakeChannel()
        channel.replies.add(ok("0a0310f403"))
        val client = CameraSettingsClient { channel }

        assertEquals(500, client.readTimelapseInterval(1))
        assertEquals(CameraOptionCodec.CMD_GET_TIMELAPSE_OPTIONS, channel.sent.single().command)
        assertArrayEquals(hex("0801"), channel.sent.single().payload)

        // No reply, an error status, no link
        assertNull(client.readTimelapseInterval(1))
        channel.replies.add(CameraReply(500, ByteArray(0)))
        assertNull(client.readTimelapseInterval(1))
        assertNull(CameraSettingsClient { null }.readTimelapseInterval(1))
    }

    @Test
    fun aTimelapseIntervalWriteIsReadBack() = runTest {
        val channel = FakeChannel()
        val client = CameraSettingsClient { channel }

        // Kept
        channel.replies.addAll(listOf(ok(""), ok("0a0310d00f")))
        assertEquals(WriteOutcome.Kept(CameraValue.Number(2000)), client.writeTimelapseInterval(1, 2000))
        assertEquals(
            listOf(CameraOptionCodec.CMD_SET_TIMELAPSE_OPTIONS, CameraOptionCodec.CMD_GET_TIMELAPSE_OPTIONS),
            channel.sent.map { it.command }
        )
        assertArrayEquals(hex("0a0310d00f1001"), channel.sent[0].payload)
        assertArrayEquals(hex("0801"), channel.sent[1].payload)

        // The camera answers 200 and keeps the interval it had, as it did for Starlapse
        channel.replies.addAll(listOf(ok(""), ok("0a0310b817")))
        assertEquals(WriteOutcome.Changed(CameraValue.Number(3000)), client.writeTimelapseInterval(5, 10000))

        // Refused, then accepted without a read-back, then no answer at all
        channel.replies.add(CameraReply(500, ByteArray(0)))
        assertEquals(WriteOutcome.Refused(500), client.writeTimelapseInterval(1, 2000))
        channel.replies.addAll(listOf(ok(""), null))
        assertEquals(WriteOutcome.Unconfirmed, client.writeTimelapseInterval(1, 2000))
        assertEquals(WriteOutcome.NoAnswer, client.writeTimelapseInterval(1, 2000))

        // Nothing is sent for an interval that is not positive
        val before = channel.sent.size
        assertEquals(WriteOutcome.Invalid, client.writeTimelapseInterval(1, 0))
        assertEquals(before, channel.sent.size)
    }

    @Test
    fun zoomIsReadAndSetWithAReadAfterwards() = runTest {
        val channel = FakeChannel()
        val client = CameraSettingsClient { channel }

        channel.replies.add(ok("0864"))
        assertEquals(100, client.readZoom())
        assertEquals(CameraOptionCodec.CMD_GET_ZOOM, channel.sent[0].command)
        assertEquals(0, channel.sent[0].payload.size)

        // Kept: 1.5x is 150, which the camera reads back
        channel.replies.addAll(listOf(ok(""), ok("089601")))
        assertEquals(WriteOutcome.Kept(CameraValue.Number(150)), client.writeZoom(150))
        assertEquals(CameraOptionCodec.CMD_SET_ZOOM, channel.sent[1].command)
        assertArrayEquals(hex("089601"), channel.sent[1].payload)
        assertEquals(CameraOptionCodec.CMD_GET_ZOOM, channel.sent[2].command)

        // Another value read back, refused, no read-back, no answer
        channel.replies.addAll(listOf(ok(""), ok("0864")))
        assertEquals(WriteOutcome.Changed(CameraValue.Number(100)), client.writeZoom(200))
        channel.replies.add(CameraReply(400, ByteArray(0)))
        assertEquals(WriteOutcome.Refused(400), client.writeZoom(200))
        channel.replies.addAll(listOf(ok(""), null))
        assertEquals(WriteOutcome.Unconfirmed, client.writeZoom(200))
        assertEquals(WriteOutcome.NoAnswer, client.writeZoom(200))
        assertNull(client.readZoom())

        // Below 1x the camera keeps a value that is not the one sent, so nothing is sent
        val before = channel.sent.size
        assertEquals(WriteOutcome.Invalid, client.writeZoom(50))
        assertEquals(before, channel.sent.size)
    }

    @Test
    fun aZoomReplyThatIsEmptyOrMalformedIsNotRead() {
        assertNull(CameraOptionCodec.parseZoomReply(ByteArray(0)))
        assertNull(CameraOptionCodec.parseZoomReply(hex("08")))
        assertEquals(200, CameraOptionCodec.parseZoomReply(hex("08c801")))
    }
}
