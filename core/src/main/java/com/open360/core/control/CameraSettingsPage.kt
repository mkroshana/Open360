package com.open360.core.control

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The settings of the camera itself, the same in every capture mode, that the settings page can
 * change. Each holds only values a GO 3S was seen to keep when set and read back (firmware
 * v9.0.59, 2026-12-08): anti-flicker 0, 1 and 2; auto power off 0, 180 and 300 s; indicator
 * light 0 and 1.
 */
enum class CameraSetting(val title: String, internal val spec: ParameterSpec, internal val choices: List<MenuChoice>) {
    ANTI_FLICKER(
        "Anti-Flicker",
        CameraOptions.FLICKER,
        listOf(MenuChoice("Auto", 0), MenuChoice("50 Hz", 2), MenuChoice("60 Hz", 1))
    ),
    AUTO_POWER_OFF(
        "Auto Power Off",
        CameraOptions.AUTO_SHUTDOWN_TIME,
        listOf(MenuChoice("Never", 0), MenuChoice("3 min", 180), MenuChoice("5 min", 300))
    ),
    INDICATOR_LIGHT(
        "Indicator Light",
        CameraOptions.LED_SWITCH,
        listOf(MenuChoice("Off", 0), MenuChoice("On", 1))
    )
}

/**
 * One line of the page: what the camera has now, worded, and the choices offered. [selected] is
 * the choice the camera's value matches, or -1 when it has a value the page does not offer.
 */
data class CameraSettingRow(
    val setting: CameraSetting,
    val value: String,
    val choices: List<String>,
    val selected: Int
)

/** A fact about the camera, in the camera's own words. */
data class CameraInfoLine(val label: String, val value: String)

/**
 * The page as it stands. [rows] is what the camera last reported and [info] what it says about
 * itself; [loading] is true until the first report is in; [failed] when that read got no
 * answer; [busy] names the line whose change is on its way; [notice] is one line about the last
 * change that did not go as asked.
 */
data class CameraSettingsPageState(
    val rows: List<CameraSettingRow> = emptyList(),
    val info: List<CameraInfoLine> = emptyList(),
    // The camera's firmware version as Insta360 numbers firmware, null when it gave none
    val firmware: String? = null,
    val loading: Boolean = false,
    val failed: Boolean = false,
    val busy: CameraSetting? = null,
    val notice: String? = null
)

/** Turns what the camera reports into the page's lines. Nothing here talks to the camera. */
object CameraSettingRows {

    /** A setting the camera did not report is left out. */
    fun rows(values: Map<ParameterSpec, CameraValue>): List<CameraSettingRow> =
        CameraSetting.entries.mapNotNull { setting ->
            val value = (values[setting.spec] as? CameraValue.Number)?.value ?: return@mapNotNull null
            val selected = setting.choices.indexOfFirst { it.value == value }
            CameraSettingRow(
                setting = setting,
                value = setting.choices.getOrNull(selected)?.label ?: other(setting, value),
                choices = setting.choices.map { it.label },
                selected = selected
            )
        }

    // A value set elsewhere that the page does not offer, worded where its unit is known
    private fun other(setting: CameraSetting, value: Long): String = when (setting) {
        CameraSetting.AUTO_POWER_OFF -> if (value % 60 == 0L) "${value / 60} min" else "$value s"
        else -> "Other"
    }
}

/**
 * What the camera says about itself. A GO 3S (firmware v9.0.59) gave its model, serial number,
 * firmware (v9.0.59), the version of its update package (v1.3.59), its Bluetooth chip's version
 * and when it was activated. The three Action Pod versions came back empty with the camera out
 * of its pod, and have not been read with it in.
 */
object CameraInfoLines {

    val specs: List<ParameterSpec> = listOf(
        CameraOptions.CAMERA_TYPE,
        CameraOptions.SERIAL_NUMBER,
        CameraOptions.FIRMWARE_REVISION,
        CameraOptions.OTA_PKG_VERSION,
        CameraOptions.BLE_VERSION,
        CameraOptions.BOX_VERSION,
        CameraOptions.BOX_OTA_PKG_VERSION,
        CameraOptions.BOX_BT_VERSION,
        CameraOptions.ACTIVATE_TIME
    )

