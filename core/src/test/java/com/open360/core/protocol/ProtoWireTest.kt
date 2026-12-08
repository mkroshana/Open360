package com.open360.core.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtoWireTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun writesEachWireKind() {
        assertArrayEquals(hex("0800"), ProtoWriter().varint(1, 0).toByteArray())
        assertArrayEquals(hex("f806ac02"), ProtoWriter().varint(111, 300).toByteArray())
        assertArrayEquals(hex("08ffffffffffffffffff01"), ProtoWriter().varint(1, -1).toByteArray())
        assertArrayEquals(hex("900201"), ProtoWriter().bool(34, true).toByteArray())
        assertArrayEquals(hex("3801"), ProtoWriter().sint32(7, -1).toByteArray())
        assertArrayEquals(hex("3802"), ProtoWriter().sint32(7, 1).toByteArray())
        assertArrayEquals(hex("3803"), ProtoWriter().sint64(7, -2).toByteArray())
        assertArrayEquals(hex("a903000000000000f83f"), ProtoWriter().double(53, 1.5).toByteArray())
        assertArrayEquals(hex("0d78563412"), ProtoWriter().fixed32(1, 0x12345678).toByteArray())
        assertArrayEquals(hex("92030161"), ProtoWriter().string(50, "a").toByteArray())
        assertArrayEquals(hex("0a04211f2b12"), ProtoWriter().packedVarints(1, listOf(33L, 31L, 43L, 18L)).toByteArray())
        assertArrayEquals(ByteArray(0), ProtoWriter().packedVarints(1, emptyList()).toByteArray())
        assertArrayEquals(
            hex("aa010e0803109003197b14ae47e17a843f"),
            ProtoWriter().message(21) { varint(1, 3).varint(2, 400).double(3, 0.01) }.toByteArray()
        )
    }

    @Test
    fun readsFieldsInOrder() {
        val fields = ProtoReader.parse(hex("0821081f1206f80118880202"))!!
        assertEquals(listOf(1, 1, 2), fields.map { it.number })
        assertEquals(listOf(33L, 31L), ProtoReader.repeatedVarints(fields, 1))
        val value = ProtoReader.parse(ProtoReader.first(fields, 2)!!.bytes)!!
        assertEquals(24L, ProtoReader.first(value, 31)!!.numeric)
        assertEquals(2L, ProtoReader.first(value, 33)!!.numeric)
    }

    @Test
    fun readsRepeatedVarintsPackedAndUnpackedAlike() {
        val mixed = ProtoReader.parse(hex("0a020914" + "0855"))!!
        assertEquals(listOf(9L, 20L, 85L), ProtoReader.repeatedVarints(mixed, 1))
        assertEquals(emptyList<Long>(), ProtoReader.repeatedVarints(mixed, 3))
    }

    @Test
    fun readsTheOtherWireKinds() {
        val fields = ProtoReader.parse(hex("a903000000000000f03f" + "0d78563412" + "38ffffffffffffffffff01" + "3801"))!!
        assertEquals(1.0, fields[0].double, 0.0)
        assertEquals(0x12345678, fields[1].fixed32)
        assertEquals(-1L, fields[2].numeric)
        assertEquals(-1L, ProtoReader.zigzagDecode32(fields[3].numeric))
        assertEquals(-2L, ProtoReader.zigzagDecode64(3L))
    }

    @Test
    fun malformedOrTruncatedBodiesReadAsNull() {
        // Cut short in a varint, a fixed64, a length and a length-delimited value
        assertNull(ProtoReader.parse(hex("08")))
        assertNull(ProtoReader.parse(hex("0880")))
        assertNull(ProtoReader.parse(hex("a9030000")))
        assertNull(ProtoReader.parse(hex("0d7856")))
        assertNull(ProtoReader.parse(hex("0a")))
        assertNull(ProtoReader.parse(hex("0a0509")))
        // A length beyond the buffer, and one that overflows
        assertNull(ProtoReader.parse(hex("0aff7f00")))
        assertNull(ProtoReader.parse(hex("0affffffffffffffffff01")))
        // A varint longer than ten bytes
        assertNull(ProtoReader.parse(hex("08ffffffffffffffffffff01")))
        // Field number 0, and the group wire types
        assertNull(ProtoReader.parse(hex("0001")))
        assertNull(ProtoReader.parse(hex("0b")))
        assertNull(ProtoReader.parse(hex("0c")))
        // A wire type that does not exist
        assertNull(ProtoReader.parse(hex("0e01")))
        // A packed list cut short inside
        assertNull(ProtoReader.repeatedVarints(ProtoReader.parse(hex("0a0180"))!!, 1))
        assertEquals(emptyList<ProtoField>(), ProtoReader.parse(ByteArray(0)))
    }

    @Test
    fun randomBytesNeverThrow() {
        val random = java.util.Random(360)
        repeat(5_000) {
            val bytes = ByteArray(random.nextInt(40)).also { random.nextBytes(it) }
            ProtoReader.parse(bytes)?.let { fields -> ProtoReader.repeatedVarints(fields, 1) }
        }
    }
}
