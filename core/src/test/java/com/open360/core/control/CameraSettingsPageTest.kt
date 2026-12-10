package com.open360.core.control

import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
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
class CameraSettingsPageTest {

    /**
     * A camera holding numeric options, answering GET_OPTIONS and SET_OPTIONS as a GO 3S does.
     * [replaced] names values it keeps another one for.
     */
    private class FakeCamera : CameraCommandChannel {
        override val maxReplyBodyBytes: Int? = null
        val commands = ArrayList<Int>()
        val options = HashMap<Int, Long>()
        val texts = HashMap<Int, String>()
        val asked = ArrayList<List<Long>>()
        val replaced = HashMap<Pair<Int, Long>, Long>()
        var silent = false
        var setStatus = 200
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun request(commandCode: Int, payload: ByteArray, timeoutMs: Long): CameraReply? {
            commands.add(commandCode)
            if (silent) return null
            val request = ProtoReader.parse(payload)!!
            val types = ProtoReader.repeatedVarints(request, 1)!!
            return when (commandCode) {
                CameraOptionCodec.CMD_GET_OPTIONS -> {
                    asked.add(types)
                    val reply = ProtoWriter()
                    val values = ProtoWriter()
                    for (type in types) {
                        val text = texts[type.toInt()]
                        val value = options[type.toInt()]
                        if (text == null && value == null) continue
                        reply.varint(1, type)
                        if (text != null) values.bytes(type.toInt(), text.toByteArray()) else values.varint(type.toInt(), value!!)
                    }
                    CameraReply(200, reply.bytes(2, values.toByteArray()).toByteArray())
                }
                CameraOptionCodec.CMD_SET_OPTIONS -> {
                    gate?.await()
                    if (setStatus != 200) return CameraReply(setStatus, ByteArray(0))
                    for (field in ProtoReader.parse(ProtoReader.first(request, 2)!!.bytes)!!) {
                        options[field.number] = replaced[field.number to field.numeric] ?: field.numeric
                    }
                    val reply = ProtoWriter()
                    for (type in types) reply.varint(1, type)
                    CameraReply(200, reply.toByteArray())
                }
                else -> CameraReply(400, "unknown msg code.".toByteArray())
            }
        }
    }

    private val flicker = CameraOptions.FLICKER.type
    private val powerOff = CameraOptions.AUTO_SHUTDOWN_TIME.type
    private val light = CameraOptions.LED_SWITCH.type

    // As the GO 3S was found: anti-flicker auto, power off after 3 minutes, light on
    private fun cameraAsFound() = FakeCamera().apply {
        options[flicker] = 0
        options[powerOff] = 180
        options[light] = 1
    }

    private fun CameraSettingsPageState.value(setting: CameraSetting) = rows.firstOrNull { it.setting == setting }?.value

    @Test
    fun loadingReadsTheSettingsAndWordsThem() = runTest {
        val camera = cameraAsFound()
        val controller = CameraSettingsPageController(CameraSettingsClient { camera }, this)
        assertEquals(CameraSettingsPageState(), controller.state.value)

        controller.load()
        assertTrue(controller.state.value.loading)
        advanceUntilIdle()

        val state = controller.state.value
        assertFalse(state.loading)
        assertFalse(state.failed)
        assertEquals(
            listOf(
                CameraSettingRow(CameraSetting.ANTI_FLICKER, "Auto", listOf("Auto", "50 Hz", "60 Hz"), 0),
                CameraSettingRow(CameraSetting.AUTO_POWER_OFF, "3 min", listOf("Never", "3 min", "5 min"), 1),
                CameraSettingRow(CameraSetting.INDICATOR_LIGHT, "On", listOf("Off", "On"), 1)
            ),
            state.rows
        )
        assertEquals(listOf(CameraOptionCodec.CMD_GET_OPTIONS), camera.commands)
    }

    @Test
    fun aValueThePageDoesNotOfferIsStillWorded() {
        val rows = CameraSettingRows.rows(
            mapOf(
                CameraOptions.FLICKER to CameraValue.Number(7),
                CameraOptions.AUTO_SHUTDOWN_TIME to CameraValue.Number(600)
            )
        )
        // The light was not reported, so it has no line
        assertEquals(listOf(CameraSetting.ANTI_FLICKER, CameraSetting.AUTO_POWER_OFF), rows.map { it.setting })
        assertEquals(listOf("Other" to -1, "10 min" to -1), rows.map { it.value to it.selected })
        assertEquals(
            "90 s",
            CameraSettingRows.rows(mapOf(CameraOptions.AUTO_SHUTDOWN_TIME to CameraValue.Number(90))).single().value
        )
    }

