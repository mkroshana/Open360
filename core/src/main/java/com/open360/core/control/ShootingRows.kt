package com.open360.core.control

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/** What the camera reports for a mode: its shooting parameters and, where it has one, its interval. */
data class ShootingValues(
    val parameters: Map<ParameterSpec, CameraValue> = emptyMap(),
    val intervalMs: Int? = null
)

/**
 * One line of the sheet: what the camera has now, worded, and the choices offered. [selected]
 * is the choice the camera's value matches, or -1 when it has a value the menu does not offer.
 */
data class ShootingRow(
    val setting: ShootingSetting,
    val value: String,
    val choices: List<String>,
    val selected: Int
)

/** One command a choice sends. */
sealed interface ShootingWrite {
    data class Parameter(val spec: ParameterSpec, val value: CameraValue) : ShootingWrite

    data class Interval(val timelapseMode: Int, val intervalMs: Int) : ShootingWrite
}

/**
 * Turns a mode's menu and what the camera reports into the sheet's lines, and a choice on one
 * of them into the commands that make it. Nothing here talks to the camera.
 */
object ShootingRows {

    // ExposureOptions.Program
    private const val PROGRAM_AUTO = 0
    private const val PROGRAM_MANUAL = 3
    private const val PROGRAM_FULL_AUTO = 5

    private const val OTHER = "Other"

    // A manual ISO and shutter to start from when the camera names none
    private const val DEFAULT_ISO = 400
    private const val DEFAULT_PHOTO_SHUTTER = 1.0 / 100

    /**
     * The lines for [menu], in [ShootingSetting]'s order. A setting the camera did not report is
     * left out, and so is one with a single choice that the camera already has.
     */
    fun rows(menu: ShootingMenu, values: ShootingValues): List<ShootingRow> {
        val rows = ArrayList<ShootingRow>()
        fun add(row: ShootingRow?) {
            if (row != null && (row.choices.size >= 2 || row.selected < 0)) rows.add(row)
        }

        val format = currentFormat(menu, values)
        number(values, ShootingParameters.RECORD_RESOLUTION)?.let {
            if (menu.formats.isNotEmpty()) {
                val sizes = sizes(menu)
                add(ShootingRow(ShootingSetting.RESOLUTION, format?.size ?: OTHER, sizes, sizes.indexOf(format?.size)))
                if (format != null) {
                    val rates = menu.formats.filter { it.size == format.size }
                    add(ShootingRow(ShootingSetting.FRAME_RATE, fpsLabel(format.fps), rates.map { fpsLabel(it.fps) }, rates.indexOf(format)))
                }
            }
        }
        add(choiceRow(ShootingSetting.PHOTO_RATIO, menu.photoRatios, number(values, ShootingParameters.PHOTO_SIZE_ID)))
        add(choiceRow(ShootingSetting.PHOTO_FORMAT, menu.photoFormats, number(values, ShootingParameters.RAW_CAPTURE_TYPE)))
        add(choiceRow(ShootingSetting.FIELD_OF_VIEW, menu.fieldsOfView, number(values, ShootingParameters.FOV_TYPE)))
        add(choiceRow(ShootingSetting.STABILIZATION, menu.stabilization, number(values, ShootingParameters.FLOW_STATE_LEVEL)))
        add(choiceRow(ShootingSetting.FILTER, menu.filters, number(values, ShootingParameters.GAMMA_MODE)))

        values.intervalMs?.let { interval ->
            if (menu.timelapseMode != null && menu.intervalsMs.isNotEmpty()) {
                add(ShootingRow(ShootingSetting.INTERVAL, intervalLabel(interval), menu.intervalsMs.map(::intervalLabel), menu.intervalsMs.indexOf(interval)))
            }
        }
        add(choiceRow(ShootingSetting.DURATION, menu.durations, number(values, ShootingParameters.RECORD_DURATION)))

        exposure(menu, values)?.let { exposure ->
            val manual = exposure.program == PROGRAM_MANUAL
            val program = when (exposure.program) {
                PROGRAM_AUTO, PROGRAM_FULL_AUTO -> 0
                PROGRAM_MANUAL -> 1
                else -> -1
            }
            add(ShootingRow(ShootingSetting.EXPOSURE, programLabel(exposure.program), listOf("Auto", "Manual"), program))
            if (manual) {
                val shutters = shutters(menu, format)
                add(ShootingRow(
                    ShootingSetting.SHUTTER,
                    shutterLabel(exposure.shutterSeconds),
                    shutters.map(::shutterLabel),
                    shutters.indexOfFirst { sameShutter(it, exposure.shutterSeconds) }
                ))
                add(ShootingRow(ShootingSetting.ISO, exposure.iso.toString(), menu.isos.map { it.toString() }, menu.isos.indexOf(exposure.iso)))
            } else {
                // EV steers the automatic exposure, so it has nothing to do in Manual
                number(values, ShootingParameters.EXPOSURE_BIAS)?.let { tenths ->
                    if (menu.evTenths.isNotEmpty()) {
                        add(ShootingRow(ShootingSetting.EV, evLabel(tenths.toInt()), menu.evTenths.map(::evLabel), menu.evTenths.indexOf(tenths.toInt())))
                    }
                }
            }
        }

        number(values, ShootingParameters.WHITE_BALANCE_VALUE)?.let { kelvin ->
            if (menu.whiteBalanceKelvin.isNotEmpty()) {
                // With no value but a preset chosen the camera is not on auto: its picture was
                // very blue whichever preset it was
                val preset = number(values, ShootingParameters.WHITE_BALANCE) ?: 0L
                val label = if (kelvin == 0L && preset != 0L) OTHER else kelvinLabel(kelvin.toInt())
                val selected = if (kelvin == 0L && preset != 0L) -1 else menu.whiteBalanceKelvin.indexOf(kelvin.toInt())
                add(ShootingRow(ShootingSetting.WHITE_BALANCE, label, menu.whiteBalanceKelvin.map(::kelvinLabel), selected))
            }
        }
        return rows
    }

