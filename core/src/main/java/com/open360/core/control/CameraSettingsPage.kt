package com.open360.core.control

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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

/**
 * The page as it stands. [rows] is what the camera last reported; [loading] is true until the
 * first report is in; [failed] when that read got no answer; [busy] names the line whose change
 * is on its way; [notice] is one line about the last change that did not go as asked.
 */
data class CameraSettingsPageState(
    val rows: List<CameraSettingRow> = emptyList(),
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
            val read = client.readOptions(specs)
            _state.update {
                if (read == null) it.copy(loading = false, failed = true)
                else it.copy(loading = false, rows = CameraSettingRows.rows(read))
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