    @Test
    fun aChoiceIsSentAndTheCameraReadAgain() = runTest {
        val camera = cameraAsFound()
        val controller = CameraSettingsPageController(CameraSettingsClient { camera }, this)
        controller.load()
        advanceUntilIdle()
        camera.commands.clear()

        // 50 Hz is the camera's value 2
        controller.choose(CameraSetting.ANTI_FLICKER, 1)
        assertEquals(CameraSetting.ANTI_FLICKER, controller.state.value.busy)
        advanceUntilIdle()

        assertEquals(2L, camera.options[flicker])
        val state = controller.state.value
        assertNull(state.busy)
        assertNull(state.notice)
        assertEquals("50 Hz", state.value(CameraSetting.ANTI_FLICKER))
        // The set, its read-back, then the whole page again
        assertEquals(
            listOf(CameraOptionCodec.CMD_SET_OPTIONS, CameraOptionCodec.CMD_GET_OPTIONS, CameraOptionCodec.CMD_GET_OPTIONS),
            camera.commands
        )

        controller.choose(CameraSetting.AUTO_POWER_OFF, 0)
        controller.choose(CameraSetting.INDICATOR_LIGHT, 0)
        advanceUntilIdle()
        // The second tap came while the first was on its way and was ignored
        assertEquals(0L, camera.options[powerOff])
        assertEquals(1L, camera.options[light])
        assertEquals("Never", controller.state.value.value(CameraSetting.AUTO_POWER_OFF))
    }

    @Test
    fun theChoiceAlreadySetSendsNothing() = runTest {
        val camera = cameraAsFound()
        val controller = CameraSettingsPageController(CameraSettingsClient { camera }, this)
        controller.load()
        advanceUntilIdle()
        camera.commands.clear()

        controller.choose(CameraSetting.INDICATOR_LIGHT, 1)
        controller.choose(CameraSetting.INDICATOR_LIGHT, 5)
        advanceUntilIdle()
        assertTrue(camera.commands.isEmpty())
        assertNull(controller.state.value.busy)
    }

    @Test
    fun aChangeTheCameraDoesNotKeepIsSaid() = runTest {
        val camera = cameraAsFound()
        val controller = CameraSettingsPageController(CameraSettingsClient { camera }, this)
        controller.load()
        advanceUntilIdle()

        // Keeps 3 minutes when asked for 5
        camera.replaced[powerOff to 300L] = 180L
        controller.choose(CameraSetting.AUTO_POWER_OFF, 2)
        advanceUntilIdle()
        assertEquals("The camera kept Auto Power Off at 3 min.", controller.state.value.notice)
        assertEquals("3 min", controller.state.value.value(CameraSetting.AUTO_POWER_OFF))
        controller.dismissNotice()
        assertNull(controller.state.value.notice)

        camera.setStatus = 500
        controller.choose(CameraSetting.INDICATOR_LIGHT, 0)
        advanceUntilIdle()
        assertEquals("The camera refused the change.", controller.state.value.notice)
        assertEquals("On", controller.state.value.value(CameraSetting.INDICATOR_LIGHT))

        camera.silent = true
        controller.choose(CameraSetting.INDICATOR_LIGHT, 0)
        advanceUntilIdle()
        assertEquals("The camera did not answer.", controller.state.value.notice)
        // The lines stay as last reported
        assertEquals(3, controller.state.value.rows.size)
        assertNull(controller.state.value.busy)
    }

    @Test
    fun aReadWithNoAnswerFailsAndLoadTriesAgain() = runTest {
        val camera = cameraAsFound().apply { silent = true }
        val controller = CameraSettingsPageController(CameraSettingsClient { camera }, this)
        controller.load()
        advanceUntilIdle()
        assertTrue(controller.state.value.failed)
        assertTrue(controller.state.value.rows.isEmpty())
        // Nothing can be chosen on a page that did not load
        controller.choose(CameraSetting.INDICATOR_LIGHT, 0)
        advanceUntilIdle()
        assertEquals(listOf(CameraOptionCodec.CMD_GET_OPTIONS), camera.commands)

        camera.silent = false
        controller.load()
        advanceUntilIdle()
        assertFalse(controller.state.value.failed)
        assertEquals(3, controller.state.value.rows.size)

        // With no link at all
        val unlinked = CameraSettingsPageController(CameraSettingsClient { null }, this)
        unlinked.load()
        advanceUntilIdle()
        assertTrue(unlinked.state.value.failed)
    }

