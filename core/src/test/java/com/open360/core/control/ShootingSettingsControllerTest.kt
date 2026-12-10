package com.open360.core.control

import com.open360.core.ble.CameraMode
import com.open360.core.protocol.ProtoField
import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
import com.open360.core.protocol.WireType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShootingSettingsControllerTest {

    /**
     * A camera that keeps shooting parameters per function mode and timelapse intervals per
     * mode, answering as a GO 3S does: every set is taken with 200, and [replaced] names the
     * values it then keeps another one for.
     */
    private class FakeCamera : CameraCommandChannel {
        override val maxReplyBodyBytes: Int? = null
        val commands = ArrayList<Int>()
        val kept = HashMap<Int, HashMap<Int, ProtoField>>()
        val intervals = HashMap<Int, Int>()
        val replaced = HashMap<Pair<Int, Long>, Long>()
        var allowedIntervals: Set<Int>? = null
        var silent = false
        var setStatus = 200
        var gate: CompletableDeferred<Unit>? = null

        fun put(functionMode: Int, spec: ParameterSpec, value: CameraValue) {
            store(functionMode, ProtoReader.parse(CameraOptionCodec.setShootingParameterRequest(functionMode, spec, value)!!)!!)
        }

        fun number(functionMode: Int, spec: ParameterSpec): Long? = kept[functionMode]?.get(spec.type)?.numeric

        private fun store(functionMode: Int, request: List<ProtoField>) {
            val values = ProtoReader.parse(ProtoReader.first(request, 2)!!.bytes)!!
            val mode = kept.getOrPut(functionMode) { HashMap() }
            for (field in values) {
                val other = replaced[field.number to field.numeric]
                mode[field.number] = if (other != null && field.wireType == WireType.VARINT) {
                    ProtoReader.parse(ProtoWriter().varint(field.number, other).toByteArray())!!.single()
                } else {
                    field
                }
            }
        }

        override suspend fun request(commandCode: Int, payload: ByteArray, timeoutMs: Long): CameraReply? {
            commands.add(commandCode)
            if (silent) return null
            val request = ProtoReader.parse(payload)!!
            return when (commandCode) {
                CameraOptionCodec.CMD_GET_PHOTOGRAPHY_OPTIONS -> {
                    val types = ProtoReader.repeatedVarints(request, 1)!!
                    val mode = kept[ProtoReader.first(request, 2)!!.numeric.toInt()].orEmpty()
                    val reply = ProtoWriter()
                    val values = ProtoWriter()
                    for (type in types) {
                        val field = mode[type.toInt()] ?: continue
                        reply.varint(1, type)
                        if (field.wireType == WireType.VARINT) values.varint(field.number, field.numeric) else values.bytes(field.number, field.bytes)
                    }
                    CameraReply(200, reply.bytes(2, values.toByteArray()).toByteArray())
                }
                CameraOptionCodec.CMD_SET_PHOTOGRAPHY_OPTIONS -> {
                    gate?.await()
                    if (setStatus != 200) return CameraReply(setStatus, ByteArray(0))
                    store(ProtoReader.first(request, 3)!!.numeric.toInt(), request)
                    val reply = ProtoWriter()
                    for (type in ProtoReader.repeatedVarints(request, 1)!!) reply.varint(1, type)
                    CameraReply(200, reply.toByteArray())
                }
                CameraOptionCodec.CMD_GET_TIMELAPSE_OPTIONS -> {
                    val interval = intervals[ProtoReader.first(request, 1)!!.numeric.toInt()] ?: 0
                    CameraReply(200, ProtoWriter().message(1) { varint(1, 0).varint(2, interval.toLong()).varint(3, 1) }.toByteArray())
                }
                CameraOptionCodec.CMD_SET_TIMELAPSE_OPTIONS -> {
                    val options = ProtoReader.parse(ProtoReader.first(request, 1)!!.bytes)!!
                    val interval = ProtoReader.first(options, 2)!!.numeric.toInt()
                    if (allowedIntervals?.contains(interval) != false) intervals[ProtoReader.first(request, 2)!!.numeric.toInt()] = interval
                    CameraReply(200, ByteArray(0))
                }
                else -> CameraReply(400, "unknown msg code.".toByteArray())
            }
        }
    }

    private val p = ShootingParameters

    private fun cameraInVideo() = FakeCamera().apply {
        put(7, p.RECORD_RESOLUTION, CameraValue.Number(24))
        put(7, p.FOV_TYPE, CameraValue.Number(2))
        put(7, p.FLOW_STATE_LEVEL, CameraValue.Number(1))
        put(7, p.GAMMA_MODE, CameraValue.Number(3))
        put(7, p.VIDEO_EXPOSURE, ExposureSetting(5, 200, 1.0 / 60).toValue())
        put(7, p.EXPOSURE_BIAS, CameraValue.Number(0))
        put(7, p.WHITE_BALANCE, CameraValue.Number(0))
        put(7, p.WHITE_BALANCE_VALUE, CameraValue.Number(0))
    }

    private val video = Go3sShootingMenu.of(CameraMode.VIDEO)

    private fun ShootingSettingsState.value(setting: ShootingSetting) = rows.firstOrNull { it.setting == setting }?.value

    @Test
    fun openingReadsTheModeAndShowsItsLines() = runTest {
        val camera = cameraInVideo()
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        assertEquals(ShootingSettingsState(), controller.state.value)

        controller.open(CameraMode.VIDEO, video)
        assertTrue(controller.state.value.loading)
        assertEquals(CameraMode.VIDEO, controller.state.value.mode)
        advanceUntilIdle()

        val state = controller.state.value
        assertFalse(state.loading)
        assertFalse(state.failed)
        assertEquals("4K", state.value(ShootingSetting.RESOLUTION))
        assertEquals("UltraWide", state.value(ShootingSetting.FIELD_OF_VIEW))
        assertEquals("Flat", state.value(ShootingSetting.FILTER))
        assertEquals(listOf(CameraOptionCodec.CMD_GET_PHOTOGRAPHY_OPTIONS), camera.commands)
    }

    @Test
    fun aReadWithNoAnswerFailsAndCanBeTriedAgain() = runTest {
        val camera = cameraInVideo().apply { silent = true }
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.VIDEO, video)
        advanceUntilIdle()
        assertTrue(controller.state.value.failed)
        assertTrue(controller.state.value.rows.isEmpty())
        // Nothing can be chosen from a sheet that did not load
        controller.choose(ShootingSetting.FILTER, 0)
        advanceUntilIdle()
        assertEquals(1, camera.commands.size)

        camera.silent = false
        controller.retry()
        advanceUntilIdle()
        assertFalse(controller.state.value.failed)
        assertEquals("Flat", controller.state.value.value(ShootingSetting.FILTER))
    }

    @Test
    fun aChoiceIsSetReadBackAndTheModeReadAgain() = runTest {
        val camera = cameraInVideo()
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.VIDEO, video)
        advanceUntilIdle()
        camera.commands.clear()

        controller.choose(ShootingSetting.FILTER, 1)
        assertEquals(ShootingSetting.FILTER, controller.state.value.busy)
        advanceUntilIdle()

        val state = controller.state.value
        assertNull(state.busy)
        assertNull(state.notice)
        assertEquals("Vivid", state.value(ShootingSetting.FILTER))
        assertEquals(2L, camera.number(7, p.GAMMA_MODE))
        assertEquals(
            listOf(
                CameraOptionCodec.CMD_SET_PHOTOGRAPHY_OPTIONS,
                CameraOptionCodec.CMD_GET_PHOTOGRAPHY_OPTIONS,
                CameraOptionCodec.CMD_GET_PHOTOGRAPHY_OPTIONS
            ),
            camera.commands
        )
    }

    @Test
    fun choosingWhatIsAlreadySetSendsNothing() = runTest {
        val camera = cameraInVideo()
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.VIDEO, video)
        advanceUntilIdle()
        camera.commands.clear()
        controller.choose(ShootingSetting.FILTER, 2)
        controller.choose(ShootingSetting.SHUTTER, 0)
        controller.choose(ShootingSetting.FILTER, 99)
        advanceUntilIdle()
        assertTrue(camera.commands.isEmpty())
        assertNull(controller.state.value.busy)
    }

    @Test
    fun aValueTheCameraReplacesIsShownWithANotice() = runTest {
        val camera = cameraInVideo()
        // Asked for Narrow, the camera keeps Dewarp
        camera.replaced[p.FOV_TYPE.type to 3L] = 13L
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.VIDEO, video)
        advanceUntilIdle()

        controller.choose(ShootingSetting.FIELD_OF_VIEW, 4)
        advanceUntilIdle()
        val state = controller.state.value
        assertEquals("Dewarp", state.value(ShootingSetting.FIELD_OF_VIEW))
        assertEquals("The camera kept Field of View at Dewarp.", state.notice)

        controller.dismissNotice()
        assertNull(controller.state.value.notice)
    }

    @Test
    fun aRefusedChangeLeavesTheLineAsItWas() = runTest {
        val camera = cameraInVideo().apply { setStatus = 500 }
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.VIDEO, video)
        advanceUntilIdle()
        controller.choose(ShootingSetting.FILTER, 1)
        advanceUntilIdle()
        assertEquals("Flat", controller.state.value.value(ShootingSetting.FILTER))
        assertEquals("The camera refused the change.", controller.state.value.notice)
    }

    @Test
    fun aLinkThatGoesSilentKeepsTheLinesAndSaysSo() = runTest {
        val camera = cameraInVideo()
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.VIDEO, video)
        advanceUntilIdle()
        camera.silent = true
        controller.choose(ShootingSetting.FILTER, 1)
        advanceUntilIdle()
        val state = controller.state.value
        assertEquals("Flat", state.value(ShootingSetting.FILTER))
        assertEquals("The camera did not answer.", state.notice)
        assertNull(state.busy)
        assertFalse(state.failed)
    }

    @Test
    fun aSecondChoiceWaitsForTheFirstToFinish() = runTest {
        val camera = cameraInVideo()
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.VIDEO, video)
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        camera.gate = gate

        controller.choose(ShootingSetting.FILTER, 1)
        runCurrent()
        // Ignored: the filter's change is still on its way
        controller.choose(ShootingSetting.STABILIZATION, 3)
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals("Vivid", controller.state.value.value(ShootingSetting.FILTER))
        assertEquals("Standard", controller.state.value.value(ShootingSetting.STABILIZATION))
        assertEquals(1L, camera.number(7, p.FLOW_STATE_LEVEL))
    }

    @Test
    fun manualExposureBringsItsShutterAndIso() = runTest {
        val camera = cameraInVideo()
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.VIDEO, video)
        advanceUntilIdle()

        controller.choose(ShootingSetting.EXPOSURE, 1)
        advanceUntilIdle()
        var state = controller.state.value
        assertNull(state.notice)
        assertEquals("Manual", state.value(ShootingSetting.EXPOSURE))
        assertEquals("1/60", state.value(ShootingSetting.SHUTTER))
        assertEquals("200", state.value(ShootingSetting.ISO))
        assertNull(state.value(ShootingSetting.EV))

        val shutter = state.rows.first { it.setting == ShootingSetting.SHUTTER }
        controller.choose(ShootingSetting.SHUTTER, shutter.choices.indexOf("1/500"))
        advanceUntilIdle()
        state = controller.state.value
        assertNull(state.notice)
        assertEquals("1/500", state.value(ShootingSetting.SHUTTER))
        assertEquals("200", state.value(ShootingSetting.ISO))
    }

    @Test
    fun aPresetWhiteBalanceIsClearedThenTheValueSet() = runTest {
        val camera = cameraInVideo().apply { put(7, p.WHITE_BALANCE, CameraValue.Number(2)) }
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.VIDEO, video)
        advanceUntilIdle()
        assertEquals("Other", controller.state.value.value(ShootingSetting.WHITE_BALANCE))

        controller.choose(ShootingSetting.WHITE_BALANCE, 3)
        advanceUntilIdle()
        assertEquals(0L, camera.number(7, p.WHITE_BALANCE))
        assertEquals(5000L, camera.number(7, p.WHITE_BALANCE_VALUE))
        assertEquals("5000K", controller.state.value.value(ShootingSetting.WHITE_BALANCE))
        assertNull(controller.state.value.notice)
    }

    @Test
    fun timelapseReadsAndSetsItsInterval() = runTest {
        val camera = FakeCamera().apply {
            put(2, p.RECORD_RESOLUTION, CameraValue.Number(31))
            put(2, p.FOV_TYPE, CameraValue.Number(14))
            put(2, p.GAMMA_MODE, CameraValue.Number(0))
            put(2, p.VIDEO_EXPOSURE, ExposureSetting(5, 200, 0.01).toValue())
            put(2, p.EXPOSURE_BIAS, CameraValue.Number(0))
            put(2, p.WHITE_BALANCE, CameraValue.Number(0))
            put(2, p.WHITE_BALANCE_VALUE, CameraValue.Number(0))
            intervals[1] = 500
        }
        val menu = Go3sShootingMenu.of(CameraMode.TIMELAPSE)
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.TIMELAPSE, menu)
        advanceUntilIdle()
        assertEquals("0.5 s", controller.state.value.value(ShootingSetting.INTERVAL))

        val interval = controller.state.value.rows.first { it.setting == ShootingSetting.INTERVAL }
        controller.choose(ShootingSetting.INTERVAL, interval.choices.indexOf("2 s"))
        advanceUntilIdle()
        assertEquals(2000, camera.intervals[1])
        assertEquals("2 s", controller.state.value.value(ShootingSetting.INTERVAL))
        assertNull(controller.state.value.notice)

        // An interval the camera does not offer stays as it was, and the sheet says so
        camera.allowedIntervals = setOf(500)
        controller.choose(ShootingSetting.INTERVAL, interval.choices.indexOf("1 s"))
        advanceUntilIdle()
        assertEquals("2 s", controller.state.value.value(ShootingSetting.INTERVAL))
        assertEquals("The camera kept Interval at 2 s.", controller.state.value.notice)
    }

    @Test
    fun openingAnotherModeReplacesTheFirst() = runTest {
        val camera = cameraInVideo().apply {
            put(6, p.PHOTO_SIZE_ID, CameraValue.Number(4))
            put(6, p.RAW_CAPTURE_TYPE, CameraValue.Number(3))
            put(6, p.FOV_TYPE, CameraValue.Number(14))
        }
        val controller = ShootingSettingsController(CameraSettingsClient { camera }, this)
        controller.open(CameraMode.VIDEO, video)
        // Before the first read is in
        controller.open(CameraMode.PHOTO, Go3sShootingMenu.of(CameraMode.PHOTO))
        advanceUntilIdle()
        val state = controller.state.value
        assertEquals(CameraMode.PHOTO, state.mode)
        assertEquals("4:3", state.value(ShootingSetting.PHOTO_RATIO))
        assertNull(state.value(ShootingSetting.RESOLUTION))

        controller.close()
        assertEquals(ShootingSettingsState(), controller.state.value)
        controller.choose(ShootingSetting.PHOTO_RATIO, 1)
        advanceUntilIdle()
        assertEquals(4L, camera.number(6, p.PHOTO_SIZE_ID))
    }
}
