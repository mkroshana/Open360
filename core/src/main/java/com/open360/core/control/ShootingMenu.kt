package com.open360.core.control

import com.open360.core.ble.CameraMode
import com.open360.core.model.Insta360CameraModel

/** What the shooting sheet can set, in the order it lists them. */
enum class ShootingSetting(val title: String) {
    RESOLUTION("Resolution"),
    FRAME_RATE("Frame Rate"),
    PHOTO_RATIO("Ratio"),
    PHOTO_FORMAT("Format"),
    FIELD_OF_VIEW("Field of View"),
    STABILIZATION("Stabilization"),
    FILTER("Filter"),
    INTERVAL("Interval"),
    DURATION("Duration"),
    EXPOSURE("Exposure"),
    SHUTTER("Shutter"),
    ISO("ISO"),
    EV("EV"),
    WHITE_BALANCE("White Balance")
}

/** A recording size at a frame rate, with the camera's code for the pair (VideoResolution). */
data class VideoFormat(val code: Int, val size: String, val fps: Int)

/**
 * A value the camera takes for a setting, as the sheet words it. [alsoShownFor] holds other
 * values that read as this choice because the camera does the same with them.
 */
data class MenuChoice(val label: String, val value: Long, val alsoShownFor: Set<Long> = emptySet())

/**
 * What one capture mode offers. An empty list leaves the setting off the sheet. [functionMode]
 * is where the camera keeps the mode's shooting parameters; [exposure] is the parameter holding
 * its exposure (video_exposure or still_exposure), null to leave exposure off; [timelapseMode]
 * is the TimelapseMode its interval is kept under, null when it has none; [durations] are
 * recording lengths in seconds after which the camera stops by itself, 0 for no limit.
 */
data class ShootingMenu(
    val functionMode: Int,
    val formats: List<VideoFormat> = emptyList(),
    val photoRatios: List<MenuChoice> = emptyList(),
    val photoFormats: List<MenuChoice> = emptyList(),
    val fieldsOfView: List<MenuChoice> = emptyList(),
    val stabilization: List<MenuChoice> = emptyList(),
    val filters: List<MenuChoice> = emptyList(),
    val timelapseMode: Int? = null,
    val intervalsMs: List<Int> = emptyList(),
    val durations: List<MenuChoice> = emptyList(),
    val exposure: ParameterSpec? = null,
    val shutters: List<Double> = emptyList(),
    val isos: List<Int> = emptyList(),
    val evTenths: List<Int> = emptyList(),
    val whiteBalanceKelvin: List<Int> = emptyList()
) {
    /** The shooting parameters the sheet reads for this mode. */
    val specs: List<ParameterSpec> = buildList {
        if (formats.isNotEmpty()) add(ShootingParameters.RECORD_RESOLUTION)
        if (photoRatios.isNotEmpty()) add(ShootingParameters.PHOTO_SIZE_ID)
        if (photoFormats.isNotEmpty()) add(ShootingParameters.RAW_CAPTURE_TYPE)
        if (fieldsOfView.isNotEmpty()) add(ShootingParameters.FOV_TYPE)
        if (stabilization.isNotEmpty()) add(ShootingParameters.FLOW_STATE_LEVEL)
        if (filters.isNotEmpty()) add(ShootingParameters.GAMMA_MODE)
        if (durations.isNotEmpty()) add(ShootingParameters.RECORD_DURATION)
        if (exposure != null) {
            add(exposure)
            add(ShootingParameters.EXPOSURE_BIAS)
        }
        if (whiteBalanceKelvin.isNotEmpty()) {
            add(ShootingParameters.WHITE_BALANCE)
            add(ShootingParameters.WHITE_BALANCE_VALUE)
        }
    }
}

/** The shooting menus of the cameras the app has one for. */
object ShootingMenus {
    /** Null for a camera, or a camera not yet identified, that has no menu here. */
    fun of(model: Insta360CameraModel?, mode: CameraMode): ShootingMenu? =
        if (model == Insta360CameraModel.GO_3S) Go3sShootingMenu.of(mode) else null
}

/**
 * The GO 3S's shooting menu, firmware v9.0.59. The camera answers a set with 200 whatever the
 * value, so each list here is what was seen to take effect, in a clip's own metadata or a
 * photo's size and EXIF data, or what the camera itself turns down (checked 2026-12-08 to
 * 2026-12-10; CLAUDE.md, Shooting settings sheet, says which is which).
 */
object Go3sShootingMenu {

