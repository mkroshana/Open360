package com.open360.core.control

import com.open360.core.ble.CameraMode

/**
 * The camera's shooting parameters ("photography options"), kept per function mode, read with
 * GET_PHOTOGRAPHY_OPTIONS (command 10) and written with SET_PHOTOGRAPHY_OPTIONS (command 9). These
 * are the 37 types a GO 3S on firmware v9.0.59 answered when all 113 were asked for in each of its
 * ten modes (2026-12-08); the names are the published fields'. A set is answered 200 whatever the
 * value, and the camera then keeps another value for a field of view, colour profile or
 * resolution it does not offer, so a write is only known by reading it back.
 */
object ShootingParameters {
    // Filled by spec() in the order the constants are declared, so it comes first
    private val registry = ArrayList<ParameterSpec>()

    private fun spec(type: Int, name: String, kind: ValueKind, unbounded: Boolean = false): ParameterSpec =
        ParameterSpec(type, name, kind, unbounded).also { registry.add(it) }

    val CHANNEL = spec(1, "channel", ValueKind.UINT)
    val BRIGHTNESS = spec(2, "brightness", ValueKind.SINT)
    val CONTRAST = spec(3, "contrast", ValueKind.UINT)
    val SATURATION = spec(4, "saturation", ValueKind.UINT)
    val HUE = spec(5, "hue", ValueKind.SINT)
    val SHARPNESS = spec(6, "sharpness", ValueKind.UINT)
    val EXPOSURE_BIAS = spec(7, "exposure_bias", ValueKind.SINT)
    val METER_MODE = spec(11, "meter_mode", ValueKind.ENUM)
    val WHITE_BALANCE = spec(13, "white_balance", ValueKind.ENUM)
    val FLICKER = spec(14, "flicker", ValueKind.ENUM)
    // The colour profile; 37 of the 45 defined were kept in every mode
    val GAMMA_MODE = spec(18, "gamma_mode", ValueKind.ENUM)
    // ExposureOptions, read and written with ExposureSetting
    val STILL_EXPOSURE = spec(20, "still_exposure", ValueKind.MESSAGE)
    val VIDEO_EXPOSURE = spec(21, "video_exposure", ValueKind.MESSAGE)
    val PREVIEW_SPORT_MODE_ENABLE = spec(23, "preview_sport_mode_enable", ValueKind.BOOL)
    val VIDEO_ISO_TOP_LIMIT = spec(24, "video_iso_top_limit", ValueKind.UINT)
    val RAW_CAPTURE_TYPE = spec(25, "raw_capture_type", ValueKind.ENUM)
    // Seconds
    val PHOTOGRAPHY_SELF_TIMER = spec(26, "photography_self_timer", ValueKind.UINT)
    val AEB_CAPTURE_NUM = spec(27, "aeb_capture_num", ValueKind.UINT)
    val PREVIEW_SPORT_LEVEL = spec(28, "preview_sport_level", ValueKind.ENUM)
    // Seconds, the loop length in Loop Recording
    val RECORD_DURATION = spec(29, "record_duration", ValueKind.UINT)
    val PHOTO_SIZE_ID = spec(30, "photo_size_id", ValueKind.ENUM)
    // VideoResolution; the camera keeps another one when it does not offer the one sent
    val RECORD_RESOLUTION = spec(31, "record_resolution", ValueKind.ENUM)
    val VIDEO_BITRATE = spec(32, "video_bitrate", ValueKind.UINT)
    // FovType; LINEAR (1) is kept as DEWARP (13)
    val FOV_TYPE = spec(33, "fov_type", ValueKind.ENUM)
    val FLOWSTATE_BASE_ENABLE = spec(34, "flowstate_base_enable", ValueKind.BOOL)
    // A repeated message, answered only in Video, TimeShift, Timelapse, FreeFrame and Slow
    // Motion. Its reply has no size limit: 427 bytes with 36 others, which stopped a Bluetooth
    // link, so it is never asked for on a link that limits replies.
    val RES_REC_LIMIT = spec(36, "res_rec_limit", ValueKind.MESSAGE, unbounded = true)
    val WHITE_BALANCE_VALUE = spec(39, "white_balance_value", ValueKind.UINT)
    val REMAINING_TIME = spec(41, "remaining_time", ValueKind.UINT)
    val DARK_EIS_ENABLE = spec(42, "dark_eis_enable", ValueKind.BOOL)
    val FLOW_STATE_LEVEL = spec(43, "flow_state_level", ValueKind.ENUM)
    val METERING_ENABLE = spec(46, "metering_enable", ValueKind.BOOL)
    val PRESET_MODE = spec(48, "preset_mode", ValueKind.ENUM)
    val PRESET_SUB_MODE = spec(49, "preset_sub_mode", ValueKind.ENUM)
    val PRESET_NAME = spec(50, "preset_name", ValueKind.TEXT)
    // 1.0 is 1x
    val ZOOM_SCALE = spec(53, "zoom_scale", ValueKind.DOUBLE)
    val FLOWSTATE_HORIZON_ENABLE = spec(70, "flowstate_horizon_enable", ValueKind.ENUM)
    val FACE_OPTIMIZE_MODE = spec(83, "FACE_OPTIMIZE_MODE", ValueKind.BOOL)

    val all: List<ParameterSpec> = registry.toList()

    private val byTypeMap = all.associateBy { it.type }

    fun byType(type: Int): ParameterSpec? = byTypeMap[type]

    /**
     * The function mode that holds [mode]'s shooting parameters on a GO 3S. Slow Motion is 4: it
     * read 1920x1080 at 200 there, and a clip recorded then matched. Mode 21, which the published
     * list names slow motion, holds a copy of Video's values on this camera.
     */
    fun functionMode(mode: CameraMode): Int = when (mode) {
        CameraMode.VIDEO -> 7
        CameraMode.FREEFRAME_PRO -> 16
        CameraMode.TIMESHIFT -> 12
        CameraMode.TIMELAPSE -> 2
        CameraMode.SLOW_MOTION -> 4
        CameraMode.LOOP_RECORDING -> 17
        CameraMode.PHOTO -> 6
        CameraMode.HDR_PHOTO -> 8
        CameraMode.INTERVAL_PHOTO -> 3
        CameraMode.STARLAPSE -> 18
    }
}
