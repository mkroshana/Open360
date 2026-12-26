package com.open360.core.protocol

import java.io.ByteArrayOutputStream

/** Protobuf wire types used by the camera's messages. Groups (3 and 4) are not used. */
object WireType {
    const val VARINT = 0
    const val FIXED64 = 1
    const val LEN = 2
    const val FIXED32 = 5
}

/**
 * Writes a protobuf body field by field, in the order the calls are made. Every value is written,
 * zero included: the camera writes zeros explicitly in its replies and takes them in a set.
 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    private fun rawVarint(value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    private fun tag(field: Int, wireType: Int) {
        require(field in 1..MAX_FIELD_NUMBER) { "Field number $field is out of range" }
        rawVarint(((field.toLong()) shl 3) or wireType.toLong())
    }

    private fun rawFixed64(value: Long) {
        for (i in 0 until 8) out.write(((value ushr (8 * i)) and 0xFF).toInt())
    }

    /** A varint field. A negative value takes ten bytes, as int32 and int64 are written. */
    fun varint(field: Int, value: Long): ProtoWriter = apply {
        tag(field, WireType.VARINT)
        rawVarint(value)
    }

    fun bool(field: Int, value: Boolean): ProtoWriter = varint(field, if (value) 1L else 0L)

    fun sint32(field: Int, value: Int): ProtoWriter = varint(field, zigzag32(value).toLong() and 0xFFFFFFFFL)

    fun sint64(field: Int, value: Long): ProtoWriter = varint(field, zigzag64(value))

    fun fixed64(field: Int, value: Long): ProtoWriter = apply {
        tag(field, WireType.FIXED64)
        rawFixed64(value)
    }

    fun double(field: Int, value: Double): ProtoWriter = fixed64(field, value.toRawBits())

    fun fixed32(field: Int, value: Int): ProtoWriter = apply {
        tag(field, WireType.FIXED32)
        for (i in 0 until 4) out.write((value ushr (8 * i)) and 0xFF)
    }

    fun bytes(field: Int, value: ByteArray): ProtoWriter = apply {
        tag(field, WireType.LEN)
        rawVarint(value.size.toLong())
        out.write(value, 0, value.size)
    }

    fun string(field: Int, value: String): ProtoWriter = bytes(field, value.toByteArray(Charsets.UTF_8))

    /** A nested message, written by [block] into a writer of its own. */
    fun message(field: Int, block: ProtoWriter.() -> Unit): ProtoWriter =
        bytes(field, ProtoWriter().apply(block).toByteArray())

    /** A repeated varint field written packed. Nothing is written for an empty list. */
    fun packedVarints(field: Int, values: List<Long>): ProtoWriter = apply {
        if (values.isEmpty()) return@apply
        val inner = ProtoWriter()
        for (v in values) inner.rawVarint(v)
        bytes(field, inner.toByteArray())
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    companion object {
        const val MAX_FIELD_NUMBER = (1 shl 29) - 1

        fun zigzag32(value: Int): Int = (value shl 1) xor (value shr 31)
        fun zigzag64(value: Long): Long = (value shl 1) xor (value shr 63)

        /** How many bytes [value] takes as a varint. */
        fun varintSize(value: Long): Int {
            var v = value
            var size = 1
            while (v and 0x7FL.inv() != 0L) {
                v = v ushr 7
                size++
            }
            return size
        }

        /** Encodes [value] as a protobuf varint, without a field tag. */
        fun encodeVarint(value: Long): ByteArray {
            val out = ByteArray(varintSize(value))
            var v = value
            var i = 0
            while (v and 0x7FL.inv() != 0L) {
                out[i++] = ((v and 0x7F) or 0x80).toByte()
                v = v ushr 7
            }
            out[i] = v.toByte()
            return out
        }
    }
}

/**
 * One field of a protobuf body. [numeric] holds a varint or fixed64 value as read, or a fixed32
 * value in its low 32 bits; [bytes] holds a length-delimited value and is empty otherwise.
 * [valueStart] and [valueEnd] mark the value's own bytes in the body (after the tag, and for LEN
 * after the length varint), or -1 when constructed outside [ProtoReader.parse].
 */