    // Resolutions: the entries of each mode's own list (RES_REC_LIMIT) that the camera also
    // kept when they were set. Loop Recording reports no list and kept Video's.
    private val videoFormats = listOf(
        VideoFormat(24, "4K", 30), VideoFormat(48, "4K", 25), VideoFormat(49, "4K", 24),
        VideoFormat(38, "2.7K", 60), VideoFormat(100, "2.7K", 50), VideoFormat(39, "2.7K", 30),
        VideoFormat(50, "2.7K", 25), VideoFormat(51, "2.7K", 24),
        VideoFormat(83, "1440P", 50), VideoFormat(60, "1440P", 30), VideoFormat(69, "1440P", 25),
        VideoFormat(86, "1440P", 24),
        VideoFormat(81, "1080P", 50), VideoFormat(29, "1080P", 30), VideoFormat(52, "1080P", 25),
        VideoFormat(53, "1080P", 24),
        VideoFormat(43, "720P", 30)
    )

    // 4000x3000, 2720x2040 and 1440x1080 by name; a clip at the middle one was 3072x2304
    private val freeFrameFormats = listOf(
        VideoFormat(31, "4K 4:3", 30), VideoFormat(54, "4K 4:3", 25), VideoFormat(55, "4K 4:3", 24),
        VideoFormat(216, "2.7K 4:3", 50), VideoFormat(41, "2.7K 4:3", 30), VideoFormat(56, "2.7K 4:3", 25),
        VideoFormat(57, "2.7K 4:3", 24),
        VideoFormat(273, "1080P 4:3", 50), VideoFormat(274, "1080P 4:3", 30), VideoFormat(275, "1080P 4:3", 25),
        VideoFormat(276, "1080P 4:3", 24)
    )

    private val timeShiftFormats = listOf(
        VideoFormat(31, "4K 4:3", 30), VideoFormat(24, "4K", 30),
        VideoFormat(41, "2.7K 4:3", 30), VideoFormat(39, "2.7K", 30)
    )

    private val timelapseFormats = listOf(VideoFormat(31, "4K 4:3", 30))

    // All three of the 477 defined that the camera kept in this mode
    private val slowMotionFormats = listOf(
        VideoFormat(26, "1080P", 200), VideoFormat(28, "1080P", 120), VideoFormat(25, "2.7K", 100)
    )

    private val megaView = MenuChoice("MegaView", 14)
    private val actionView = MenuChoice("ActionView", 4)
    private val ultraWide = MenuChoice("UltraWide", 2)
    private val dewarp = MenuChoice("Dewarp", 13)
    private val narrow = MenuChoice("Narrow", 3)

    // Insta360's manual lists these for Video; the camera keeps them, and the two horizon locks,
    // in every video mode
    private val videoFieldsOfView = listOf(megaView, actionView, ultraWide, dewarp, narrow)

    private val freeFrameFieldsOfView = listOf(
        megaView, ultraWide, dewarp, narrow,
        MenuChoice("45° Horizon Lock", 6), MenuChoice("360° Horizon Lock", 11)
    )

    // The only four the camera keeps in a photo mode
    private val photoFieldsOfView = listOf(megaView, ultraWide, dewarp, narrow)

    // FlowState level, worded as the Insta360 app words it
    private val stabilization = listOf(
        MenuChoice("Off", 0), MenuChoice("Standard", 1), MenuChoice("High", 2), MenuChoice("Max", 3)
    )

    // Colour profiles (gamma_mode), named as the Insta360 app names them for this camera
    private val filters = listOf(
        MenuChoice("Standard", 0), MenuChoice("Vivid", 2), MenuChoice("Flat", 3),
        MenuChoice("Urban", 4), MenuChoice("Snow", 8), MenuChoice("Biking", 10),
        MenuChoice("Rosy", 14), MenuChoice("NC Film", 24), MenuChoice("CC Film", 26),
        MenuChoice("Vintage Vacation", 29), MenuChoice("Monochrome", 30), MenuChoice("GR-F", 33)
    )

    // PhotoSize: 4000x3000, 4000x2250, 3968x1472 and 2880x2880. The other three defined gave
    // a 16:9 file.
    private val photoRatios = listOf(
        MenuChoice("4:3", 4), MenuChoice("16:9", 0), MenuChoice("2.7:1", 3), MenuChoice("1:1", 1)
    )

    // RawCaptureType: 0 and 4 saved a JPG alone, 1 and 3 a JPG and a 24 MB DNG with no
    // difference found between the two. The camera itself held 3 (PURESHOT) in Photo and 1 (DNG)
    // in Interval Photo and Starlapse, so each mode sends the one it was found with.
    private fun photoFormats(raw: Long) = listOf(
        MenuChoice("JPG", 0, alsoShownFor = setOf(4)),
        MenuChoice("JPG + DNG", raw, alsoShownFor = setOf(1L, 3L) - raw)
    )

    private const val RAW_DNG = 1L
    private const val RAW_PURESHOT = 3L

    private val videoShutters = listOf(
        1.0 / 8000, 1.0 / 4000, 1.0 / 2000, 1.0 / 1000, 1.0 / 500, 1.0 / 240, 1.0 / 200,
        1.0 / 120, 1.0 / 100, 1.0 / 60, 1.0 / 50, 1.0 / 30, 1.0 / 25, 1.0 / 24
    )

