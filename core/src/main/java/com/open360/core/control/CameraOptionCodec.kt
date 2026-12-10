package com.open360.core.control

import com.open360.core.protocol.ProtoField
import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
import com.open360.core.protocol.WireType

/**
 * Request bodies and reply parsers for the camera's settings and shooting parameters:
 *
 * - GET_OPTIONS (8): `{ repeated option_types = 1; }`, answered `{ repeated option_types = 1; Options value = 2; }`
 * - SET_OPTIONS (7): `{ repeated option_types = 1; Options value = 2; }`, answered `{ repeated option_types = 1; }`
 * - GET_PHOTOGRAPHY_OPTIONS (10): `{ repeated option_types = 1; function_mode = 2; }`, answered
 *   `{ repeated option_types = 1; PhotographyOptions value = 2; function_mode = 3; }`
 * - SET_PHOTOGRAPHY_OPTIONS (9): `{ repeated option_types = 1; PhotographyOptions value = 2; function_mode = 3; }`,
 *   answered `{ repeated success_types = 1; }`
 * - GET_TIMELAPSE_OPTIONS (17): `{ mode = 1; }`, answered `{ TimelapseOptions timelapse_options = 1; }`
 * - SET_TIMELAPSE_OPTIONS (18): `{ TimelapseOptions timelapse_options = 1; mode = 2; }`, answered empty.
 *   TimelapseOptions is `{ duration = 1; lapseTime = 2; output_type = 3; accelerate_fequency = 4; }`
 *
 * Inside Options and PhotographyOptions a value's field number is its type, so one table-driven
 * codec serves both. The type lists are written packed, except in SET_OPTIONS, where one field
 * each matches what the camera has accepted; replies list them one field each.
 */
object CameraOptionCodec {

    const val CMD_SET_OPTIONS = 7
    const val CMD_GET_OPTIONS = 8
    const val CMD_SET_PHOTOGRAPHY_OPTIONS = 9
    const val CMD_GET_PHOTOGRAPHY_OPTIONS = 10
    const val CMD_GET_TIMELAPSE_OPTIONS = 17
    const val CMD_SET_TIMELAPSE_OPTIONS = 18
    const val CMD_SET_ZOOM = 170
    const val CMD_GET_ZOOM = 171

    // Estimated worst-case bytes of a value in a reply, besides its tag. Varints of up to
    // 64 bits take 10 bytes; non-negative enums and sint32 values take 5 at most. Text and
    // messages have no bound in the protocol, so these are allowances, not measured maxima: a
    // length byte and 64 bytes of text, a length byte and 48 bytes of message.
    private const val BOOL_VALUE_BYTES = 1
    private const val ENUM_VALUE_BYTES = 5
    private const val VARINT64_VALUE_BYTES = 10
    private const val SINT_VALUE_BYTES = 5
    private const val DOUBLE_VALUE_BYTES = 8
    private const val TEXT_VALUE_BYTES = 1 + 64
    private const val MESSAGE_VALUE_BYTES = 1 + 48

    // A reply's own fields: the value message's tag and length and the function mode
    private const val REPLY_FIXED_BYTES = 8

    // Each reply is planned to stay this far inside the link's limit
    private const val REPLY_BUDGET_PERCENT = 75

    fun getOptionsRequest(types: List<Int>): ByteArray =
        ProtoWriter().packedVarints(1, types.map { it.toLong() }).toByteArray()

    /** Null when [value] does not fit [spec]'s kind, or [spec] is a repeated field. */
    fun setOptionRequest(spec: ParameterSpec, value: CameraValue): ByteArray? {
        val valueBody = encodeValue(spec, value) ?: return null
        return ProtoWriter()
            .varint(1, spec.type.toLong())
            .bytes(2, valueBody)
            .toByteArray()
    }

    /** What the camera reports for each of [specs] it answered; null when the reply is malformed. */
    fun parseOptionsReply(body: ByteArray, specs: List<ParameterSpec>): Map<ParameterSpec, CameraValue>? =
        parseValuesReply(body, specs)

    /** The option types the camera says it took; null when the reply is malformed. */
    fun parseSetOptionsReply(body: ByteArray): List<Int>? = parseTypeList(body)

    fun getShootingParametersRequest(functionMode: Int, types: List<Int>): ByteArray =
        ProtoWriter()
            .packedVarints(1, types.map { it.toLong() })
            .varint(2, functionMode.toLong())
            .toByteArray()

    /** Null when [value] does not fit [spec]'s kind, or [spec] is a repeated field. */
    fun setShootingParameterRequest(functionMode: Int, spec: ParameterSpec, value: CameraValue): ByteArray? {
        val valueBody = encodeValue(spec, value) ?: return null
        return ProtoWriter()
            .packedVarints(1, listOf(spec.type.toLong()))
            .bytes(2, valueBody)
            .varint(3, functionMode.toLong())
            .toByteArray()
    }

