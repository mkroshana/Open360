package com.open360.core.control

import com.open360.core.ble.CameraMode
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
import org.junit.Assume
import org.junit.Test

/**
 * Drives the shooting sheet's controller against a real GO 3S over its Wi-Fi, from a PC joined
 * to the camera's network: reads all ten modes, then makes each kind of change the sheet offers
 * and puts it back. Skipped unless OPEN360_LIVE_CAMERA is 1. Nothing is recorded. At the end
 * every mode's parameters and both intervals are compared with a copy read at the start, and
 * anything that differs is written back.
 */
class ShootingSettingsLiveTest {

    private suspend fun ShootingSettingsController.settled(): ShootingSettingsState =
        withTimeout(20_000) { state.first { !it.loading && it.busy == null } }

    private suspend fun ShootingSettingsController.show(mode: CameraMode): ShootingSettingsState {
        open(mode, Go3sShootingMenu.of(mode))
        val shown = settled()
        assertFalse("$mode was not read", shown.failed)
        println("$mode: " + shown.rows.joinToString { "${it.setting.title} = ${it.value}" + if (it.selected < 0) " (not offered)" else "" })
        return shown
    }

    /** Chooses [label] on [setting]'s line and checks the camera now reports it, with no notice. */
    private suspend fun ShootingSettingsController.set(setting: ShootingSetting, label: String) {
        val row = state.value.rows.first { it.setting == setting }
        val index = row.choices.indexOf(label)
        check(index >= 0) { "${setting.title} has no $label among ${row.choices}" }
        if (index == row.selected) {
            println("   ${setting.title} is already $label")
            return
        }
        choose(setting, index)
        val after = settled()
        val now = after.rows.firstOrNull { it.setting == setting }
        println("   ${setting.title} -> $label: camera reports ${now?.value}" + (after.notice?.let { " [$it]" } ?: ""))
        assertNull("${setting.title} -> $label", after.notice)
        assertEquals("${setting.title} -> $label", label, now?.value)
    }

    /** Sets [label], then puts back what the line read before. */
    private suspend fun ShootingSettingsController.setAndPutBack(setting: ShootingSetting, label: String) {
        val before = state.value.rows.first { it.setting == setting }
        check(before.selected >= 0) { "${setting.title} holds ${before.value}, which the sheet cannot put back" }
        set(setting, label)
        set(setting, before.value)
    }

    @Test
    fun readsEveryModeAndChangesEachKindOfSetting() = runBlocking<Unit> {
        Assume.assumeTrue(System.getenv("OPEN360_LIVE_CAMERA") == "1")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val socket = CameraSocketClient("192.168.42.1", 6666)
        try {
            socket.connect(scope)
            val client = CameraSettingsClient { TransportCommandChannel(socket) }
            val controller = ShootingSettingsController(client, scope)
            val all = ShootingParameters.all.filterNot { it.unbounded || it == ShootingParameters.REMAINING_TIME }
            val modes = CameraMode.entries.associateWith { ShootingParameters.functionMode(it) }
            val before = modes.mapValues { (_, functionMode) -> checkNotNull(client.readShootingParameters(functionMode, all)) }
            val intervalsBefore = listOf(1, 2).associateWith { checkNotNull(client.readTimelapseInterval(it)) }

            try {
                // (a) Every mode reads, and what it reads is worded
                for (mode in CameraMode.entries) controller.show(mode)

                // (b) Video: one change of each kind, each put back
                val video = controller.show(CameraMode.VIDEO)
                controller.setAndPutBack(ShootingSetting.FIELD_OF_VIEW, "Narrow")
                controller.setAndPutBack(ShootingSetting.FILTER, "Vivid")
                controller.setAndPutBack(ShootingSetting.STABILIZATION, "High")
                controller.setAndPutBack(ShootingSetting.DURATION, "1 min")
                controller.setAndPutBack(ShootingSetting.EV, "+1.0")
                controller.setAndPutBack(ShootingSetting.WHITE_BALANCE, "5000K")
                // Resolution keeps the frame rate; a rate is then chosen at the new size
                val size = video.rows.first { it.setting == ShootingSetting.RESOLUTION }.value
                val rate = video.rows.first { it.setting == ShootingSetting.FRAME_RATE }.value
                controller.set(ShootingSetting.RESOLUTION, if (size == "1080P") "2.7K" else "1080P")
                assertEquals(rate, controller.state.value.rows.first { it.setting == ShootingSetting.FRAME_RATE }.value)
                controller.set(ShootingSetting.FRAME_RATE, if (rate == "25 fps") "30 fps" else "25 fps")
                controller.set(ShootingSetting.RESOLUTION, size)
                controller.set(ShootingSetting.FRAME_RATE, rate)
                // Manual exposure and back; the full comparison below catches what Auto leaves behind
                controller.set(ShootingSetting.EXPOSURE, "Manual")
                val iso = controller.state.value.rows.first { it.setting == ShootingSetting.ISO }.value
                val shutter = controller.state.value.rows.first { it.setting == ShootingSetting.SHUTTER }.value
                println("   Manual starts at ISO $iso, $shutter")
                controller.set(ShootingSetting.ISO, if (iso == "800") "400" else "800")
                controller.set(ShootingSetting.SHUTTER, if (shutter == "1/120") "1/100" else "1/120")
                controller.set(ShootingSetting.ISO, iso)
                controller.set(ShootingSetting.SHUTTER, shutter)
                controller.set(ShootingSetting.EXPOSURE, "Auto")

                // (c) Photo: ratio and format
                controller.show(CameraMode.PHOTO)
                controller.setAndPutBack(ShootingSetting.PHOTO_RATIO, "16:9")
                val format = controller.state.value.rows.first { it.setting == ShootingSetting.PHOTO_FORMAT }.value
                controller.setAndPutBack(ShootingSetting.PHOTO_FORMAT, if (format == "JPG") "JPG + DNG" else "JPG")

                // (d) The intervals
                controller.show(CameraMode.TIMELAPSE)
                controller.setAndPutBack(ShootingSetting.INTERVAL, "2 s")
                controller.show(CameraMode.INTERVAL_PHOTO)
                controller.setAndPutBack(ShootingSetting.INTERVAL, "10 s")
            } finally {
                controller.close()
                // Whatever a failure above left changed goes back as it was read
                var differences = 0
                for ((mode, functionMode) in modes) {
                    val after = client.readShootingParameters(functionMode, all) ?: continue
                    for ((spec, value) in before.getValue(mode)) {
                        if (after[spec] != value) {
                            differences++
                            println("$mode ${spec.name}: was $value, now ${after[spec]}; put back: " +
                                client.writeShootingParameter(functionMode, spec, value))
                        }
                    }
                }
                for ((timelapseMode, interval) in intervalsBefore) {
                    val after = client.readTimelapseInterval(timelapseMode)
                    if (after != interval) {
                        differences++
                        println("interval $timelapseMode: was $interval, now $after; put back: " +
                            client.writeTimelapseInterval(timelapseMode, interval))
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
