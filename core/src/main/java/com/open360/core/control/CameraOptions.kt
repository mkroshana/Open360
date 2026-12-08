package com.open360.core.control

/**
 * The camera's settings ("options"), read with GET_OPTIONS (command 8) and written with
 * SET_OPTIONS (command 7). These are the 97 option types a GO 3S on firmware v9.0.59 answered
 * when each type from 1 to 194 was asked for (2026-12-08); the names are the published fields'.
 * Answering a read does not mean the camera takes a write.
 */
object CameraOptions {
    // Filled by spec() in the order the constants are declared, so it comes first
    private val registry = ArrayList<ParameterSpec>()

    private fun spec(type: Int, name: String, kind: ValueKind): ParameterSpec =
        ParameterSpec(type, name, kind).also { registry.add(it) }

    val VIDEO_RESOLUTION = spec(1, "video_resolution", ValueKind.ENUM)
    val PHOTO_SIZE = spec(2, "photo_size", ValueKind.ENUM)
    val VIDEO_BITRATE = spec(3, "video_bitrate", ValueKind.UINT)
    val AUDIO_BITRATE = spec(4, "audio_bitrate", ValueKind.UINT)
    val AUDIO_SAMPLERATE = spec(5, "audio_samplerate", ValueKind.UINT)
    val ORIGIN_OFFSET = spec(6, "origin_offset", ValueKind.TEXT)
    val CAPTURE_TIME_LIMIT = spec(7, "capture_time_limit", ValueKind.UINT)
    val GPS_TIMEOUT = spec(8, "gps_timeout", ValueKind.UINT)
    // Seconds of recording left, or photos left while in Photo mode
    val REMAINING_CAPTURE_TIME = spec(9, "remaining_capture_time", ValueKind.UINT)
    val REMAINING_PICTURES = spec(10, "remaining_pictures", ValueKind.UINT)
    val BATTERY_INFO = spec(11, "battery_info", ValueKind.MESSAGE)
    // Read in whole seconds of local time; a set takes UTC seconds with 13 and 175 beside it
    val LOCAL_TIME = spec(12, "local_time", ValueKind.UINT)
    val TIME_ZONE_SECONDS_FROM_GMT = spec(13, "time_zone_seconds_from_GMT", ValueKind.INT)
    val MUTE = spec(14, "mute", ValueKind.BOOL)
    val SERIAL_NUMBER = spec(15, "serial_number", ValueKind.TEXT)
    val UUID = spec(16, "UUID", ValueKind.TEXT)
    val PRESS_OPTIONS = spec(17, "pressOptions", ValueKind.MESSAGE)
    val ACTIVATE_TIME = spec(19, "activate_time", ValueKind.UINT)
    val STORAGE_STATE = spec(20, "storage_state", ValueKind.MESSAGE)
    val LENS_INDEX = spec(21, "lens_index", ValueKind.UINT)
    val MEDIA_OFFSET = spec(22, "media_offset", ValueKind.TEXT)
    val SELF_TIMER = spec(23, "self_timer", ValueKind.UINT)
    val GYRO_SAMPLE_RATE = spec(24, "gyro_sample_rate", ValueKind.UINT)
    val ACC_RANGE = spec(25, "acc_range", ValueKind.ENUM)
    val GYRO_RANGE = spec(26, "gyro_range", ValueKind.ENUM)
    val GAMMA_MODE = spec(28, "gamma_mode", ValueKind.ENUM)
    val MEDIA_TIME = spec(29, "media_time", ValueKind.INT)
    val FIRMWARE_REVISION = spec(30, "firmwareRevision", ValueKind.TEXT)
    val SYS_ADOPTION = spec(31, "sys_adoption", ValueKind.ENUM)
    val GYRO_FILTER_CONFIG = spec(33, "gyro_filter_config", ValueKind.MESSAGE)
    val MCTF_ENABLE = spec(34, "mctf_enable", ValueKind.BOOL)
    val SPORT_MODE_ENABLE = spec(35, "sport_mode_enable", ValueKind.BOOL)
    // Holds the camera's Wi-Fi name and password
    val WIFI_INFO = spec(36, "wifi_info", ValueKind.MESSAGE)
    val WIFI_CHANNEL_LIST = spec(37, "wifi_channel_list", ValueKind.MESSAGE)
    val CALIBRATION_OFFSET = spec(39, "calibration_offset", ValueKind.TEXT)
    val PHOTO_SUB_MODE = spec(40, "photo_sub_mode", ValueKind.ENUM)
    val VIDEO_SUB_MODE = spec(41, "video_sub_mode", ValueKind.ENUM)
    val SECOND_STREAM_RES = spec(42, "second_stream_res", ValueKind.ENUM)
    val WIFI_STATUS = spec(43, "wifi_status", ValueKind.ENUM)
    val CAMERA_TYPE = spec(48, "camera_type", ValueKind.TEXT)
    val BT_REMOTE_VERSION = spec(49, "bt_remote_version", ValueKind.TEXT)
    val BT_REMOTE_TYPE = spec(50, "bt_remote_type", ValueKind.ENUM)
    val QUICK_CAPTURE_ENABLE = spec(55, "quick_capture_enable", ValueKind.BOOL)
    val BT_MAC_ADDR = spec(56, "bt_mac_addr", ValueKind.TEXT)
    val SENSOR0_SERIAL_VR360 = spec(58, "sensor0_serial_vr360", ValueKind.TEXT)
    val SENSOR1_SERIAL_VR360 = spec(59, "sensor1_serial_vr360", ValueKind.TEXT)
    val SENSOR_SERIAL_VR180 = spec(60, "sensor_serial_vr180", ValueKind.TEXT)
    val MOBVOI_LICENSE = spec(61, "mobvoi_license", ValueKind.TEXT)
    val MOBVOI_PUBLIC_KEY = spec(62, "mobvoi_public_key", ValueKind.TEXT)
    val GYRO_INFO = spec(63, "gyro_info", ValueKind.MESSAGE)
    val SENSOR_ID = spec(64, "sensor_id", ValueKind.TEXT)
    val ENABLE_INTERNAL_FLOWSTATE = spec(65, "enableInternalFlowstate", ValueKind.BOOL)
    val VIDEO_ENCODE_TYPE = spec(66, "video_encode_type", ValueKind.ENUM)
    val SENSOR = spec(67, "sensor", ValueKind.MESSAGE)
    val IS_SELFIE = spec(68, "is_selfie", ValueKind.BOOL)
    val ROLLING_SHUTTER_TIME = spec(69, "rolling_shutter_time", ValueKind.DOUBLE)
    val GYRO_TIMESTAMP = spec(70, "gyro_timestamp", ValueKind.DOUBLE)
    val VIDEO_FOV = spec(71, "video_fov", ValueKind.ENUM)
    val STILL_FOV = spec(72, "still_fov", ValueKind.ENUM)
    val GYRO_POLYFIT_STATE = spec(73, "Gyro_Polyfit_State", ValueKind.BOOL)
    val GYRO_CALIBRATE_STATE = spec(74, "Gyro_Calibrate_State", ValueKind.BOOL)
    val MOBVOI_LICENSE_VERITY_STATE = spec(75, "mobvoi_license_verity_state", ValueKind.BOOL)
    // Anti-flicker: 0 auto, 1 60 Hz, 2 50 Hz (each set and read back on a GO 3S)
    val FLICKER = spec(76, "flicker", ValueKind.ENUM)
    val TEMP_VALUE = spec(77, "temp_value", ValueKind.INT)
    val ORIGIN_OFFSET_V2 = spec(78, "origin_offset_v2", ValueKind.TEXT)
    val ORIGIN_OFFSET_V3 = spec(79, "origin_offset_v3", ValueKind.TEXT)
    val MEDIA_OFFSET_V2 = spec(80, "media_offset_v2", ValueKind.TEXT)
    val MEDIA_OFFSET_V3 = spec(81, "media_offset_v3", ValueKind.TEXT)
    // The Action Pod: connected, battery, on or off, USB and Bluetooth state
    val CHARGEBOX_CONNECTED_STATUS = spec(85, "ChargeboxConnectedStatus", ValueKind.MESSAGE)
    val CAMERA_LANGUAGE = spec(88, "camera_language", ValueKind.ENUM)
    val BLE_VERSION = spec(89, "ble_version", ValueKind.TEXT)
    val CAMERA_POSTURE = spec(93, "camera_posture", ValueKind.ENUM)
    val UDISK_MODE = spec(95, "udisk_mode", ValueKind.ENUM)
    val HW_VERSION = spec(96, "HW_Version", ValueKind.UINT)
    val VOICE_CTRL_LANGUAGE = spec(105, "voice_ctrl_language", ValueKind.ENUM)
    val VOICE_CTRL_ENABLE = spec(106, "voice_ctrl_enable", ValueKind.BOOL)
    // 0 Video, 1 Photo; setting it changes nothing on a GO 3S (use 40 and 41)
    val MAIN_MODE = spec(107, "main_mode", ValueKind.ENUM)
    val AUDIO_RECODER_ENABLE = spec(108, "audio_recoder_enable", ValueKind.ENUM)
    val AUDIO_WNR_TYPE = spec(109, "audio_wnr_type", ValueKind.ENUM)
    val OTA_PKG_VERSION = spec(110, "ota_pkg_version", ValueKind.TEXT)
    // Seconds; 180, 300 and 0 were set and read back on a GO 3S
    val AUTO_SHUTDOWN_TIME = spec(111, "auto_shutdown_time", ValueKind.UINT)
    val APP_LIVEVIEW_STATUS = spec(112, "app_liveview_status", ValueKind.BOOL)
    val CAMERA_BITRATE_TYPE = spec(113, "camera_bitrate_type", ValueKind.ENUM)
    val BOX_OTA_PKG_VERSION = spec(114, "box_ota_pkg_version", ValueKind.TEXT)
    val BOX_BT_VERSION = spec(115, "box_bt_version", ValueKind.TEXT)
    val BOX_VERSION = spec(116, "box_version", ValueKind.TEXT)
    val GO3_VERSION = spec(117, "go3_version", ValueKind.TEXT)
    val WIFI_WORKING_STATUS = spec(118, "wifi_working_status", ValueKind.BOOL)
    val FOLLOW_OPTIONS = spec(119, "followOptions", ValueKind.MESSAGE)
    // Indicator light, 0 or 1
    val LED_SWITCH = spec(120, "led_switch", ValueKind.UINT)
    // Prompt sound; a set of 1 was read back as 2
    val BEEP_SWITCH = spec(121, "beep_switch", ValueKind.UINT)
    val CAMERA_POSTURE_WHEN_CAPTURE_START = spec(122, "camera_posture_when_capture_start", ValueKind.ENUM)
    val CHARGEBOX_CONNECTED_STATUS_WHEN_CAPTURE_START =
        spec(123, "chargebox_connected_status_when_capture_start", ValueKind.MESSAGE)
    val VERTICAL_FLIP_ENABLE = spec(125, "vertical_flip_enable", ValueKind.BOOL)
    val GYRO_BIAS = spec(126, "gyro_bias", ValueKind.MESSAGE)
    val BUTTON_AUTO_FOLLOW = spec(127, "button_auto_follow", ValueKind.BOOL)
    val ASSISTIVE_GRID_ENABLE = spec(128, "assistive_grid_enable", ValueKind.BOOL)

    val all: List<ParameterSpec> = registry.toList()

    private val byTypeMap = all.associateBy { it.type }

    fun byType(type: Int): ParameterSpec? = byTypeMap[type]
}