    /** What the camera reports for each of [specs] it answered; null when the reply is malformed. */
    fun parseShootingParametersReply(body: ByteArray, specs: List<ParameterSpec>): Map<ParameterSpec, CameraValue>? =
        parseValuesReply(body, specs)

    /** The types under success_types; null when the reply is malformed. */
    fun parseSetShootingParameterReply(body: ByteArray): List<Int>? = parseTypeList(body)

    /** [timelapseMode] is 1 for Timelapse and 2 for Interval Photo (TimelapseMode). */
    fun getTimelapseOptionsRequest(timelapseMode: Int): ByteArray =
        ProtoWriter().varint(1, timelapseMode.toLong()).toByteArray()

    /**
     * Sets only the interval (lapseTime, milliseconds). The other fields are left out, which the
     * camera took as no change: a Timelapse's duration and output type read the same after it.
     */
    fun setTimelapseIntervalRequest(timelapseMode: Int, intervalMs: Int): ByteArray =
        ProtoWriter()
            .message(1) { varint(2, intervalMs.toLong()) }
            .varint(2, timelapseMode.toLong())
            .toByteArray()

    /** The lowest zoom the camera takes: 100 is 1x. Below it the value it keeps is not the one sent (50 read back as 65586). */
    const val ZOOM_NONE = 100

    /** SetZoom: `{ zoom = 1; }`, in hundredths, answered empty. */
    fun setZoomRequest(zoom: Int): ByteArray = ProtoWriter().varint(1, zoom.toLong()).toByteArray()

    /** GetZoomResp: `{ zoom = 1; }`. Null when the body is malformed or holds no zoom. */
    fun parseZoomReply(body: ByteArray): Int? {
        val fields = ProtoReader.parse(body) ?: return null
        val zoom = ProtoReader.first(fields, 1)?.takeIf { it.wireType == WireType.VARINT }?.numeric ?: return null
        return zoom.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
    }

    /** The interval in milliseconds, 0 when the camera names none; null when the reply is malformed. */
    fun parseTimelapseIntervalReply(body: ByteArray): Int? {
        val fields = ProtoReader.parse(body) ?: return null
        val parts = ProtoReader.all(fields, 1)
        if (parts.any { it.wireType != WireType.LEN }) return null
        val options = ProtoReader.parse(parts.fold(ByteArray(0)) { acc, part -> acc + part.bytes }) ?: return null
        val interval = ProtoReader.all(options, 2).lastOrNull() ?: return 0
        if (interval.wireType != WireType.VARINT || interval.numeric !in 0..Int.MAX_VALUE) return null
        return interval.numeric.toInt()
    }

    /**
     * Splits a read of [specs] into requests. With no limit it is one request. With one, a
     * repeated field, whose reply has no bound, is left out, and the rest are packed in order so
     * that each reply's estimated worst case stays within 75% of the limit. A spec too large for
     * that on its own still gets a request of its own.
     */
    fun planReads(specs: List<ParameterSpec>, maxReplyBodyBytes: Int?): List<List<ParameterSpec>> {
        if (specs.isEmpty()) return emptyList()
        if (maxReplyBodyBytes == null) return listOf(specs)
        val budget = maxReplyBodyBytes.coerceAtLeast(0) * REPLY_BUDGET_PERCENT / 100
        val groups = ArrayList<List<ParameterSpec>>()
        var current = ArrayList<ParameterSpec>()
        var used = REPLY_FIXED_BYTES
        for (spec in specs) {
            if (spec.unbounded) continue
            val size = estimatedReplyBytes(spec)
            if (current.isNotEmpty() && used + size > budget) {
                groups.add(current)
                current = ArrayList()
                used = REPLY_FIXED_BYTES
            }
            current.add(spec)
            used += size
        }
        if (current.isNotEmpty()) groups.add(current)
        return groups
    }

    /** The worst-case reply size estimated for a group: [REPLY_FIXED_BYTES] plus each spec's share. */
    fun estimatedReplyBytes(group: List<ParameterSpec>): Int =
        REPLY_FIXED_BYTES + group.sumOf { estimatedReplyBytes(it) }

    // A spec's share of a reply: its entry in the type list (a tag byte and the type) and its
    // value field (a tag and the value)
    private fun estimatedReplyBytes(spec: ParameterSpec): Int {
        val listEntry = 1 + ProtoWriter.varintSize(spec.type.toLong())
        val tag = ProtoWriter.varintSize(spec.type.toLong() shl 3)
        val value = when (spec.kind) {
            ValueKind.BOOL -> BOOL_VALUE_BYTES
            ValueKind.ENUM -> ENUM_VALUE_BYTES
            ValueKind.UINT, ValueKind.INT -> VARINT64_VALUE_BYTES
            ValueKind.SINT -> SINT_VALUE_BYTES
            ValueKind.DOUBLE -> DOUBLE_VALUE_BYTES
            ValueKind.TEXT -> TEXT_VALUE_BYTES
            ValueKind.MESSAGE -> MESSAGE_VALUE_BYTES
        }
        return listEntry + tag + value
    }