class ProtoField(
    val number: Int,
    val wireType: Int,
    val numeric: Long,
    val bytes: ByteArray,
    val valueStart: Int = -1,
    val valueEnd: Int = -1
) {
    val fixed32: Int get() = numeric.toInt()
    val double: Double get() = Double.fromBits(numeric)
}

/**
 * Reads protobuf bodies sent by the camera. Camera data is untrusted, so every length is checked
 * against the buffer and anything malformed or cut short reads as null, never as part of a body.
 */
object ProtoReader {

    private class Cursor(val data: ByteArray, var pos: Int, val end: Int)

    private fun readVarint(c: Cursor): Long? {
        var result = 0L
        var shift = 0
        while (shift < 70) {
            if (c.pos >= c.end) return null
            val b = c.data[c.pos++].toInt() and 0xFF
            // The tenth byte may only carry the top bit of a 64-bit value
            if (shift == 63 && b > 1) return null
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
        return null
    }

    private fun readLittleEndian(c: Cursor, count: Int): Long? {
        if (c.end - c.pos < count) return null
        var v = 0L
        for (i in 0 until count) v = v or ((c.data[c.pos + i].toLong() and 0xFF) shl (8 * i))
        c.pos += count
        return v
    }

    /** The fields of [body] in the order they appear, or null when it is not a whole, valid body. */
    fun parse(body: ByteArray): List<ProtoField>? {
        val c = Cursor(body, 0, body.size)
        val fields = ArrayList<ProtoField>()
        while (c.pos < c.end) {
            val key = readVarint(c) ?: return null
            if (key < 0 || (key ushr 3) > ProtoWriter.MAX_FIELD_NUMBER) return null
            val number = (key ushr 3).toInt()
            if (number == 0) return null
            val wireType = (key and 0x7).toInt()
            val field = when (wireType) {
                WireType.VARINT -> {
                    val start = c.pos
                    ProtoField(number, wireType, readVarint(c) ?: return null, EMPTY, start, c.pos)
                }
                WireType.FIXED64 -> {
                    val start = c.pos
                    ProtoField(number, wireType, readLittleEndian(c, 8) ?: return null, EMPTY, start, c.pos)
                }
                WireType.FIXED32 -> {
                    val start = c.pos
                    ProtoField(number, wireType, readLittleEndian(c, 4) ?: return null, EMPTY, start, c.pos)
                }
                WireType.LEN -> {
                    val length = readVarint(c) ?: return null
                    if (length < 0 || length > (c.end - c.pos).toLong()) return null
                    val start = c.pos
                    val value = body.copyOfRange(start, start + length.toInt())
                    c.pos += length.toInt()
                    ProtoField(number, wireType, 0L, value, start, c.pos)
                }
                else -> return null
            }
            fields.add(field)
        }
        return fields
    }

    fun first(fields: List<ProtoField>, number: Int): ProtoField? = fields.firstOrNull { it.number == number }

    fun all(fields: List<ProtoField>, number: Int): List<ProtoField> = fields.filter { it.number == number }

    /**
     * The values of a repeated varint field, written packed or one field each (the camera sends
     * them one field each in its replies), in order. Null when an entry is malformed.
     */
    fun repeatedVarints(fields: List<ProtoField>, number: Int): List<Long>? {
        val values = ArrayList<Long>()
        for (field in fields) {
            if (field.number != number) continue
            when (field.wireType) {
                WireType.VARINT -> values.add(field.numeric)
                WireType.LEN -> {
                    val c = Cursor(field.bytes, 0, field.bytes.size)
                    while (c.pos < c.end) values.add(readVarint(c) ?: return null)
                }
                else -> return null
            }
        }
        return values
    }

    fun zigzagDecode32(value: Long): Long {
        val n = value.toInt()
        return ((n ushr 1) xor -(n and 1)).toLong()
    }

    fun zigzagDecode64(value: Long): Long = (value ushr 1) xor -(value and 1)

    private val EMPTY = ByteArray(0)
}
