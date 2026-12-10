package com.open360.core.control

import com.open360.core.ble.CameraMode
import com.open360.core.model.Insta360CameraModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShootingRowsTest {

    private val p = ShootingParameters

    private fun n(value: Long) = CameraValue.Number(value)

    private fun exposure(program: Int, iso: Int, shutter: Double) = ExposureSetting(program, iso, shutter).toValue()

    // Video as the camera reported it: 4K 30, UltraWide, Flat, FlowState low, full auto
    private val videoAsFound = ShootingValues(
        mapOf(
            p.RECORD_RESOLUTION to n(24),
            p.FOV_TYPE to n(2),
            p.FLOW_STATE_LEVEL to n(1),
            p.GAMMA_MODE to n(3),
            p.VIDEO_EXPOSURE to exposure(5, 200, 0.01666666753590107),
            p.EXPOSURE_BIAS to n(0),
            p.WHITE_BALANCE to n(0),
            p.WHITE_BALANCE_VALUE to n(0)
        )
    )

    // Photo as the camera reported it: 4:3, format 3, UltraWide, full auto
    private val photoAsFound = ShootingValues(
        mapOf(
            p.PHOTO_SIZE_ID to n(4),
            p.RAW_CAPTURE_TYPE to n(3),
            p.FOV_TYPE to n(2),
            p.STILL_EXPOSURE to exposure(5, 0, 0.0),
            p.EXPOSURE_BIAS to n(0),
            p.WHITE_BALANCE to n(0),
            p.WHITE_BALANCE_VALUE to n(0)
        )
    )

    private val video = Go3sShootingMenu.of(CameraMode.VIDEO)
    private val photo = Go3sShootingMenu.of(CameraMode.PHOTO)

    private fun ShootingValues.with(vararg changes: Pair<ParameterSpec, CameraValue>) = copy(parameters = parameters + changes)

    private fun row(menu: ShootingMenu, values: ShootingValues, setting: ShootingSetting): ShootingRow? =
        ShootingRows.rows(menu, values).firstOrNull { it.setting == setting }

    private fun parameterWrite(menu: ShootingMenu, values: ShootingValues, setting: ShootingSetting, index: Int): ShootingWrite.Parameter =
        ShootingRows.writes(menu, values, setting, index).single() as ShootingWrite.Parameter

    private fun exposureWrite(menu: ShootingMenu, values: ShootingValues, setting: ShootingSetting, index: Int): ExposureSetting =
        ExposureSetting.from(parameterWrite(menu, values, setting, index).value as CameraValue.Message)!!

    @Test
    fun videoAsFoundReadsAsItsMenuWordsIt() {
        val rows = ShootingRows.rows(video, videoAsFound)
        assertEquals(
            listOf(
                ShootingSetting.RESOLUTION to "4K",
                ShootingSetting.FRAME_RATE to "30 fps",
                ShootingSetting.FIELD_OF_VIEW to "UltraWide",
                ShootingSetting.STABILIZATION to "Standard",
                ShootingSetting.FILTER to "Flat",
                ShootingSetting.EXPOSURE to "Auto",
                ShootingSetting.EV to "0.0",
                ShootingSetting.WHITE_BALANCE to "Auto"
            ),
            rows.map { it.setting to it.value }
        )
        assertEquals(listOf("4K", "2.7K", "1440P", "1080P", "720P"), rows[0].choices)
        assertEquals(0, rows[0].selected)
        assertEquals(listOf("30 fps", "25 fps", "24 fps"), rows[1].choices)
        assertEquals(listOf("MegaView", "ActionView", "UltraWide", "Dewarp", "Narrow"), rows[2].choices)
        assertEquals(2, rows[2].selected)
        assertEquals(listOf("Off", "Standard", "High", "Max"), rows[3].choices)
        assertEquals(17, rows[6].choices.size)
        assertEquals("-4.0", rows[6].choices.first())
        assertEquals("+4.0", rows[6].choices.last())
        assertEquals(8, rows[6].selected)
        assertEquals(listOf("Auto", "2700K", "4000K", "5000K", "6500K", "7500K"), rows[7].choices)
    }

    @Test
    fun everyRowsSelectionWordsItsValue() {
        for (mode in CameraMode.entries) {
            val menu = Go3sShootingMenu.of(mode)
            val values = if (mode.isPhoto) photoAsFound else videoAsFound
            for (row in ShootingRows.rows(menu, values)) {
                if (row.selected >= 0) assertEquals("$mode ${row.setting}", row.value, row.choices[row.selected])
            }
        }
    }

    @Test
    fun aSizeKeepsTheFrameRateOrTakesTheNearest() {
        // 4K 30 to 2.7K: 2.7K at 30
        assertEquals(n(39), parameterWrite(video, videoAsFound, ShootingSetting.RESOLUTION, 1).value)
        // 2.7K 60 to 4K, which stops at 30
        val at60 = videoAsFound.with(p.RECORD_RESOLUTION to n(38))
        assertEquals(n(24), parameterWrite(video, at60, ShootingSetting.RESOLUTION, 0).value)
        // 4K 24 to 720P, which has 30 alone
        val at24 = videoAsFound.with(p.RECORD_RESOLUTION to n(49))
        assertEquals(n(43), parameterWrite(video, at24, ShootingSetting.RESOLUTION, 4).value)
        assertEquals(p.RECORD_RESOLUTION, parameterWrite(video, at24, ShootingSetting.RESOLUTION, 4).spec)
    }

    @Test
    fun aFrameRateIsThatRateAtTheSameSize() {
        val at27k = videoAsFound.with(p.RECORD_RESOLUTION to n(39))
        assertEquals(listOf("60 fps", "50 fps", "30 fps", "25 fps", "24 fps"), row(video, at27k, ShootingSetting.FRAME_RATE)!!.choices)
        assertEquals(2, row(video, at27k, ShootingSetting.FRAME_RATE)!!.selected)
        assertEquals(n(38), parameterWrite(video, at27k, ShootingSetting.FRAME_RATE, 0).value)
        assertEquals(n(51), parameterWrite(video, at27k, ShootingSetting.FRAME_RATE, 4).value)
    }

    @Test
    fun aSizeWithOneFrameRateShowsNoFrameRateLine() {
        val at720 = videoAsFound.with(p.RECORD_RESOLUTION to n(43))
        assertEquals("720P", row(video, at720, ShootingSetting.RESOLUTION)!!.value)
        assertNull(row(video, at720, ShootingSetting.FRAME_RATE))
    }

    @Test
    fun aValueTheMenuDoesNotOfferIsShownAsOtherWithNothingSelected() {
        val odd = videoAsFound.with(p.RECORD_RESOLUTION to n(999), p.GAMMA_MODE to n(22), p.FOV_TYPE to n(15))
        val resolution = row(video, odd, ShootingSetting.RESOLUTION)!!
        assertEquals("Other", resolution.value)
        assertEquals(-1, resolution.selected)
        assertNull(row(video, odd, ShootingSetting.FRAME_RATE))
        assertEquals(-1, row(video, odd, ShootingSetting.FILTER)!!.selected)
        assertEquals("Other", row(video, odd, ShootingSetting.FIELD_OF_VIEW)!!.value)
        // A size can still be chosen, at 30 where it has it
        assertEquals(n(29), parameterWrite(video, odd, ShootingSetting.RESOLUTION, 3).value)
    }

    @Test
    fun aSettingTheCameraDidNotReportIsLeftOut() {
        val partial = ShootingValues(mapOf(p.FOV_TYPE to n(14)))
        assertEquals(listOf(ShootingSetting.FIELD_OF_VIEW), ShootingRows.rows(video, partial).map { it.setting })
        assertTrue(ShootingRows.rows(video, ShootingValues()).isEmpty())
        assertTrue(ShootingRows.writes(video, partial, ShootingSetting.FILTER, 0).isEmpty())
    }

    @Test
    fun anIndexOutsideTheChoicesSendsNothing() {
        assertTrue(ShootingRows.writes(video, videoAsFound, ShootingSetting.FILTER, -1).isEmpty())
        assertTrue(ShootingRows.writes(video, videoAsFound, ShootingSetting.FILTER, 99).isEmpty())
        // Shutter is not shown on auto
        assertTrue(ShootingRows.writes(video, videoAsFound, ShootingSetting.SHUTTER, 0).isEmpty())
    }

    @Test
    fun plainChoicesSendTheirCodes() {
        assertEquals(ShootingWrite.Parameter(p.FOV_TYPE, n(14)), parameterWrite(video, videoAsFound, ShootingSetting.FIELD_OF_VIEW, 0))
        assertEquals(ShootingWrite.Parameter(p.FLOW_STATE_LEVEL, n(3)), parameterWrite(video, videoAsFound, ShootingSetting.STABILIZATION, 3))
        assertEquals(ShootingWrite.Parameter(p.GAMMA_MODE, n(30)), parameterWrite(video, videoAsFound, ShootingSetting.FILTER, 10))
        assertEquals(ShootingWrite.Parameter(p.EXPOSURE_BIAS, n(-40)), parameterWrite(video, videoAsFound, ShootingSetting.EV, 0))
        assertEquals(ShootingWrite.Parameter(p.EXPOSURE_BIAS, n(5)), parameterWrite(video, videoAsFound, ShootingSetting.EV, 9))
    }

    @Test
    fun manualShowsShutterAndIsoInPlaceOfEv() {
        val manual = videoAsFound.with(p.VIDEO_EXPOSURE to exposure(3, 400, 0.01))
        val settings = ShootingRows.rows(video, manual).map { it.setting }
        assertTrue(ShootingSetting.SHUTTER in settings && ShootingSetting.ISO in settings)
        assertTrue(ShootingSetting.EV !in settings)
        assertEquals("Manual", row(video, manual, ShootingSetting.EXPOSURE)!!.value)

        val shutter = row(video, manual, ShootingSetting.SHUTTER)!!
        assertEquals("1/100", shutter.value)
        // At 30 fps a frame is exposed for 1/30 s at most
        assertEquals("1/8000", shutter.choices.first())
        assertEquals("1/30", shutter.choices.last())
        assertEquals("1/100", shutter.choices[shutter.selected])

        val iso = row(video, manual, ShootingSetting.ISO)!!
        assertEquals(listOf("100", "200", "400", "800", "1600", "3200"), iso.choices)
        assertEquals(2, iso.selected)

        val newShutter = exposureWrite(video, manual, ShootingSetting.SHUTTER, shutter.choices.indexOf("1/60"))
        assertEquals(ExposureSetting(3, 400, 1.0 / 60), newShutter)
        assertEquals(ExposureSetting(3, 100, 0.01), exposureWrite(video, manual, ShootingSetting.ISO, 0))
        assertEquals(p.VIDEO_EXPOSURE, parameterWrite(video, manual, ShootingSetting.ISO, 0).spec)
    }

    @Test
    fun theShutterLimitFollowsTheFrameRate() {
        val manual60 = videoAsFound.with(p.RECORD_RESOLUTION to n(38), p.VIDEO_EXPOSURE to exposure(3, 400, 0.01))
        assertEquals("1/60", row(video, manual60, ShootingSetting.SHUTTER)!!.choices.last())

        val slowMotion = Go3sShootingMenu.of(CameraMode.SLOW_MOTION)
        val at200 = videoAsFound.with(p.RECORD_RESOLUTION to n(26), p.VIDEO_EXPOSURE to exposure(3, 200, 0.005))
        val shutter = row(slowMotion, at200, ShootingSetting.SHUTTER)!!
        assertEquals("1/200", shutter.choices.last())
        assertEquals("1/200", shutter.value)
        assertEquals(shutter.choices.lastIndex, shutter.selected)
    }

    @Test
    fun goingToManualStartsFromWhatTheCameraHolds() {
        // Video keeps ISO 200 and 1/60 in its message while on auto
        assertEquals(ExposureSetting(3, 200, 1.0 / 60), exposureWrite(video, videoAsFound, ShootingSetting.EXPOSURE, 1))
        // With nothing held: ISO 400, and half the frame's time
        val bare = videoAsFound.with(p.VIDEO_EXPOSURE to exposure(5, 0, 0.0))
        assertEquals(ExposureSetting(3, 400, 1.0 / 60), exposureWrite(video, bare, ShootingSetting.EXPOSURE, 1))
        val bare60 = bare.with(p.RECORD_RESOLUTION to n(38))
        assertEquals(ExposureSetting(3, 400, 1.0 / 120), exposureWrite(video, bare60, ShootingSetting.EXPOSURE, 1))
        // A photo starts at 1/100
        val photoManual = exposureWrite(photo, photoAsFound, ShootingSetting.EXPOSURE, 1)
        assertEquals(ExposureSetting(3, 400, 1.0 / 100), photoManual)
        assertEquals(p.STILL_EXPOSURE, parameterWrite(photo, photoAsFound, ShootingSetting.EXPOSURE, 1).spec)
        // A held shutter longer than the frame is brought inside it
        val long = videoAsFound.with(p.VIDEO_EXPOSURE to exposure(5, 150, 0.5))
        assertEquals(ExposureSetting(3, 100, 1.0 / 30), exposureWrite(video, long, ShootingSetting.EXPOSURE, 1))
    }

    @Test
    fun goingBackToAutoKeepsTheManualValuesInTheMessage() {
        val manual = videoAsFound.with(p.VIDEO_EXPOSURE to exposure(3, 800, 0.002))
        assertEquals(ExposureSetting(5, 800, 0.002), exposureWrite(video, manual, ShootingSetting.EXPOSURE, 0))
    }

    @Test
    fun aProgramTheSheetDoesNotOfferIsNamed() {
        val shutterPriority = videoAsFound.with(p.VIDEO_EXPOSURE to exposure(2, 0, 0.005))
        val exposureRow = row(video, shutterPriority, ShootingSetting.EXPOSURE)!!
        assertEquals("Shutter Priority", exposureRow.value)
        assertEquals(-1, exposureRow.selected)
        // The older auto program reads as Auto too
        assertEquals(0, row(video, videoAsFound.with(p.VIDEO_EXPOSURE to exposure(0, 0, 0.0)), ShootingSetting.EXPOSURE)!!.selected)
    }

    @Test
    fun photoAsFoundReadsAsItsMenuWordsIt() {
        val rows = ShootingRows.rows(photo, photoAsFound)
        assertEquals(
            listOf(
                ShootingSetting.PHOTO_RATIO to "4:3",
                ShootingSetting.PHOTO_FORMAT to "JPG + DNG",
                ShootingSetting.FIELD_OF_VIEW to "UltraWide",
                ShootingSetting.EXPOSURE to "Auto",
                ShootingSetting.EV to "0.0",
                ShootingSetting.WHITE_BALANCE to "Auto"
            ),
            rows.map { it.setting to it.value }
        )
        assertEquals(listOf("4:3", "16:9", "2.7:1", "1:1"), rows[0].choices)
        assertEquals(listOf("JPG", "JPG + DNG"), rows[1].choices)
        // Format 3 saves the same files as 1
        assertEquals(1, rows[1].selected)
        assertEquals(listOf("MegaView", "UltraWide", "Dewarp", "Narrow"), rows[2].choices)
        assertEquals(ShootingWrite.Parameter(p.PHOTO_SIZE_ID, n(0)), parameterWrite(photo, photoAsFound, ShootingSetting.PHOTO_RATIO, 1))
        assertEquals(ShootingWrite.Parameter(p.RAW_CAPTURE_TYPE, n(0)), parameterWrite(photo, photoAsFound, ShootingSetting.PHOTO_FORMAT, 0))
    }

    @Test
    fun aPhotosShutterRunsToTwoMinutes() {
        val manual = photoAsFound.with(p.STILL_EXPOSURE to exposure(3, 100, 0.02))
        val shutter = row(photo, manual, ShootingSetting.SHUTTER)!!
        assertEquals("1/50", shutter.value)
        assertEquals("1/8000", shutter.choices.first())
        assertEquals("120 s", shutter.choices.last())
        assertEquals(shutter.choices.distinct(), shutter.choices)
    }

    @Test
    fun whiteBalanceIsSetByItsValueAlone() {
        val warm = videoAsFound.with(p.WHITE_BALANCE_VALUE to n(5000))
        assertEquals(3, row(video, warm, ShootingSetting.WHITE_BALANCE)!!.selected)
        assertEquals(
            listOf(ShootingWrite.Parameter(p.WHITE_BALANCE_VALUE, n(6500))),
            ShootingRows.writes(video, videoAsFound, ShootingSetting.WHITE_BALANCE, 4)
        )
        val odd = videoAsFound.with(p.WHITE_BALANCE_VALUE to n(5200))
        assertEquals("5200K", row(video, odd, ShootingSetting.WHITE_BALANCE)!!.value)
        assertEquals(-1, row(video, odd, ShootingSetting.WHITE_BALANCE)!!.selected)
    }

    @Test
    fun aPresetLeftChosenIsClearedBeforeTheValueIsSet() {
        val preset = videoAsFound.with(p.WHITE_BALANCE to n(2))
        val shown = row(video, preset, ShootingSetting.WHITE_BALANCE)!!
        assertEquals("Other", shown.value)
        assertEquals(-1, shown.selected)
        assertEquals(
            listOf(
                ShootingWrite.Parameter(p.WHITE_BALANCE, n(0)),
                ShootingWrite.Parameter(p.WHITE_BALANCE_VALUE, n(0))
            ),
            ShootingRows.writes(video, preset, ShootingSetting.WHITE_BALANCE, 0)
        )
    }

    @Test
    fun timelapseShowsItsIntervalAndNoResolution() {
        val timelapse = Go3sShootingMenu.of(CameraMode.TIMELAPSE)
        val values = videoAsFound.with(p.RECORD_RESOLUTION to n(31)).copy(intervalMs = 500)
        assertNull(row(timelapse, values, ShootingSetting.RESOLUTION))
        assertNull(row(timelapse, values, ShootingSetting.FRAME_RATE))
        assertNull(row(timelapse, values, ShootingSetting.STABILIZATION))
        val interval = row(timelapse, values, ShootingSetting.INTERVAL)!!
        assertEquals("0.5 s", interval.value)
        assertEquals(0, interval.selected)
        val index = interval.choices.indexOf("2 s")
        assertEquals(listOf(ShootingWrite.Interval(1, 2000)), ShootingRows.writes(timelapse, values, ShootingSetting.INTERVAL, index))
        // No interval read, no line
        assertNull(row(timelapse, values.copy(intervalMs = null), ShootingSetting.INTERVAL))
        // Video has none
        assertNull(row(video, videoAsFound.copy(intervalMs = 500), ShootingSetting.INTERVAL))
    }

    @Test
    fun intervalPhotoKeepsItsIntervalUnderItsOwnMode() {
        val menu = Go3sShootingMenu.of(CameraMode.INTERVAL_PHOTO)
        val values = photoAsFound.copy(intervalMs = 3000)
        val interval = row(menu, values, ShootingSetting.INTERVAL)!!
        assertEquals("3 s", interval.value)
        val write = ShootingRows.writes(menu, values, ShootingSetting.INTERVAL, interval.choices.lastIndex).single() as ShootingWrite.Interval
        assertEquals(2, write.timelapseMode)
    }

    @Test
    fun starlapseLeavesExposureAlone() {
        val menu = Go3sShootingMenu.of(CameraMode.STARLAPSE)
        val settings = ShootingRows.rows(menu, photoAsFound).map { it.setting }
        assertEquals(
            listOf(ShootingSetting.PHOTO_RATIO, ShootingSetting.PHOTO_FORMAT, ShootingSetting.FIELD_OF_VIEW, ShootingSetting.WHITE_BALANCE),
            settings
        )
        assertTrue(p.STILL_EXPOSURE !in menu.specs && p.EXPOSURE_BIAS !in menu.specs)
    }

    @Test
    fun eachModeReadsOnlyWhatItShows() {
        assertEquals(
            listOf(p.RECORD_RESOLUTION, p.FOV_TYPE, p.FLOW_STATE_LEVEL, p.GAMMA_MODE, p.RECORD_DURATION, p.VIDEO_EXPOSURE, p.EXPOSURE_BIAS, p.WHITE_BALANCE, p.WHITE_BALANCE_VALUE),
            video.specs
        )
        assertEquals(
            listOf(p.PHOTO_SIZE_ID, p.RAW_CAPTURE_TYPE, p.FOV_TYPE, p.STILL_EXPOSURE, p.EXPOSURE_BIAS, p.WHITE_BALANCE, p.WHITE_BALANCE_VALUE),
            photo.specs
        )
        // The repeated field that stopped a Bluetooth link is never among them
        for (mode in CameraMode.entries) assertTrue(Go3sShootingMenu.of(mode).specs.none { it.unbounded })
    }

    @Test
    fun theMenusHoldEachModesOwnResolutions() {
        fun sizes(mode: CameraMode) = Go3sShootingMenu.of(mode).formats.map { "${it.size}@${it.fps}" }
        assertEquals(17, sizes(CameraMode.VIDEO).size)
        assertEquals(sizes(CameraMode.VIDEO), sizes(CameraMode.LOOP_RECORDING))
        assertEquals(listOf("1080P@200", "1080P@120", "2.7K@100"), sizes(CameraMode.SLOW_MOTION))
        assertEquals(listOf("4K 4:3@30"), sizes(CameraMode.TIMELAPSE))
        assertEquals(11, sizes(CameraMode.FREEFRAME_PRO).size)
        assertTrue(Go3sShootingMenu.of(CameraMode.PHOTO).formats.isEmpty())
        for (mode in CameraMode.entries) {
            val menu = Go3sShootingMenu.of(mode)
            assertEquals(ShootingParameters.functionMode(mode), menu.functionMode)
            // A code or a size-and-rate pair appears once in a mode
            assertEquals("$mode", menu.formats.size, menu.formats.map { it.code }.distinct().size)
            assertEquals("$mode", menu.formats.size, menu.formats.map { it.size to it.fps }.distinct().size)
            // Filters are video's, but not Slow Motion's
            assertEquals(mode.isPhoto || mode == CameraMode.SLOW_MOTION, menu.filters.isEmpty())
            assertEquals(mode.isPhoto, menu.photoRatios.isNotEmpty())
        }
        assertTrue(Go3sShootingMenu.of(CameraMode.FREEFRAME_PRO).stabilization.isEmpty())
        assertEquals(6, Go3sShootingMenu.of(CameraMode.FREEFRAME_PRO).fieldsOfView.size)
    }

    @Test
    fun onlyTheGo3sHasAMenu() {
        assertEquals(video, ShootingMenus.of(Insta360CameraModel.GO_3S, CameraMode.VIDEO))
        assertNull(ShootingMenus.of(Insta360CameraModel.X4, CameraMode.VIDEO))
        assertNull(ShootingMenus.of(null, CameraMode.VIDEO))
    }

    @Test
    fun valuesAreWordedPlainly() {
        assertEquals("1/8000", ShootingRows.shutterLabel(1.0 / 8000))
        assertEquals("1/60", ShootingRows.shutterLabel(0.01666666753590107))
        assertEquals("1/2", ShootingRows.shutterLabel(0.5))
        assertEquals("1 s", ShootingRows.shutterLabel(1.0))
        assertEquals("120 s", ShootingRows.shutterLabel(120.0))
        assertEquals("2.5 s", ShootingRows.shutterLabel(2.5))
        assertEquals("Auto", ShootingRows.shutterLabel(0.0))
        assertEquals("0.0", ShootingRows.evLabel(0))
        assertEquals("+0.5", ShootingRows.evLabel(5))
        assertEquals("-0.5", ShootingRows.evLabel(-5))
        assertEquals("+4.0", ShootingRows.evLabel(40))
        assertEquals("-1.3", ShootingRows.evLabel(-13))
        assertEquals("0.5 s", ShootingRows.intervalLabel(500))
        assertEquals("2 s", ShootingRows.intervalLabel(2000))
        assertEquals("1 min", ShootingRows.intervalLabel(60_000))
        assertEquals("90 s", ShootingRows.intervalLabel(90_000))
        assertEquals("Auto", ShootingRows.kelvinLabel(0))
        assertEquals("6500K", ShootingRows.kelvinLabel(6500))
    }

    @Test
    fun videoOffersARecordingLength() {
        val values = videoAsFound.with(p.RECORD_DURATION to n(0))
        val duration = row(video, values, ShootingSetting.DURATION)!!
        assertEquals("No Limit", duration.value)
        assertEquals(0, duration.selected)
        val write = parameterWrite(video, values, ShootingSetting.DURATION, duration.choices.indexOf("1 min"))
        assertEquals(p.RECORD_DURATION, write.spec)
        assertEquals(n(60), write.value)
        // A length set elsewhere that the sheet does not offer
        assertEquals(-1, row(video, videoAsFound.with(p.RECORD_DURATION to n(5)), ShootingSetting.DURATION)!!.selected)
        // Only Video has the line, and only Video asks the camera for it
        assertTrue(p.RECORD_DURATION in video.specs)
        for (mode in CameraMode.entries.filter { it != CameraMode.VIDEO }) {
            val menu = Go3sShootingMenu.of(mode)
            assertFalse(p.RECORD_DURATION in menu.specs)
            assertNull(row(menu, values, ShootingSetting.DURATION))
        }
    }

    @Test
    fun slowMotionHasNoFilterAndHdrPhotoNoExposure() {
        val slowMotion = Go3sShootingMenu.of(CameraMode.SLOW_MOTION)
        assertFalse(p.GAMMA_MODE in slowMotion.specs)
        assertNull(row(slowMotion, videoAsFound.with(p.RECORD_RESOLUTION to n(26)), ShootingSetting.FILTER))

        val hdr = Go3sShootingMenu.of(CameraMode.HDR_PHOTO)
        assertEquals(
            listOf(ShootingSetting.PHOTO_RATIO, ShootingSetting.PHOTO_FORMAT, ShootingSetting.FIELD_OF_VIEW, ShootingSetting.WHITE_BALANCE),
            ShootingRows.rows(hdr, photoAsFound).map { it.setting }
        )
        assertFalse(p.STILL_EXPOSURE in hdr.specs)
    }

    @Test
    fun jpgAndDngIsSentAsEachModeWasFoundHoldingIt() {
        fun dng(mode: CameraMode): ShootingWrite.Parameter {
            val menu = Go3sShootingMenu.of(mode)
            val jpgOnly = photoAsFound.with(p.RAW_CAPTURE_TYPE to n(0))
            assertEquals("JPG", row(menu, jpgOnly, ShootingSetting.PHOTO_FORMAT)!!.value)
            // Either of the two that save a DNG reads as the same choice
            for (raw in listOf(1L, 3L)) {
                assertEquals("JPG + DNG", row(menu, photoAsFound.with(p.RAW_CAPTURE_TYPE to n(raw)), ShootingSetting.PHOTO_FORMAT)!!.value)
            }
            return parameterWrite(menu, jpgOnly, ShootingSetting.PHOTO_FORMAT, 1)
        }
        assertEquals(n(3), dng(CameraMode.PHOTO).value)
        assertEquals(n(3), dng(CameraMode.HDR_PHOTO).value)
        assertEquals(n(1), dng(CameraMode.INTERVAL_PHOTO).value)
        assertEquals(n(1), dng(CameraMode.STARLAPSE).value)
    }

    @Test
    fun theIntervalListsStartAtTheShortestTheCameraTakes() {
        assertEquals(500, Go3sShootingMenu.of(CameraMode.TIMELAPSE).intervalsMs.first())
        // The camera answers 500 to an Interval Photo interval under 3 s
        assertTrue(Go3sShootingMenu.of(CameraMode.INTERVAL_PHOTO).intervalsMs.all { it >= 3000 })
        assertTrue(Go3sShootingMenu.of(CameraMode.STARLAPSE).intervalsMs.isEmpty())
    }
}