    private val photoShutters = videoShutters.filter { it < 1.0 / 26 } +
        listOf(1.0 / 15, 1.0 / 8, 1.0 / 4, 1.0 / 2, 1.0, 2.0, 4.0, 8.0, 15.0, 30.0, 60.0, 120.0)

    private val isos = listOf(100, 200, 400, 800, 1600, 3200)

    // exposure_bias is in tenths of an EV: -4.0 to +4.0 in halves
    private val evTenths = (-8..8).map { it * 5 }

    // white_balance_value: 0 is auto
    private val whiteBalanceKelvin = listOf(0, 2700, 4000, 5000, 6500, 7500)

    private const val TIMELAPSE_MODE_VIDEO = 1
    private const val TIMELAPSE_MODE_INTERVAL_PHOTO = 2

    // The app's own choice of intervals, not the Action Pod's list, which is not known. The
    // camera keeps any Timelapse interval from 0.1 s to 2 h, and any Interval Photo one from
    // 3 s (a shorter one is answered 500).
    private val timelapseIntervalsMs = listOf(500, 1000, 2000, 4000, 5000, 10_000, 30_000, 60_000, 120_000)
    private val intervalPhotoIntervalsMs = listOf(3000, 5000, 10_000, 30_000, 60_000, 120_000)

    // record_duration in seconds, the app's own choice of lengths. With 5 set, a Video
    // recording ended by itself between 3 and 7.5 s in.
    private val durations = listOf(
        MenuChoice("No Limit", 0), MenuChoice("15 s", 15), MenuChoice("30 s", 30),
        MenuChoice("1 min", 60), MenuChoice("3 min", 180), MenuChoice("5 min", 300),
        MenuChoice("10 min", 600), MenuChoice("30 min", 1800)
    )

    fun of(mode: CameraMode): ShootingMenu {
        val functionMode = ShootingParameters.functionMode(mode)
        return when (mode) {
            CameraMode.VIDEO -> video(functionMode, videoFormats, videoFieldsOfView, stabilized = true)
                .copy(durations = durations)
            CameraMode.FREEFRAME_PRO -> video(functionMode, freeFrameFormats, freeFrameFieldsOfView)
            CameraMode.TIMESHIFT -> video(functionMode, timeShiftFormats, videoFieldsOfView)
            CameraMode.TIMELAPSE -> video(functionMode, timelapseFormats, videoFieldsOfView).copy(
                timelapseMode = TIMELAPSE_MODE_VIDEO,
                intervalsMs = timelapseIntervalsMs
            )
            // Insta360's manual gives Slow Motion no filter
            CameraMode.SLOW_MOTION -> video(functionMode, slowMotionFormats, videoFieldsOfView).copy(filters = emptyList())
            CameraMode.LOOP_RECORDING -> video(functionMode, videoFormats, videoFieldsOfView, stabilized = true)
            CameraMode.PHOTO -> photo(functionMode, RAW_PURESHOT)
            // A bracketed set: the manual gives HDR Photo white balance and no exposure settings
            CameraMode.HDR_PHOTO -> photo(functionMode, RAW_PURESHOT).withoutExposure()
            CameraMode.INTERVAL_PHOTO -> photo(functionMode, RAW_DNG).copy(
                timelapseMode = TIMELAPSE_MODE_INTERVAL_PHOTO,
                intervalsMs = intervalPhotoIntervalsMs
            )
            // Starlapse holds a manual long exposure of its own, which is left alone
            CameraMode.STARLAPSE -> photo(functionMode, RAW_DNG).withoutExposure()
        }
    }

    private fun ShootingMenu.withoutExposure() =
        copy(exposure = null, shutters = emptyList(), isos = emptyList(), evTenths = emptyList())

    private fun video(
        functionMode: Int,
        formats: List<VideoFormat>,
        fieldsOfView: List<MenuChoice>,
        stabilized: Boolean = false
    ) = ShootingMenu(
        functionMode = functionMode,
        formats = formats,
        fieldsOfView = fieldsOfView,
        stabilization = if (stabilized) stabilization else emptyList(),
        filters = filters,
        exposure = ShootingParameters.VIDEO_EXPOSURE,
        shutters = videoShutters,
        isos = isos,
        evTenths = evTenths,
        whiteBalanceKelvin = whiteBalanceKelvin
    )

    private fun photo(functionMode: Int, raw: Long) = ShootingMenu(
        functionMode = functionMode,
        photoRatios = photoRatios,
        photoFormats = photoFormats(raw),
        fieldsOfView = photoFieldsOfView,
        exposure = ShootingParameters.STILL_EXPOSURE,
        shutters = photoShutters,
        isos = isos,
        evTenths = evTenths,
        whiteBalanceKelvin = whiteBalanceKelvin
    )
}
