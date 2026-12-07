/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.coding

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Decoding and encoding of coding values, on hand-made data (no BMW file needed). */
class CodingModuleTest {

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private val blocks = listOf(
        CodingBlock(BlockKind.Manufacturer, 0, 0, 2, "Type"),
        CodingBlock(BlockKind.Coding, 1, 0, 6, "Features"),
        CodingBlock(BlockKind.Coding, 2, 0, 4, "Table"),
    )

    // block 1: bits 6-4 of byte 0 = 3-bit choice; byte 1 bit 3 = on/off; bytes 2-3 a word (mask FF80)
    private val threeBits = CodingParameter.Choice(10, CodingLocation(1, 0, 1, listOf(0x70)), null, listOf(CodingOption(1, b(0)), CodingOption(2, b(1)), CodingOption(3, b(5))), false)
    private val onOff = CodingParameter.Choice(11, CodingLocation(1, 1, 1, listOf(0x08)), null, listOf(CodingOption(4, b(0)), CodingOption(5, b(1))), false)
    private val word = CodingParameter.Choice(12, CodingLocation(1, 2, 2, listOf(0xFF, 0x80)), null, listOf(CodingOption(6, b(0, 10)), CodingOption(7, b(1, 0x2C))), false)
    private val table = CodingParameter.Choice(13, CodingLocation(2, 0, 4, listOf(0xFF)), null, listOf(CodingOption(8, b(1, 2, 3, 4))), false)
    private val kombiType = CodingParameter.Choice(14, CodingLocation(0, 0, 1, listOf(0x80)), null, listOf(CodingOption(9, b(0)), CodingOption(10, b(1))), false)
    private val number = CodingParameter.Direct(15, CodingLocation(1, 4, 1, listOf(0xFF)), null, listOf(CodingOperation('-', 0x30)), 'a')

    private fun module(order: MemoryOrder = MemoryOrder.WordMsb) =
        CodingModule("TEST.C07", listOf(7), order, true, emptyList(), blocks, listOf(threeBits, onOff, word, table, kombiType, number), emptyList(), emptyList())

    private val data = mapOf(
        "B0" to b(0x80, 0xFF),
        "B1" to b(0x5A, 0x08, 0x05, 0x00, 0x37, 0x70), // 0x5A: bits 6-4 = 101 = 5; 0x0500 & FF80 >> 7 = 10
        "B2" to b(1, 2, 3, 4),
    )

    @Test
    fun `values are the masked bits shifted down`() {
        val values = module().decode(data)
        assertEquals(3, (values[0] as CodingModule.Value.Chosen).option?.pswId, "0x5A bits 6-4 = 5")
        assertEquals(5, (values[1] as CodingModule.Value.Chosen).option?.pswId)
        assertEquals(6, (values[2] as CodingModule.Value.Chosen).option?.pswId, "word 0x0500, mask 0xFF80: 10")
        assertEquals(8, (values[3] as CodingModule.Value.Chosen).option?.pswId)
        assertEquals(10, (values[4] as CodingModule.Value.Chosen).option?.pswId)
        assertEquals(7L, (values[5] as CodingModule.Value.Plain).number, "'7' - 0x30")
    }

    @Test
    fun `a value outside the options is reported as such`() {
        val v = module().decode(data + ("B1" to b(0x2A, 0, 0, 0, 0, 0)))[0] as CodingModule.Value.Chosen
        assertNull(v.option, "0x2A bits 6-4 = 2: no option")
        assertArrayEquals(b(0x20), v.raw)
    }

    @Test
    fun `encoding changes only the bits of the parameter`() {
        val m = module()
        val out = m.encode(data, threeBits, b(1))
        assertArrayEquals(b(0x1A, 0x08, 0x05, 0x00, 0x37, 0x70), out["B1"], "bits 6-4 = 001, the rest kept")
        val out2 = m.encode(out, word, b(1, 0x2C))
        assertArrayEquals(b(0x1A, 0x08, 0x96, 0x00, 0x37, 0x70), out2["B1"], "0x012C << 7 = 0x9600")
        assertEquals(7, (m.decode(out2)[2] as CodingModule.Value.Chosen).option?.pswId)
        assertArrayEquals(data["B2"], out2["B2"])
        assertThrows<IllegalArgumentException> { m.encode(data, onOff, b(2)) }
    }

    @Test
    fun `little endian words`() {
        val m = module(MemoryOrder.WordLsb)
        // LSB first: bytes 05 00 are the word 0x0005; mask bytes FF 80 are 0x80FF
        val v = m.decode(data)[2] as CodingModule.Value.Chosen
        assertArrayEquals(b(0, 5), v.unpacked)
    }

    @Test
    fun `direct values from a typed number`() {
        val m = module()
        assertArrayEquals(b(0x39), m.directBytes(number, 9), "9 + 0x30")
        assertNull(m.directBytes(number, 300), "does not fit one byte")
    }

