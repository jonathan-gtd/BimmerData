/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.reprog

import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceBase
import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObd
import io.github.jonathangtd.bimmerdata.ediabas.EdiabasNet
import io.github.jonathangtd.bimmerdata.ediabas.sim.MiniR50Simulator
import io.github.jonathangtd.bimmerdata.live.CableAccess
import io.github.jonathangtd.bimmerdata.live.CableExecutor
import io.github.jonathangtd.bimmerdata.live.LiveTestData
import io.github.jonathangtd.bimmerdata.live.SgbdDescription
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Image checks of the EMS2000 (no file needed), and the flash read with the real EMS2K.prg in simulation. */
class FlashReaderTest {

    private class DirectCable(val ediabas: EdiabasNet, val iface: EdInterfaceBase) : CableExecutor {
        override suspend fun <T> exclusive(reason: String, block: (CableAccess) -> T): T = block(CableAccess(ediabas, iface) { false })
    }

    /** A made-up EMS2000 image in the tools' order: CRC table at 0x11232, three right sums. */
    private fun ems2000Image(): ByteArray {
        val img = ByteArray(Ems2000Image.Size) { (it * 7 + 3).toByte() }
        fun putWord(at: Int, v: Int) { img[at] = v.toByte(); img[at + 1] = (v shr 8).toByte() }
        fun putPointer(at: Int, address: Int) { putWord(at, address and 0xFFFF); putWord(at + 2, address ushr 16) }
        Ems2000Image.arcTable().forEachIndexed { i, v -> putWord(Ems2000Image.CrcTable + 2 * i, v) }
        // boot: start value at 0x3FE6, range 0x100-0x1FF, sum at 0x3ED4
        putWord(0x3FE6, 0x1234); putPointer(0x3ED8, 0x100); putPointer(0x3EDC, 0x1FF)
        putWord(0x3ED4, Ems2000Image.crc(img, 0x1234, listOf(0x100 to 0x1FF)))
        // program: start value at 0x20000 (pointer at 0x10B9C), 1 range 0x20010-0x2FFFF, sum at 0x10010
        putWord(0x20000, 0xBEEF); putPointer(0x10B9C, 0x20000); putWord(0x10012, 1); putPointer(0x10014, 0x20010); putPointer(0x10018, 0x2FFFF)
        putWord(0x10010, Ems2000Image.crc(img, 0xBEEF, listOf(0x20010 to 0x2FFFF)))
        // calibration: start value at 0x30000 (pointer at 0x10BBC), 1 range 0x70000-0x77EFF, sum at 0x77FE0
        putWord(0x30000, 0x5555); putPointer(0x10BBC, 0x30000); img[0x77FE2] = 1; putPointer(0x77FE4, 0x70000); putPointer(0x77FE8, 0x77EFF)
        putWord(0x77FE0, Ems2000Image.crc(img, 0x5555, listOf(0x70000 to 0x77EFF)))
        return img
    }

    /** The image as READ_MEMORY gives it at 0x70000-0xEFFFF (address order). */
    private fun rawOf(img: ByteArray) = ByteArray(Ems2000Image.Size) { i -> img[((0x70000L + i) % Ems2000Image.Size).toInt()] }

    @Test
    fun `EMS2000 image - order and the three sums`() {
        val img = ems2000Image()
        val check = Ems2000Image.check(rawOf(img))
        assertEquals("modulo", check.order)
        assertArrayEquals(img, check.image)
        assertEquals(listOf("boot", "program", "calibration"), check.sums.map { it.name })
        assertTrue(check.ok, check.sums.toString())

        val bad = rawOf(img).also { it[0x100] = (it[0x100] + 1).toByte() } // a calibration byte (0x70100)
        val c2 = Ems2000Image.check(bad)
        assertFalse(c2.ok)
        assertFalse(c2.sums.single { it.name == "calibration" }.ok)
        assertTrue(c2.sums.single { it.name == "boot" }.ok)

        assertEquals(null, Ems2000Image.check(ByteArray(Ems2000Image.Size)).order, "no CRC table: not an EMS2000 image")
    }

    private class Sim(val sim: MiniR50Simulator, val reader: FlashReader, val profile: MemoryReadProfile)

    private fun sim(): Sim {
        val dir = LiveTestData.ecuDirWith("ems2k.prg")
        val file = dir.listFiles()!!.first { it.name.equals("ems2k.prg", true) }
        val profile = MemoryReadProfile.of("ems2k", SgbdDescription.read(file)!!)
        assertNotNull(profile, "READ_MEMORY of EMS2K.prg")
        val sim = MiniR50Simulator()
        val iface = EdInterfaceObd(sim.kLine(realisticTiming = false))
        val ed = EdiabasNet("EcuPath=${dir.path}")
        ed.edInterfaceClass = iface
        assertTrue(iface.interfaceConnect())
        return Sim(sim, FlashReader(DirectCable(ed, iface)), profile!!)
    }

    @Test
    fun `profile of EMS2K from its documentation`() {
        val s = sim()
        assertEquals(0x70000L, s.profile.flashStart)
        assertEquals(0xEFFFFL, s.profile.flashEnd)
        assertEquals(254, s.profile.maxBlock)
        assertEquals("MEM_DATA", s.profile.result)
        assertTrue(s.profile.isEms2000)
        assertTrue(s.profile.otherRanges.any { it.third.contains("EEPROM") })
    }

