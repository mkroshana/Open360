package com.open360.core.control

import com.open360.core.socket.CameraSocketClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * Reads and writes settings on a real camera over its Wi-Fi, from a PC joined to the camera's
 * network. Skipped unless OPEN360_LIVE_CAMERA is 1. Every write is put back.
 */
class CameraSettingsLiveTest {

    @Test
    fun readsAndWritesSettingsOnTheCamera() = runBlocking<Unit> {
        Assume.assumeTrue(System.getenv("OPEN360_LIVE_CAMERA") == "1")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val socket = CameraSocketClient("192.168.42.1", 6666)
        try {
            socket.connect(scope)
            val channel = TransportCommandChannel(socket)
            val client = CameraSettingsClient { channel }
            val videoMode = 7

            // (a) A few settings
            val o = CameraOptions
            val settings = listOf(
                o.FLICKER, o.AUTO_SHUTDOWN_TIME, o.LED_SWITCH, o.BEEP_SWITCH, o.MUTE, o.ASSISTIVE_GRID_ENABLE, o.FIRMWARE_REVISION
            )
            val read = checkNotNull(client.readOptions(settings))
            for ((spec, value) in read) println("${spec.name} = $value")
            assertEquals(settings.toSet(), read.keys)

            // (b) Every shooting parameter of Video
            val shooting = checkNotNull(client.readShootingParameters(videoMode, ShootingParameters.all))
            for ((spec, value) in shooting) println("fm $videoMode ${spec.name} = $value")

            // (c) Flicker to another value and back
            val flicker = read[o.FLICKER] as CameraValue.Number
            val otherFlicker = CameraValue.Number(if (flicker.value == 2L) 1L else 2L)
            var flickerRestored: WriteOutcome? = null
            try {
                val outcome = client.writeOption(o.FLICKER, otherFlicker)
                println("flicker -> $otherFlicker: $outcome")
                assertEquals(WriteOutcome.Kept(otherFlicker), outcome)
            } finally {
                flickerRestored = client.writeOption(o.FLICKER, flicker)
                println("flicker -> $flicker: $flickerRestored")
            }
            assertEquals(WriteOutcome.Kept(flicker), flickerRestored)

            // (d) Field of view LINEAR (1), which the camera keeps as DEWARP (13), and back
            val fov = ShootingParameters.FOV_TYPE
            val originalFov = shooting[fov] as CameraValue.Number
            var fovRestored: WriteOutcome? = null
            try {
                val outcome = client.writeShootingParameter(videoMode, fov, CameraValue.Number(1))
                println("fov_type -> 1: $outcome")
                assertEquals(WriteOutcome.Changed(CameraValue.Number(13)), outcome)
            } finally {
                fovRestored = client.writeShootingParameter(videoMode, fov, originalFov)
                println("fov_type -> $originalFov: $fovRestored")
            }
            assertEquals(WriteOutcome.Kept(originalFov), fovRestored)

            // (e) The read of (b) planned as over Bluetooth, through a channel that says so
            val replySizes = ArrayList<Int>()
            val limited = object : CameraCommandChannel {
                override val maxReplyBodyBytes: Int? = 221
                override suspend fun request(commandCode: Int, payload: ByteArray, timeoutMs: Long): CameraReply? =
                    channel.request(commandCode, payload, timeoutMs)?.also { replySizes.add(it.body.size) }
            }
            val limitedRead = checkNotNull(CameraSettingsClient { limited }.readShootingParameters(videoMode, ShootingParameters.all))
            println("Limited read: ${replySizes.size} requests, reply bodies $replySizes bytes")
            assertTrue(replySizes.size >= 2)
            assertTrue(replySizes.all { it <= 221 })
            for (spec in ShootingParameters.all.filterNot { it.unbounded }) {
                assertEquals(spec.name, shooting[spec], limitedRead[spec])
            }
            assertTrue(ShootingParameters.RES_REC_LIMIT !in limitedRead)
        } finally {
            socket.disconnect()
            scope.cancel()
        }
    }
}
