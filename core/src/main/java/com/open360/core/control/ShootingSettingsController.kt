package com.open360.core.control

import com.open360.core.ble.CameraMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The shooting sheet as it stands. [rows] is what the camera last reported; [loading] is true
 * until the first report for [mode] is in; [failed] when that read got no answer; [busy] names
 * the line whose change is on its way; [notice] is one line about the last change that did not
 * go as asked.
 */
data class ShootingSettingsState(
    val mode: CameraMode? = null,
    val rows: List<ShootingRow> = emptyList(),
    val loading: Boolean = false,
    val failed: Boolean = false,
    val busy: ShootingSetting? = null,
    val notice: String? = null
)

/**
 * Reads a mode's shooting settings from the camera and changes them one at a time. Each change
 * is followed by a fresh read of the whole mode, because one setting can move another (a photo
 * size changed the field of view in three of the photo modes), so the sheet always shows what
 * the camera reports and never what was asked for.
 */
class ShootingSettingsController(
    private val client: CameraSettingsClient,
    private val scope: CoroutineScope
) {
    private val _state = MutableStateFlow(ShootingSettingsState())
    val state: StateFlow<ShootingSettingsState> = _state.asStateFlow()

    private var menu: ShootingMenu? = null
    private var values = ShootingValues()
    private var job: Job? = null

    /** Shows [mode]'s settings with [menu], reading them from the camera. Replaces whatever was shown. */
    fun open(mode: CameraMode, menu: ShootingMenu) {
        job?.cancel()
        this.menu = menu
        values = ShootingValues()
        _state.value = ShootingSettingsState(mode = mode, loading = true)
        job = scope.launch {
            val read = read(menu)
            if (read == null) {
                _state.update { it.copy(loading = false, failed = true) }
            } else {
                values = read
                _state.update { it.copy(loading = false, rows = ShootingRows.rows(menu, read)) }
            }
        }
    }

    /** Reads the mode again, as after a failed read. */
    fun retry() {
        val mode = _state.value.mode ?: return
        val menu = menu ?: return
        if (_state.value.loading || _state.value.busy != null) return
        open(mode, menu)
    }

    /** Sets choice [index] of [setting]'s line. Ignored while another change is on its way. */
    fun choose(setting: ShootingSetting, index: Int) {
        val menu = menu ?: return
        val current = _state.value
        if (current.loading || current.failed || current.busy != null) return
        val row = current.rows.firstOrNull { it.setting == setting } ?: return
        if (index == row.selected) return
        val writes = ShootingRows.writes(menu, values, setting, index)
        if (writes.isEmpty()) return

        _state.update { it.copy(busy = setting, notice = null) }
        job = scope.launch {
            var outcome: WriteOutcome = WriteOutcome.NoAnswer
            for (write in writes) {
                outcome = when (write) {
                    is ShootingWrite.Parameter -> client.writeShootingParameter(menu.functionMode, write.spec, write.value)
                    is ShootingWrite.Interval -> client.writeTimelapseInterval(write.timelapseMode, write.intervalMs)
                }
                if (outcome !is WriteOutcome.Kept) break
            }
            val read = read(menu)
            if (read != null) values = read
            val rows = if (read != null) ShootingRows.rows(menu, read) else _state.value.rows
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

    /** Forgets what was shown, as when the sheet closes. */
    fun close() {
        job?.cancel()
        job = null
        menu = null
        values = ShootingValues()
        _state.value = ShootingSettingsState()
    }

    private suspend fun read(menu: ShootingMenu): ShootingValues? {
        val parameters = client.readShootingParameters(menu.functionMode, menu.specs) ?: return null
        val interval = menu.timelapseMode?.let { client.readTimelapseInterval(it) ?: return null }
        return ShootingValues(parameters, interval)
    }

    private companion object {
        const val NO_ANSWER = "The camera did not answer."
    }
}