    @Test
    fun `the write plan keeps to the parameters of coding blocks`() {
        val m = module()
        val changed = m.encode(data, onOff, b(0))
        val plan = CodingPlan.of(m, data, changed)
        assertEquals(1, plan.changes.size)
        assertEquals(listOf(1), plan.changes[0].changedBytes)
        assertTrue(CodingPlan.of(m, data, data).isEmpty)

        val outside = data + ("B1" to b(0x5B, 0x08, 0x05, 0x00, 0x37, 0x70)) // bit 0 of byte 0 belongs to no parameter
        assertThrows<CodingRefused> { CodingPlan.of(m, data, outside) }
        assertEquals(1, CodingPlan.of(m, data, outside, restore = true).changes.size, "a restore writes the saved block as it was")

        val manufacturer = m.encode(data, kombiType, b(0))
        assertThrows<CodingRefused> { CodingPlan.of(m, data, manufacturer) }
        assertThrows<CodingRefused> { CodingPlan.of(m, data, data + ("B2" to b(1, 2, 3))) }

        val free = CodingModule("F.C01", listOf(1), MemoryOrder.Byte, false, emptyList(), blocks, listOf(onOff), emptyList(), emptyList())
        assertThrows<CodingRefused> { CodingPlan.of(free, data, changed) }
    }

    @Test
    fun `verification of the coding read again after a write`() {
        val m = module()
        val after = m.encode(data, onOff, b(0)) // B1 byte 1: 0x08 -> 0x00
        val plan = CodingPlan.of(m, data, after)
        val good = plan.verify(CodingRead(m, after, emptyMap()))
        assertTrue(good.ok, good.problems.toString())
        assertEquals(3, good.blocksChecked)
        assertEquals(listOf<CodingParameter>(onOff), good.changed)

        // the parameter did not take its new value
        val notWritten = plan.verify(CodingRead(m, data, emptyMap()))
        assertEquals(onOff, notWritten.problems.single().parameter)
        // a block that was not written changed
        val other = plan.verify(CodingRead(m, after + ("B2" to b(1, 2, 3, 5)), emptyMap()))
        assertEquals("Table", other.problems.single().block.name)
        assertEquals(null, other.problems.single().parameter)
        // a block not read again
        val missing = plan.verify(CodingRead(m, after - "B0", mapOf("B0" to "no answer")))
        assertEquals("Type", missing.problems.single().block.name)

        // a checksum the ECU computes (here: the direct value at byte 4) is not compared
        val withSum = CodingPlan.of(m, data, after, computedFsw = setOf(number.fswId))
        val recomputed = after + ("B1" to after["B1"]!!.copyOf().also { it[4] = 0x7E })
        val v = withSum.verify(CodingRead(m, recomputed, emptyMap()))
        assertTrue(v.ok, v.problems.toString())
        assertEquals(listOf<CodingParameter>(number), v.recomputed)
        assertTrue(plan.verify(CodingRead(m, recomputed, emptyMap())).problems.any { it.parameter == number }, "compared when not declared computed")
    }

    @Test
    fun `coding buffer of a block`() {
        val buf = CodingBuffer.build(module(), blocks[1], b(1, 2, 3, 4, 5, 6))
        assertEquals("01 02 01 01 00 00 00 00 00 00 00 00 00 06 00 03 00 00 01 00 00 01 02 03 04 05 06 03", buf.hex())
        assertArrayEquals(b(1, 2, 3, 4, 5, 6), CodingBuffer.data(buf, blocks[1]))
        assertEquals(0x0C, CodingModule.indexOfFileName("KMB_R50.C0C"))
        assertNull(CodingModule.indexOfFileName("R50ZST.000"))
    }

    @Test
    fun `format strings`() {
        val f = NcsFile.parseFormat("{L}LWW{B}(B){B}{B}")
        assertEquals(8, f.size)
        assertEquals(NcsFile.Field.Collection(listOf('B')), f[5])
        assertEquals(2, NcsFile.parseFormat("A{B}{").size, "a format ending mid-modifier")
    }

    @Test
    fun `frames and check bytes`() {
        fun frame(type: Int, vararg payload: Int): ByteArray {
            val head = b(payload.size, type and 0xFF, type shr 8) + b(*payload)
            return head + b(head.fold(0) { x, v -> x xor (v.toInt() and 0xFF) })
        }
        val name = "T".toByteArray() + b(0)
        val file = frame(0x0100, 0, 1, 0, 1, 1, 1, 0x63) +
            frame(0x0300, 0x20, 0, *name.map { it.toInt() }.toIntArray()) +
            frame(0x0400, 'B'.code, '('.code, 'W'.code, ')'.code, 0) +
            frame(0x0500, 'A'.code, ','.code, 'B'.code, 0) +
            frame(0xFF00) +
            frame(0x0020, 7, 2, 0, 0x34, 0x12, 0x78, 0x56)
        val ncs = NcsFile.parse(file)
        val row = ncs.rows.single()
        assertEquals(7, row.int("A"))
        assertEquals(listOf(0x1234, 0x5678), row.ints("B"))
        val bad = file.copyOf().also { it[it.size - 2] = 0 }
        assertThrows<NcsFormatException> { NcsFile.parse(bad) }
    }
}
