package com.open360.core.control

import com.open360.core.socket.CameraSocketClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * Drives the Settings tab's Camera section against a real GO 3S over its Wi-Fi, from a PC
 * joined to the camera's network: reads the page, sets every choice of every line and puts the
 * first value back. Skipped unless OPEN360_LIVE_CAMERA is 1.
 */
class CameraSettingsPageLiveTest {

    private suspend fun CameraSettingsPageController.settled(): CameraSettingsPageState =
        withTimeout(20_000) { state.first { !it.loading && it.busy == null } }

    @Test
    fun readsThePageAndSetsEveryChoice() = runBlocking<Unit> {
        Assume.assumeTrue(System.getenv("OPEN360_LIVE_CAMERA") == "1")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val socket = CameraSocketClient("192.168.42.1", 6666)
        try {
            socket.connect(scope)
            val client = CameraSettingsClient { TransportCommandChannel(socket) }
            val controller = CameraSettingsPageController(client, scope)
            val specs = listOf(CameraOptions.FLICKER, CameraOptions.AUTO_SHUTDOWN_TIME, CameraOptions.LED_SWITCH)
            val before = checkNotNull(client.readOptions(specs))

            try {
                controller.load()
                val page = controller.settled()
                assertFalse("the page was not read", page.failed)
                println(page.rows.joinToString { "${it.setting.title} = ${it.value}" + if (it.selected < 0) " (not offered)" else "" })
                assertEquals(CameraSetting.entries, page.rows.map { it.setting })
                // The serial number is the owner's, so only its length is printed
                println(page.info.joinToString { if (it.label == "Serial Number") "Serial Number = (${it.value.length} characters)" else "${it.label} = ${it.value}" })
                assertTrue(page.info.map { it.label }.containsAll(listOf("Model", "Serial Number", "Firmware", "Bluetooth Firmware")))

                for (setting in CameraSetting.entries) {
                    val start = page.rows.first { it.setting == setting }
                    check(start.selected >= 0) { "${setting.title} holds ${start.value}, which the page cannot put back" }
                    val order = start.choices.indices.filter { it != start.selected } + start.selected
                    for (index in order) {
                        controller.choose(setting, index)
                        val after = controller.settled()
                        val now = after.rows.first { it.setting == setting }
                        println("   ${setting.title} -> ${start.choices[index]}: camera reports ${now.value}" + (after.notice?.let { " [$it]" } ?: ""))
                        assertNull(after.notice)
                        assertEquals(start.choices[index], now.value)
                    }
                }
            } finally {
                controller.close()
                var differences = 0
                val after = client.readOptions(specs)
                for ((spec, value) in before) {
                    if (after?.get(spec) != value) {
                        differences++
                        println("${spec.name}: was $value, now ${after?.get(spec)}; put back: " + client.writeOption(spec, value))
                    }
                }
                println("differences from the start: $differences")
                assertEquals("the camera's settings differ from the start", 0, differences)
            }
        } finally {
            socket.disconnect()
            scope.cancel()
        }
    }
}