    /**
     * The commands that make choice [index] of [setting]'s line, in the order to send them.
     * Empty when the line is not shown or the index is not one of its choices.
     */
    fun writes(menu: ShootingMenu, values: ShootingValues, setting: ShootingSetting, index: Int): List<ShootingWrite> {
        val row = rows(menu, values).firstOrNull { it.setting == setting } ?: return emptyList()
        if (index !in row.choices.indices) return emptyList()
        val format = currentFormat(menu, values)
        return when (setting) {
            ShootingSetting.RESOLUTION -> {
                val size = sizes(menu)[index]
                val wanted = format?.fps ?: 30
                // The same rate at the new size, or the nearest it has
                val pick = menu.formats.filter { it.size == size }.minByOrNull { abs(it.fps - wanted) } ?: return emptyList()
                listOf(parameter(ShootingParameters.RECORD_RESOLUTION, pick.code.toLong()))
            }
            ShootingSetting.FRAME_RATE -> {
                val pick = menu.formats.filter { it.size == format?.size }.getOrNull(index) ?: return emptyList()
                listOf(parameter(ShootingParameters.RECORD_RESOLUTION, pick.code.toLong()))
            }
            ShootingSetting.PHOTO_RATIO -> listOf(parameter(ShootingParameters.PHOTO_SIZE_ID, menu.photoRatios[index].value))
            ShootingSetting.PHOTO_FORMAT -> listOf(parameter(ShootingParameters.RAW_CAPTURE_TYPE, menu.photoFormats[index].value))
            ShootingSetting.FIELD_OF_VIEW -> listOf(parameter(ShootingParameters.FOV_TYPE, menu.fieldsOfView[index].value))
            ShootingSetting.STABILIZATION -> listOf(parameter(ShootingParameters.FLOW_STATE_LEVEL, menu.stabilization[index].value))
            ShootingSetting.FILTER -> listOf(parameter(ShootingParameters.GAMMA_MODE, menu.filters[index].value))
            ShootingSetting.INTERVAL -> {
                val mode = menu.timelapseMode ?: return emptyList()
                listOf(ShootingWrite.Interval(mode, menu.intervalsMs[index]))
            }
            ShootingSetting.DURATION -> listOf(parameter(ShootingParameters.RECORD_DURATION, menu.durations[index].value))
            ShootingSetting.EXPOSURE -> {
                val spec = menu.exposure ?: return emptyList()
                val now = exposure(menu, values) ?: return emptyList()
                val next = if (index == 0) {
                    // The ISO and shutter stay in the message, so Manual finds them again
                    now.copy(program = PROGRAM_FULL_AUTO)
                } else {
                    val shutters = shutters(menu, format)
                    val shutter = if (now.shutterSeconds > 0) now.shutterSeconds else defaultShutter(menu, format)
                    ExposureSetting(
                        program = PROGRAM_MANUAL,
                        iso = if (now.iso > 0) nearest(menu.isos, now.iso) else DEFAULT_ISO,
                        shutterSeconds = nearestShutter(shutters, shutter)
                    )
                }
                listOf(ShootingWrite.Parameter(spec, next.toValue()))
            }
            ShootingSetting.SHUTTER -> {
                val spec = menu.exposure ?: return emptyList()
                val now = exposure(menu, values) ?: return emptyList()
                listOf(ShootingWrite.Parameter(spec, now.copy(shutterSeconds = shutters(menu, format)[index]).toValue()))
            }
            ShootingSetting.ISO -> {
                val spec = menu.exposure ?: return emptyList()
                val now = exposure(menu, values) ?: return emptyList()
                listOf(ShootingWrite.Parameter(spec, now.copy(iso = menu.isos[index]).toValue()))
            }
            ShootingSetting.EV -> listOf(parameter(ShootingParameters.EXPOSURE_BIAS, menu.evTenths[index].toLong()))
            ShootingSetting.WHITE_BALANCE -> {
                val kelvin = menu.whiteBalanceKelvin[index]
                val value = parameter(ShootingParameters.WHITE_BALANCE_VALUE, kelvin.toLong())
                val preset = number(values, ShootingParameters.WHITE_BALANCE) ?: 0L
                // The value alone sets the colour temperature. A preset left chosen would keep
                // the camera off auto, so it is cleared first.
                if (preset != 0L) listOf(parameter(ShootingParameters.WHITE_BALANCE, 0), value) else listOf(value)
            }
        }
    }

