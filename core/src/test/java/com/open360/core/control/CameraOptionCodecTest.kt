package com.open360.core.control

import com.open360.core.ble.CameraMode
import com.open360.core.protocol.ProtoWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vectors exchanged with a GO 3S, or sent by an encoder whose output a GO 3S accepted. */
class CameraOptionCodecTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val p = ShootingParameters
    private val o = CameraOptions

    private fun num(v: Long) = CameraValue.Number(v)

    // The 36 shooting-parameter types asked for together over Bluetooth, in the order sent
    private val thirtySixTypes = listOf(
        1, 2, 3, 4, 5, 6, 7, 11, 13, 14, 18, 20, 21, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34,
        39, 41, 42, 43, 46, 48, 49, 50, 53, 70, 83
    )

    // Over Bluetooth with a GO 3S

    @Test
    fun getFourShootingParameters() {
        val specs = listOf(p.FOV_TYPE, p.RECORD_RESOLUTION, p.FLOW_STATE_LEVEL, p.GAMMA_MODE)
        assertArrayEquals(hex("0a04211f2b121007"), CameraOptionCodec.getShootingParametersRequest(7, specs.map { it.type }))
        val values = CameraOptionCodec.parseShootingParametersReply(hex("0821081f082b0812120c900103f80118880202d80201"), specs)!!
        assertEquals(
            mapOf(p.GAMMA_MODE to num(3), p.RECORD_RESOLUTION to num(24), p.FOV_TYPE to num(2), p.FLOW_STATE_LEVEL to num(1)),
            values
        )
    }

    @Test
    fun setFieldOfView() {
        assertArrayEquals(
            hex("0a012112038802021807"),
            CameraOptionCodec.setShootingParameterRequest(7, p.FOV_TYPE, num(2))
        )
        assertEquals(listOf(33), CameraOptionCodec.parseSetShootingParameterReply(hex("0821")))
    }

    @Test
    fun getTwoShootingParameters() {
        val specs = listOf(p.FOV_TYPE, p.RECORD_RESOLUTION)
        assertArrayEquals(hex("0a02211f1007"), CameraOptionCodec.getShootingParametersRequest(7, specs.map { it.type }))
        assertEquals(
            mapOf(p.FOV_TYPE to num(2), p.RECORD_RESOLUTION to num(24)),
            CameraOptionCodec.parseShootingParametersReply(hex("0821081f1206f80118880202"), specs)
        )
    }

    @Test
    fun getTwelveShootingParametersWithExposures() {
        val types = listOf(2, 3, 4, 6, 7, 11, 13, 18, 20, 21, 24, 25)
        val specs = types.map { p.byType(it)!! }
        assertArrayEquals(hex("0a0c02030406070b0d12141518191007"), CameraOptionCodec.getShootingParametersRequest(7, types))
        val values = CameraOptionCodec.parseShootingParametersReply(
            hex(
                "08020803080408060807080b080d0812081408150818081912381000184020403000380058006800900103" +
                    "a2010d08001000190000000000000000aa010e080510c801197b14ae47e17a743fc00100c80100"
            ),
            specs
        )!!
        assertEquals(12, values.size)
        assertEquals(num(0), values[p.BRIGHTNESS])
        assertEquals(num(64), values[p.CONTRAST])
        assertEquals(num(64), values[p.SATURATION])
        assertEquals(num(0), values[p.SHARPNESS])
        assertEquals(num(0), values[p.EXPOSURE_BIAS])
        assertEquals(num(0), values[p.METER_MODE])
        assertEquals(num(0), values[p.WHITE_BALANCE])
        assertEquals(num(3), values[p.GAMMA_MODE])
        assertEquals(ExposureSetting(0, 0, 0.0), ExposureSetting.from(values[p.STILL_EXPOSURE] as CameraValue.Message))
        assertEquals(ExposureSetting(5, 200, 0.005), ExposureSetting.from(values[p.VIDEO_EXPOSURE] as CameraValue.Message))
        assertEquals(num(0), values[p.VIDEO_ISO_TOP_LIMIT])
        assertEquals(num(0), values[p.RAW_CAPTURE_TYPE])
        // The camera writes every field of an exposure, as toValue does
        assertEquals(CameraValue.Message(hex("08001000190000000000000000")), values[p.STILL_EXPOSURE])
        assertEquals(ExposureSetting(0, 0, 0.0).toValue(), values[p.STILL_EXPOSURE])
        assertEquals(ExposureSetting(5, 200, 0.005).toValue(), values[p.VIDEO_EXPOSURE])
    }

    private val thirtySixReply = hex(
        "0801080208030804080508060807080b080d080e081208140815081708180819081a081b081c081d081e081f0820" +
            "0821082208270829082a082b082e0830083108320835084608531286010800100018402040280030003800580068" +
            "007000900103a2010d08001000190000000000000000aa010e080510c801197b14ae47e17a743fb80101c00100c8" +
            "0100d00100d80103e00101e80100f00100f80118800200880202900201b80200c802bb21d00201d80201f0020180" +
            "030088030092030161a903000000000000f03fb00400980500"
    )

    @Test
    fun getThirtySixShootingParameters() {
        val specs = thirtySixTypes.map { p.byType(it)!! }
        assertArrayEquals(
            hex("0a24010203040506070b0d0e1214151718191a1b1c1d1e1f20212227292a2b2e3031323546531007"),
            CameraOptionCodec.getShootingParametersRequest(7, specs.map { it.type })
        )
        // With no limit the planner asks for them as given, in one request
        val plan = CameraOptionCodec.planReads(specs, null)
        assertEquals(listOf(specs), plan)

        val values = CameraOptionCodec.parseShootingParametersReply(thirtySixReply, specs)!!
        assertEquals(specs.toSet(), values.keys)
        assertEquals(CameraValue.Flag(true), values[p.PREVIEW_SPORT_MODE_ENABLE])
        assertEquals(num(3), values[p.AEB_CAPTURE_NUM])
        assertEquals(num(0), values[p.PHOTO_SIZE_ID])
        assertEquals(num(24), values[p.RECORD_RESOLUTION])
        assertEquals(num(2), values[p.FOV_TYPE])
        assertEquals(CameraValue.Flag(true), values[p.FLOWSTATE_BASE_ENABLE])
        assertEquals(num(4283), values[p.REMAINING_TIME])
        assertEquals(CameraValue.Text("a"), values[p.PRESET_NAME])
        assertEquals(CameraValue.Real(1.0), values[p.ZOOM_SCALE])
        assertEquals(num(0), values[p.FLOWSTATE_HORIZON_ENABLE])
    }

    @Test
    fun thirtySixTypesAreSplitOnABluetoothLink() {
        val specs = thirtySixTypes.map { p.byType(it)!! }
        val plan = CameraOptionCodec.planReads(specs, 221)
        assertTrue(plan.size >= 2)
        for (group in plan) assertTrue(CameraOptionCodec.estimatedReplyBytes(group) <= 221 * 3 / 4)
        assertEquals(specs, plan.flatten())
        // The replies of every group, cut from the one real reply, read back as the whole did
        val whole = CameraOptionCodec.parseShootingParametersReply(thirtySixReply, specs)!!
        for (group in plan) {
            val part = CameraOptionCodec.parseShootingParametersReply(thirtySixReply, group)!!
            assertEquals(group.toSet(), part.keys)
            for (spec in group) assertEquals(whole[spec], part[spec])
        }
    }

    @Test
    fun aRepeatedFieldIsNeverAskedForOnALimitedLink() {
        val plan = CameraOptionCodec.planReads(p.all, 221)
        assertTrue(plan.flatten().none { it.unbounded })
        assertEquals(p.all.filterNot { it.unbounded }, plan.flatten())
        assertEquals(listOf(p.all), CameraOptionCodec.planReads(p.all, null))
        assertEquals(emptyList<List<ParameterSpec>>(), CameraOptionCodec.planReads(listOf(p.RES_REC_LIMIT), 221))
        assertEquals(emptyList<List<ParameterSpec>>(), CameraOptionCodec.planReads(emptyList(), null))
        // Every setting read over Bluetooth stays inside its budget too
        for (group in CameraOptionCodec.planReads(o.all, 221)) {
            assertTrue(CameraOptionCodec.estimatedReplyBytes(group) <= 221 * 3 / 4)
        }
    }

    @Test
    fun aRepeatedFieldCannotBeSet() {
        assertNull(CameraOptionCodec.setShootingParameterRequest(7, p.RES_REC_LIMIT, CameraValue.Message(ByteArray(0))))
    }

    @Test
    fun setSubModes() {
        assertArrayEquals(hex("08291203c80205"), CameraOptionCodec.setOptionRequest(o.VIDEO_SUB_MODE, num(5)))
        assertArrayEquals(hex("08281203c00200"), CameraOptionCodec.setOptionRequest(o.PHOTO_SUB_MODE, num(0)))
    }

    @Test
    fun getTwoOptions() {
        assertArrayEquals(hex("0a020914"), CameraOptionCodec.getOptionsRequest(listOf(9, 20)))
    }

    @Test
    fun actionPodStatusComesBackAsItsBytes() {
        val pod = hex("0801120408011064180120022802")
        val reply = ProtoWriter()
            .varint(1, 85)
            .message(2) { bytes(85, pod) }
            .toByteArray()
        val values = CameraOptionCodec.parseOptionsReply(reply, listOf(o.CHARGEBOX_CONNECTED_STATUS))!!
        assertEquals(CameraValue.Message(pod), values[o.CHARGEBOX_CONNECTED_STATUS])
        assertArrayEquals(pod, (values[o.CHARGEBOX_CONNECTED_STATUS] as CameraValue.Message).bytes)
    }

    // From an encoder whose output a GO 3S accepted

    @Test
    fun setOptionsAccepted() {
        assertArrayEquals(hex("084c1203e00402"), CameraOptionCodec.setOptionRequest(o.FLICKER, num(2)))
        assertArrayEquals(hex("086f1204f806ac02"), CameraOptionCodec.setOptionRequest(o.AUTO_SHUTDOWN_TIME, num(300)))
        assertArrayEquals(hex("08781203c00700"), CameraOptionCodec.setOptionRequest(o.LED_SWITCH, num(0)))
        assertArrayEquals(hex("0a044c6f7879"), CameraOptionCodec.getOptionsRequest(listOf(76, 111, 120, 121)))
    }

    @Test
    fun setShootingParametersAccepted() {
        assertArrayEquals(
            hex("0a011a1203d001031806"),
            CameraOptionCodec.setShootingParameterRequest(6, p.PHOTOGRAPHY_SELF_TIMER, num(3))
        )
        assertArrayEquals(
            hex("0a0107120238011807"),
            CameraOptionCodec.setShootingParameterRequest(7, p.EXPOSURE_BIAS, num(-1))
        )
        assertArrayEquals(
            hex("0a0135120aa903000000000000f83f1807"),
            CameraOptionCodec.setShootingParameterRequest(7, p.ZOOM_SCALE, CameraValue.Real(1.5))
        )
        assertArrayEquals(
            hex("0a01151211aa010e0803109003197b14ae47e17a843f1807"),
            CameraOptionCodec.setShootingParameterRequest(7, p.VIDEO_EXPOSURE, ExposureSetting(3, 400, 0.01).toValue())
        )
    }

    // Reading rules

    @Test
    fun aListedTypeWithNoValueIsTheKindsZero() {
        val specs = listOf(p.BRIGHTNESS, p.FLOWSTATE_BASE_ENABLE, p.ZOOM_SCALE, p.PRESET_NAME, p.STILL_EXPOSURE, p.FOV_TYPE)
        // Every type listed, unpacked and packed, with no value message at all
        val reply = ProtoWriter().varint(1, 2).varint(1, 34).packedVarints(1, listOf(53L, 50L, 20L, 33L)).toByteArray()
        val values = CameraOptionCodec.parseShootingParametersReply(reply, specs)!!
        assertEquals(num(0), values[p.BRIGHTNESS])
        assertEquals(CameraValue.Flag(false), values[p.FLOWSTATE_BASE_ENABLE])
        assertEquals(CameraValue.Real(0.0), values[p.ZOOM_SCALE])
        assertEquals(CameraValue.Text(""), values[p.PRESET_NAME])
        assertEquals(CameraValue.Message(ByteArray(0)), values[p.STILL_EXPOSURE])
        assertEquals(num(0), values[p.FOV_TYPE])
    }

    @Test
    fun aTypeNotListedIsLeftOut() {
        // The value carries 31 and 33, but only 33 is listed
        val values = CameraOptionCodec.parseShootingParametersReply(
            hex("08211206f80118880202"),
            listOf(p.FOV_TYPE, p.RECORD_RESOLUTION)
        )!!
        assertEquals(mapOf(p.FOV_TYPE to num(2)), values)
        assertFalse(values.containsKey(p.RECORD_RESOLUTION))
    }

    @Test
    fun truncatedAndGarbageRepliesAreNull() {
        val good = hex("0821081f082b0812120c900103f80118880202d80201")
        val specs = listOf(p.FOV_TYPE, p.RECORD_RESOLUTION, p.FLOW_STATE_LEVEL, p.GAMMA_MODE)
        for (cut in 1 until good.size) {
            val truncated = good.copyOf(cut)
            val parsed = CameraOptionCodec.parseShootingParametersReply(truncated, specs)
            // A cut that ends exactly between fields of the outer list is a shorter valid reply
            if (parsed != null) assertTrue("cut at $cut", cut <= 8)
        }
        assertNull(CameraOptionCodec.parseShootingParametersReply(hex("0821081f12"), specs))
        assertNull(CameraOptionCodec.parseOptionsReply(hex("ffffffffffffffffffffff"), listOf(o.FLICKER)))
        assertNull(CameraOptionCodec.parseSetOptionsReply(hex("08")))
        assertNull(CameraOptionCodec.parseSetShootingParameterReply(hex("0a0380")))
        // A value message cut short inside
        assertNull(CameraOptionCodec.parseOptionsReply(hex("084c1202e204"), listOf(o.FLICKER)))
        // A value message that is not length-delimited
        assertNull(CameraOptionCodec.parseOptionsReply(hex("084c1002"), listOf(o.FLICKER)))
    }

    @Test
    fun aValueOfAnotherWireTypeIsLeftOutAndTheRestKept() {
        // Flicker (76) as a length-delimited field where a varint belongs, beside a good mute (14)
        val reply = hex("084c080e1205e204007001")
        val read = CameraOptionCodec.parseOptionsReply(reply, listOf(o.FLICKER, o.MUTE))
        assertEquals(mapOf(o.MUTE to CameraValue.Flag(true)), read)
        // Zoom (53) as a varint where a double belongs
        assertEquals(
            emptyMap<ParameterSpec, CameraValue>(),
            CameraOptionCodec.parseShootingParametersReply(hex("08351203a80301"), listOf(p.ZOOM_SCALE))
        )
    }

    @Test
    fun valuesThatDoNotFitTheKindAreNotEncoded() {
        assertNull(CameraOptionCodec.setOptionRequest(o.FLICKER, CameraValue.Flag(true)))
        assertNull(CameraOptionCodec.setOptionRequest(o.MUTE, num(1)))
        assertNull(CameraOptionCodec.setOptionRequest(o.AUTO_SHUTDOWN_TIME, num(-1)))
        assertNull(CameraOptionCodec.setShootingParameterRequest(7, p.EXPOSURE_BIAS, num(1L shl 40)))
        assertNull(CameraOptionCodec.setShootingParameterRequest(7, p.ZOOM_SCALE, num(1)))
        assertNotNull(CameraOptionCodec.setOptionRequest(o.MUTE, CameraValue.Flag(false)))
    }

    @Test
    fun tablesHoldWhatTheCameraAnswered() {
        assertEquals(97, o.all.size)
        assertEquals(37, p.all.size)
        assertEquals(o.all.size, o.all.map { it.type }.toSet().size)
        assertEquals(p.all.size, p.all.map { it.type }.toSet().size)
        assertEquals(o.FIRMWARE_REVISION, o.byType(30))
        assertNull(o.byType(18))
        assertEquals(listOf(p.RES_REC_LIMIT), p.all.filter { it.unbounded })
        assertEquals(
            listOf(7, 16, 12, 2, 4, 17, 6, 8, 3, 18),
            CameraMode.entries.map { ShootingParameters.functionMode(it) }
        )
    }

    @Test
    fun timelapseIntervalRequests() {
        assertArrayEquals(hex("0801"), CameraOptionCodec.getTimelapseOptionsRequest(1))
        // options { lapseTime = 2000 }, then the mode
        assertArrayEquals(hex("0a0310d00f1001"), CameraOptionCodec.setTimelapseIntervalRequest(1, 2000))
        assertArrayEquals(hex("0a0310b8171002"), CameraOptionCodec.setTimelapseIntervalRequest(2, 3000))
    }

    @Test
    fun timelapseIntervalReplies() {
        // lapseTime alone, and beside a duration and an output type
        assertEquals(500, CameraOptionCodec.parseTimelapseIntervalReply(hex("0a0310f403")))
        assertEquals(3000, CameraOptionCodec.parseTimelapseIntervalReply(hex("0a07083c10b8171801")))
        // No options, or options without an interval: none set
        assertEquals(0, CameraOptionCodec.parseTimelapseIntervalReply(ByteArray(0)))
        assertEquals(0, CameraOptionCodec.parseTimelapseIntervalReply(hex("0a02083c")))
        // Cut short, options that are not a message, an interval that is not a number
        assertNull(CameraOptionCodec.parseTimelapseIntervalReply(hex("0a0310f4")))
        assertNull(CameraOptionCodec.parseTimelapseIntervalReply(hex("0801")))
        assertNull(CameraOptionCodec.parseTimelapseIntervalReply(hex("0a03120100")))
    }
}
