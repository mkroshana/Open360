package com.open360.core.control

import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
import com.open360.core.protocol.WireType

/** How a setting's value is carried: the protobuf type of its field. */
enum class ValueKind { BOOL, UINT, INT, SINT, ENUM, DOUBLE, TEXT, MESSAGE }

/** A setting's value as the camera reports it or as it is sent. */
sealed interface CameraValue {
    data class Flag(val on: Boolean) : CameraValue

    /** UINT, INT, SINT and ENUM. A uint64 above Long.MAX_VALUE reads as negative. */
    data class Number(val value: Long) : CameraValue

    data class Real(val value: Double) : CameraValue

    data class Text(val value: String) : CameraValue

    /**
     * A nested message as its protobuf body. For a repeated message field (an unbounded spec)
     * the body holds every entry as its own field, numbered as the setting's type.
     */
    class Message(val bytes: ByteArray) : CameraValue {
        override fun equals(other: Any?): Boolean = other is Message && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
        override fun toString(): String = "Message(${bytes.joinToString("") { "%02x".format(it) }})"
    }
}

/**
 * [type] is the option or shooting-parameter type, which is also its field number in the value
 * message. [unbounded] marks a repeated field, whose reply has no size limit.
 */
data class ParameterSpec(val type: Int, val name: String, val kind: ValueKind, val unbounded: Boolean = false)

/**
 * ExposureOptions { Program program = 1; uint32 iso = 2; double shutter_speed = 3; }, the value
 * of shooting parameters 20 (still_exposure) and 21 (video_exposure). The camera writes all
 * three, zeros included, and so does [toValue].
 */
data class ExposureSetting(val program: Int, val iso: Int, val shutterSeconds: Double) {

    fun toValue(): CameraValue.Message = CameraValue.Message(
        ProtoWriter()
            .varint(1, program.toLong())
            .varint(2, iso.toLong() and 0xFFFFFFFFL)
            .double(3, shutterSeconds)
            .toByteArray()
    )

    companion object {
        /** Null when the body is malformed or a field has another wire type. */
        fun from(value: CameraValue.Message): ExposureSetting? {
            val fields = ProtoReader.parse(value.bytes) ?: return null
            var program = 0L
            var iso = 0L
            var shutter = 0.0
            for (field in fields) {
                when (field.number) {
                    1 -> if (field.wireType == WireType.VARINT) program = field.numeric else return null
                    2 -> if (field.wireType == WireType.VARINT) iso = field.numeric else return null
                    3 -> if (field.wireType == WireType.FIXED64) shutter = field.double else return null
                }
            }
            if (program !in Int.MIN_VALUE..Int.MAX_VALUE || iso !in 0..0xFFFFFFFFL) return null
            return ExposureSetting(program.toInt(), iso.toInt(), shutter)
        }
    }
}