    @Test
    fun `blocks read twice, glitches read again, bytes as the ECU holds them`() = runBlocking {
        val s = sim()
        val img = rawOf(ems2000Image())
        s.sim.emsFlash = img
        s.sim.corruptMemoryReads = 2
        val state = FlashReadState(s.profile.flashStart, s.profile.flashStart + 254 * 20 + 99, 254) // 21 blocks, the last one short
        var last: FlashReadProgress? = null
        assertEquals(FlashReadEnd.Complete, s.reader.read(s.profile, state) { last = it })
        assertEquals(21, last!!.done)
        assertTrue(last!!.retries >= 1)
        assertArrayEquals(img.copyOfRange(0, state.size), state.data)
    }

    /** The whole 512 kB (about 8 minutes: the SGBD waits 100 ms between telegrams): BIMMERDATA_LONG_TESTS=1. */
    @Test
    fun `whole flash read, each block twice, then checked`() = runBlocking {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("BIMMERDATA_LONG_TESTS") == "1", "long test")
        val s = sim()
        val img = ems2000Image()
        s.sim.emsFlash = rawOf(img)
        s.sim.corruptMemoryReads = 3 // line glitches: read again
        val state = FlashReadState(s.profile.flashStart, s.profile.flashEnd, s.profile.maxBlock)
        var last: FlashReadProgress? = null
        val t0 = System.nanoTime()
        val end = s.reader.read(s.profile, state) { last = it }
        println("read ${state.size} bytes in ${(System.nanoTime() - t0) / 1_000_000} ms, ${s.sim.memoryReads} reads, retries ${last?.retries}")
        assertEquals(FlashReadEnd.Complete, end)
        assertTrue(state.complete)
        assertEquals(state.blocks, last!!.done)
        assertTrue(last!!.retries >= 1, "the glitches were read again")
        val check = Ems2000Image.check(state.data)
        assertTrue(check.ok, check.sums.toString())
        assertArrayEquals(img, check.image)
    }

    @Test
    fun `refused by the ECU, and a read cut short resumes`() = runBlocking {
        val s = sim()
        s.sim.refuseMemoryRead = true
        val state = FlashReadState(s.profile.flashStart, s.profile.flashStart + 254 * 10 - 1, 254)
        val refused = s.reader.read(s.profile, state) {}
        assertTrue(refused is FlashReadEnd.Refused, refused.toString())
        println("refused: $refused")

        s.sim.refuseMemoryRead = false
        state.done.set(0, 6) // 6 blocks done before the cut
        s.sim.memoryReads = 0
        assertEquals(FlashReadEnd.Complete, s.reader.read(s.profile, state) {})
        assertEquals(4 * 2, s.sim.memoryReads, "only the 4 blocks left, twice each")
    }

    @Test
    fun `memory refused - development session, then SEED_KEY computed by the SGBD`() = runBlocking {
        val s = sim()
        val img = rawOf(ems2000Image())
        s.sim.emsFlash = img
        val range = { FlashReadState(s.profile.flashStart, s.profile.flashStart + 254 * 3 - 1, 254) }

        // the DME wants the development session only
        s.sim.memoryAccess = MiniR50Simulator.MemoryAccess.Session
        val steps1 = ArrayList<FlashReader.AccessStep>()
        val st1 = range()
        assertEquals(FlashReadEnd.Complete, s.reader.readWithAccess(s.profile, st1, { steps1 += it }) {})
        assertEquals(listOf(FlashReader.AccessStep.DevelopmentSession), steps1)

        // the DME wants the security access: the SGBD's SEED_KEY job computes the key, the simulator
        // checks it with the algorithm of ems2k-r50 (checked there on the 65 536 seeds)
        val s2 = sim()
        s2.sim.emsFlash = img
        s2.sim.memoryAccess = MiniR50Simulator.MemoryAccess.Key
        for (seed in listOf(0x5A3C, 0x0001, 0xFFFF, 0x3412)) {
            val s3 = sim()
            s3.sim.emsFlash = img
            s3.sim.memoryAccess = MiniR50Simulator.MemoryAccess.Key
            s3.sim.seed = seed
            val steps = ArrayList<FlashReader.AccessStep>()
            val st = FlashReadState(s3.profile.flashStart, s3.profile.flashStart + 254 - 1, 254)
            assertEquals(FlashReadEnd.Complete, s3.reader.readWithAccess(s3.profile, st, { steps += it }) {}, "seed %04X".format(seed))
            assertEquals(listOf(FlashReader.AccessStep.DevelopmentSession, FlashReader.AccessStep.SecurityAccess), steps)
            assertEquals(0, s3.sim.wrongKeys, "key of the SGBD = key of ems2k-r50 for seed %04X".format(seed))
            assertArrayEquals(img.copyOfRange(0, 254), st.data)
        }

        // a key refused: one try only, reported, not sent again
        s2.sim.rejectKeys = true
        val end = s2.reader.readWithAccess(s2.profile, range(), {}) {}
        assertTrue(end is FlashReadEnd.Refused && end.keyRefused, end.toString())
        assertEquals(1, s2.sim.wrongKeys, "a single key sent")
        println("key refused: $end")
    }

    @Test
    fun `estimated time of a whole EMS2000 read`() {
        val s = FlashReader.estimateSeconds(0x80000, 254)
        println("estimate ${s / 60} min")
        assertTrue(s in 20 * 60..45 * 60, "$s s")
    }
}