    private val day = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)

    /**
     * The firmware version as Insta360 numbers its releases, which the camera gives as its
     * update package's (v1.3.59 on a GO 3S whose own software says v9.0.59: Insta360 lists
     * firmware 1.3.59 as holding camera v9.0.59). Null when the camera gave none.
     */
    fun firmware(values: Map<ParameterSpec, CameraValue>): String? =
        (values[CameraOptions.OTA_PKG_VERSION] as? CameraValue.Text)?.value?.trim()?.takeIf { it.isNotEmpty() }

    /** A fact the camera left out or left empty has no line. [zone] is where the date is read. */
    fun lines(values: Map<ParameterSpec, CameraValue>, zone: ZoneId = ZoneId.systemDefault()): List<CameraInfoLine> {
        fun text(spec: ParameterSpec): String? = (values[spec] as? CameraValue.Text)?.value?.trim()?.takeIf { it.isNotEmpty() }
        return buildList {
            fun add(label: String, value: String?) {
                if (value != null) add(CameraInfoLine(label, value))
            }
            add("Model", text(CameraOptions.CAMERA_TYPE))
            add("Serial Number", text(CameraOptions.SERIAL_NUMBER))
            add("Firmware", firmware(values))
            add("Camera Software", text(CameraOptions.FIRMWARE_REVISION))
            add("Bluetooth Firmware", text(CameraOptions.BLE_VERSION))
            add("Action Pod Firmware", text(CameraOptions.BOX_VERSION))
            add("Action Pod Update Package", text(CameraOptions.BOX_OTA_PKG_VERSION))
            add("Action Pod Bluetooth Firmware", text(CameraOptions.BOX_BT_VERSION))
            // Milliseconds since 1970; 0 on a camera never activated
            val activated = (values[CameraOptions.ACTIVATE_TIME] as? CameraValue.Number)?.value
            if (activated != null && activated > 0) {
                add("Activated", day.format(Instant.ofEpochMilli(activated).atZone(zone)))
            }
        }
    }
}

/**
 * Reads the camera's own settings and changes them one at a time, showing after each change
 * what the camera then reports, as [ShootingSettingsController] does for a mode's settings.
 */
class CameraSettingsPageController(
    private val client: CameraSettingsClient,
    private val scope: CoroutineScope
) {
    private val _state = MutableStateFlow(CameraSettingsPageState())
    val state: StateFlow<CameraSettingsPageState> = _state.asStateFlow()

    private val specs = CameraSetting.entries.map { it.spec }
    private var job: Job? = null

    /** Reads the settings from the camera. Replaces whatever was shown. */
    fun load() {
        job?.cancel()
        _state.value = CameraSettingsPageState(loading = true)
        job = scope.launch {
            val read = client.readOptions(specs + CameraInfoLines.specs)
            _state.update {
                if (read == null) it.copy(loading = false, failed = true)
                else it.copy(
                    loading = false,
                    rows = CameraSettingRows.rows(read),
                    info = CameraInfoLines.lines(read),
                    firmware = CameraInfoLines.firmware(read)
                )
            }
        }
    }

    /** Sets choice [index] of [setting]'s line. Ignored while another change is on its way. */
    fun choose(setting: CameraSetting, index: Int) {
        val current = _state.value
        if (current.loading || current.failed || current.busy != null) return
        val row = current.rows.firstOrNull { it.setting == setting } ?: return
        if (index == row.selected) return
        val choice = setting.choices.getOrNull(index) ?: return

        _state.update { it.copy(busy = setting, notice = null) }
        job = scope.launch {
            val outcome = client.writeOption(setting.spec, CameraValue.Number(choice.value))
            val read = client.readOptions(specs)
            val rows = if (read != null) CameraSettingRows.rows(read) else _state.value.rows
            val now = rows.firstOrNull { it.setting == setting }
            val notice = when (outcome) {
                is WriteOutcome.Kept -> if (read == null) NO_ANSWER else null
                is WriteOutcome.Changed ->
                    if (now != null) "The camera kept ${setting.title} at ${now.value}." else "The camera did not take that."
                is WriteOutcome.Refused -> "The camera refused the change."
                WriteOutcome.Unconfirmed -> "Sent, but the camera did not confirm it."
                WriteOutcome.NoAnswer -> NO_ANSWER
                WriteOutcome.Invalid -> "That value cannot be sent."
            }
            _state.update { it.copy(rows = rows, busy = null, notice = notice) }
        }
    }

    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }

    /** Forgets what was shown, as when the page is left or the camera goes. */
    fun close() {
        job?.cancel()
        job = null
        _state.value = CameraSettingsPageState()
    }

    private companion object {
        const val NO_ANSWER = "The camera did not answer."
    }
}