    @Test
    fun closingDropsAChangeOnItsWay() = runTest {
        val camera = cameraAsFound().apply { gate = CompletableDeferred() }
        val controller = CameraSettingsPageController(CameraSettingsClient { camera }, this)
        controller.load()
        advanceUntilIdle()

        controller.choose(CameraSetting.INDICATOR_LIGHT, 0)
        runCurrent()
        assertEquals(CameraSetting.INDICATOR_LIGHT, controller.state.value.busy)
        controller.close()
        assertEquals(CameraSettingsPageState(), controller.state.value)
        camera.gate!!.complete(Unit)
        advanceUntilIdle()
        // The page stays empty: the cancelled change reports nothing
        assertEquals(CameraSettingsPageState(), controller.state.value)
    }

    @Test
    fun theCameraDescribesItself() = runTest {
        val o = CameraOptions
        val camera = cameraAsFound().apply {
            texts[o.CAMERA_TYPE.type] = "Insta360 GO 3S"
            texts[o.SERIAL_NUMBER.type] = "IATEST0000001"
            texts[o.FIRMWARE_REVISION.type] = "v9.0.59"
            texts[o.OTA_PKG_VERSION.type] = "v1.3.59"
            texts[o.BLE_VERSION.type] = "v8.0.4.11"
            // Out of its pod the camera gives the pod's versions empty
            texts[o.BOX_VERSION.type] = ""
            texts[o.BOX_OTA_PKG_VERSION.type] = ""
            texts[o.BOX_BT_VERSION.type] = ""
            options[o.ACTIVATE_TIME.type] = 1_791_644_140_000
        }
        val controller = CameraSettingsPageController(CameraSettingsClient { camera }, this)
        controller.load()
        advanceUntilIdle()

        assertEquals(
            listOf("Model", "Serial Number", "Firmware", "Camera Software", "Bluetooth Firmware", "Activated"),
            controller.state.value.info.map { it.label }
        )
        // The firmware version is the one Insta360 numbers its releases by
        assertEquals("v1.3.59", controller.state.value.info.first { it.label == "Firmware" }.value)
        assertEquals("v9.0.59", controller.state.value.info.first { it.label == "Camera Software" }.value)
        assertEquals("v1.3.59", controller.state.value.firmware)
        assertEquals(3, controller.state.value.rows.size)

        // A change reads the settings again and leaves what the camera said about itself
        camera.asked.clear()
        controller.choose(CameraSetting.INDICATOR_LIGHT, 0)
        advanceUntilIdle()
        assertEquals(6, controller.state.value.info.size)
        assertTrue(camera.asked.none { o.SERIAL_NUMBER.type.toLong() in it })
    }

    @Test
    fun infoLinesAreWordedFromWhatTheCameraGave() {
        val o = CameraOptions
        val utc = java.time.ZoneId.of("UTC")
        val lines = CameraInfoLines.lines(
            mapOf(
                o.FIRMWARE_REVISION to CameraValue.Text("v9.0.59"),
                o.BOX_VERSION to CameraValue.Text("v1.2.3"),
                o.BOX_BT_VERSION to CameraValue.Text("  "),
                o.ACTIVATE_TIME to CameraValue.Number(1_791_644_140_000)
            ),
            utc
        )
        assertEquals(
            listOf(
                CameraInfoLine("Camera Software", "v9.0.59"),
                CameraInfoLine("Action Pod Firmware", "v1.2.3"),
                CameraInfoLine("Activated", "10 Oct 2026")
            ),
            lines
        )
        // Never activated, and nothing given
        assertTrue(CameraInfoLines.lines(mapOf(o.ACTIVATE_TIME to CameraValue.Number(0)), utc).isEmpty())
        assertTrue(CameraInfoLines.lines(emptyMap(), utc).isEmpty())
    }

    @Test
    fun everyChoiceIsOneTheCameraWasSeenToKeep() {
        fun values(setting: CameraSetting) = setting.choices.map { it.value }.toSet()
        assertEquals(setOf(0L, 1L, 2L), values(CameraSetting.ANTI_FLICKER))
        assertEquals(setOf(0L, 180L, 300L), values(CameraSetting.AUTO_POWER_OFF))
        assertEquals(setOf(0L, 1L), values(CameraSetting.INDICATOR_LIGHT))
    }
}