    private fun parameter(spec: ParameterSpec, value: Long) = ShootingWrite.Parameter(spec, CameraValue.Number(value))

    private fun number(values: ShootingValues, spec: ParameterSpec): Long? =
        (values.parameters[spec] as? CameraValue.Number)?.value

    private fun exposure(menu: ShootingMenu, values: ShootingValues): ExposureSetting? {
        val spec = menu.exposure ?: return null
        return (values.parameters[spec] as? CameraValue.Message)?.let { ExposureSetting.from(it) }
    }

    private fun currentFormat(menu: ShootingMenu, values: ShootingValues): VideoFormat? {
        val code = number(values, ShootingParameters.RECORD_RESOLUTION) ?: return null
        return menu.formats.firstOrNull { it.code.toLong() == code }
    }

    private fun sizes(menu: ShootingMenu): List<String> = menu.formats.map { it.size }.distinct()

    private fun choiceRow(setting: ShootingSetting, choices: List<MenuChoice>, value: Long?): ShootingRow? {
        if (value == null || choices.isEmpty()) return null
        val selected = choices.indexOfFirst { it.value == value || value in it.alsoShownFor }
        return ShootingRow(setting, choices.getOrNull(selected)?.label ?: OTHER, choices.map { it.label }, selected)
    }

    // A video frame cannot be exposed for longer than it lasts
    private fun shutters(menu: ShootingMenu, format: VideoFormat?): List<Double> =
        if (format == null) menu.shutters else menu.shutters.filter { it <= 1.0 / format.fps * 1.01 }

    // Half the frame's time for video, the usual starting point
    private fun defaultShutter(menu: ShootingMenu, format: VideoFormat?): Double =
        if (format != null) 1.0 / (2 * format.fps) else if (menu.formats.isNotEmpty()) 1.0 / 60 else DEFAULT_PHOTO_SHUTTER

    private fun nearest(choices: List<Int>, value: Int): Int = choices.minByOrNull { abs(it - value) } ?: value

    // Nearest in stops, which is how shutter speeds are spaced
    private fun nearestShutter(choices: List<Double>, seconds: Double): Double =
        choices.minByOrNull { abs(ln(it) - ln(seconds)) } ?: seconds

    // The camera holds 1/60 as 0.01666666753590107
    private fun sameShutter(a: Double, b: Double): Boolean = b > 0 && abs(a - b) <= b * 0.01

    private fun programLabel(program: Int): String = when (program) {
        PROGRAM_AUTO, PROGRAM_FULL_AUTO -> "Auto"
        PROGRAM_MANUAL -> "Manual"
        1 -> "ISO Priority"
        2 -> "Shutter Priority"
        else -> OTHER
    }

    internal fun fpsLabel(fps: Int): String = "$fps fps"

    internal fun shutterLabel(seconds: Double): String = when {
        seconds <= 0 -> "Auto"
        seconds < 0.95 -> "1/${(1 / seconds).roundToInt()}"
        abs(seconds - seconds.roundToInt()) < 0.05 -> "${seconds.roundToInt()} s"
        else -> "${(seconds * 10).roundToInt() / 10.0} s"
    }

    internal fun evLabel(tenths: Int): String {
        val sign = if (tenths > 0) "+" else if (tenths < 0) "-" else ""
        return "$sign${abs(tenths) / 10}.${abs(tenths) % 10}"
    }

    internal fun kelvinLabel(kelvin: Int): String = if (kelvin == 0) "Auto" else "${kelvin}K"

    internal fun intervalLabel(ms: Int): String = when {
        ms >= 60_000 && ms % 60_000 == 0 -> "${ms / 60_000} min"
        ms % 1000 == 0 -> "${ms / 1000} s"
        else -> "${ms / 1000}.${(ms % 1000) / 100} s"
    }
}