    /** A value message holding [value] as [spec]'s field, or null when it does not fit. */
    private fun encodeValue(spec: ParameterSpec, value: CameraValue): ByteArray? {
        if (spec.unbounded) return null
        val w = ProtoWriter()
        val field = spec.type
        when (spec.kind) {
            ValueKind.BOOL -> w.bool(field, (value as? CameraValue.Flag ?: return null).on)
            ValueKind.UINT -> {
                // uint32 and uint64 are not told apart; a uint64 above Long.MAX_VALUE is not offered
                val v = (value as? CameraValue.Number ?: return null).value
                if (v < 0) return null
                w.varint(field, v)
            }
            ValueKind.INT -> w.varint(field, (value as? CameraValue.Number ?: return null).value)
            ValueKind.SINT -> {
                val v = (value as? CameraValue.Number ?: return null).value
                if (v !in Int.MIN_VALUE..Int.MAX_VALUE) return null
                w.sint32(field, v.toInt())
            }
            ValueKind.ENUM -> {
                val v = (value as? CameraValue.Number ?: return null).value
                if (v !in Int.MIN_VALUE..Int.MAX_VALUE) return null
                w.varint(field, v)
            }
            ValueKind.DOUBLE -> w.double(field, (value as? CameraValue.Real ?: return null).value)
            ValueKind.TEXT -> w.string(field, (value as? CameraValue.Text ?: return null).value)
            ValueKind.MESSAGE -> w.bytes(field, (value as? CameraValue.Message ?: return null).bytes)
        }
        return w.toByteArray()
    }

    private fun parseTypeList(body: ByteArray): List<Int>? {
        val fields = ProtoReader.parse(body) ?: return null
        return toTypes(ProtoReader.repeatedVarints(fields, 1) ?: return null)
    }

    private fun toTypes(values: List<Long>): List<Int>? =
        values.map { if (it in 0..Int.MAX_VALUE) it.toInt() else return null }

    /**
     * A type the reply lists is answered: with its field, or with none for the kind's zero. A
     * type it does not list was not answered and is left out, and so is one whose value field
     * has another wire type than its kind, so that one odd field does not lose the rest.
     */
    private fun parseValuesReply(body: ByteArray, specs: List<ParameterSpec>): Map<ParameterSpec, CameraValue>? {
        val fields = ProtoReader.parse(body) ?: return null
        val listed = toTypes(ProtoReader.repeatedVarints(fields, 1) ?: return null)?.toSet() ?: return null
        // Occurrences of an embedded message are merged, which for its body is concatenation
        val valueParts = ProtoReader.all(fields, 2)
        if (valueParts.any { it.wireType != WireType.LEN }) return null
        val valueBody = valueParts.fold(ByteArray(0)) { acc, part -> acc + part.bytes }
        val valueFields = ProtoReader.parse(valueBody) ?: return null

        val result = LinkedHashMap<ParameterSpec, CameraValue>()
        for (spec in specs) {
            if (spec.type !in listed) continue
            result[spec] = decodeValue(spec, ProtoReader.all(valueFields, spec.type)) ?: continue
        }
        return result
    }

    private fun decodeValue(spec: ParameterSpec, occurrences: List<ProtoField>): CameraValue? {
        val wanted = when (spec.kind) {
            ValueKind.BOOL, ValueKind.UINT, ValueKind.INT, ValueKind.SINT, ValueKind.ENUM -> WireType.VARINT
            ValueKind.DOUBLE -> WireType.FIXED64
            ValueKind.TEXT, ValueKind.MESSAGE -> WireType.LEN
        }
        if (occurrences.any { it.wireType != wanted }) return null
        // A scalar written more than once takes its last value
        val last = occurrences.lastOrNull()
        return when (spec.kind) {
            ValueKind.BOOL -> CameraValue.Flag((last?.numeric ?: 0L) != 0L)
            ValueKind.UINT, ValueKind.INT, ValueKind.ENUM -> CameraValue.Number(last?.numeric ?: 0L)
            ValueKind.SINT -> CameraValue.Number(ProtoReader.zigzagDecode32(last?.numeric ?: 0L))
            ValueKind.DOUBLE -> CameraValue.Real(last?.double ?: 0.0)
            ValueKind.TEXT -> CameraValue.Text(last?.bytes?.toString(Charsets.UTF_8) ?: "")
            ValueKind.MESSAGE ->
                if (spec.unbounded) {
                    // Every entry kept as its own field, so the body still lists them apart
                    val w = ProtoWriter()
                    for (o in occurrences) w.bytes(spec.type, o.bytes)
                    CameraValue.Message(w.toByteArray())
                } else {
                    CameraValue.Message(occurrences.fold(ByteArray(0)) { acc, o -> acc + o.bytes })
                }
        }
    }
}
