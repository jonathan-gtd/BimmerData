/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.coding

import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceBase
import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObd
import io.github.jonathangtd.bimmerdata.ediabas.EdiabasNet
import io.github.jonathangtd.bimmerdata.ediabas.sim.MiniR50Simulator
import io.github.jonathangtd.bimmerdata.live.CableAccess
import io.github.jonathangtd.bimmerdata.live.CableExecutor
import io.github.jonathangtd.bimmerdata.live.LiveTestData
import io.github.jonathangtd.bimmerdata.live.vehicle.UserConfirmation
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Coding read and write of the MINI R50 instrument cluster (KOMBIR50 / KOMBI50F, DS2) and engine
 * (EMS2K) with the real SGBDs and NCS data, against [MiniR50Simulator]: one cable operation per
 * read or write, the SafetyGuard, double reads, read back, line glitches and ignored writes.
 * Needs the R50 SGBDs (BIMMERDATA_ECU_DIR) and the R50 NCS data (BIMMERDATA_NCS_DIR).
 */
class CodingServiceTest {

    /** The whole cable for one test: every operation runs at once on this thread, and is counted. */
    private class DirectCable(val ediabas: EdiabasNet, val iface: EdInterfaceBase) : CableExecutor {
        val operations = ArrayList<String>()
        override suspend fun <T> exclusive(reason: String, block: (CableAccess) -> T): T {
            operations += reason
            return block(CableAccess(ediabas, iface) { false })
        }
    }

    private class Setup(val sim: MiniR50Simulator, val iface: EdInterfaceObd, val cable: DirectCable, val chassis: NcsChassis, val ecu: CodableEcu, val sgbd: String)

    /** The ECU of [family] in the R50 data, on the first of its SGBDs found in the ECU folder. */
    private fun setup(family: String): Setup {
        val chassis = NcsData(LiveTestData.ncsDir()).chassisFor("R50")
        val codable = chassis?.ecus()?.firstOrNull { it.family == family }
        assumeTrue(codable != null, "no R50 coding data for $family")
        val dir = File(System.getenv("BIMMERDATA_ECU_DIR") ?: "")
        val sgbd = codable!!.sgbds.firstOrNull { s -> dir.listFiles()?.any { it.name.equals("$s.prg", true) } == true }
        assumeTrue(sgbd != null, "${codable.sgbds} not in BIMMERDATA_ECU_DIR")
        val ecu = LiveTestData.ecuDirWith("$sgbd.prg")
        val sim = MiniR50Simulator()
        val iface = EdInterfaceObd(sim.kLine(realisticTiming = false))
        val ed = EdiabasNet("EcuPath=${ecu.path}")
        ed.edInterfaceClass = iface
        assertTrue(iface.interfaceConnect())
        return Setup(sim, iface, DirectCable(ed, iface), chassis!!, codable, sgbd!!)
    }

    private fun Setup.module(): CodingModule = chassis.module(ecu, ecu.indexes.last())!!

    private fun Setup.fill(module: CodingModule) {
        sim.codingBlocks.clear()
        module.blocks.forEach { b -> sim.codingBlocks[b.number!!.toInt()] = ByteArray(b.length) { i -> (0x11 * (i + 1) + b.number!!.toInt()).toByte() } }
    }

    /** A change of one on/off parameter of a coding block. */
    private fun Setup.planOne(module: CodingModule, read: CodingRead): Pair<CodingPlan, Int> {
        val i = module.parameters.indexOfFirst { p -> p is CodingParameter.Choice && module.blocks[p.location.block].kind == BlockKind.Coding && p.options.size == 2 && (module.decode(p, read.blocks) as CodingModule.Value.Chosen).option != null }
        val p = module.parameters[i] as CodingParameter.Choice
        val now = (module.decode(p, read.blocks) as CodingModule.Value.Chosen).option
        val other = p.options.first { it !== now }
        return CodingPlan.of(module, read.blocks, module.encode(read.blocks, p, other.data)) to other.pswId
    }

    private fun Setup.index(): Int = runBlocking { CodingService(cable).identify(sgbd).codingIndex!! }

    @Test
    fun `instrument cluster - read and write are each one cable operation`() = runBlocking {
        val s = setup("KMB")
        val service = CodingService(s.cable)
        val module = s.module()
        s.fill(module)
        s.cable.operations.clear()
        val r = service.identifyAndRead(s.sgbd) { module }
        assertEquals(1, s.cable.operations.size, "IDENT and every block in one operation: ${s.cable.operations}")
        val read = r.read!!
        assertTrue(read.complete, read.errors.toString())
        module.blocks.forEach { b -> assertArrayEquals(s.sim.codingBlocks[b.number!!.toInt()], read.blocks[b.key], b.name) }

        val (plan, newPsw) = s.planOne(module, read)
        val block = plan.changes.single().block
        // without the coding permission, the interface refuses the write job (Tool32 path)
        val tool32 = runCatching { s.cable.exclusive("t") { a -> a.executeJob(s.sgbd, "C_C_AUFTRAG", CodingBuffer.build(module, block, plan.changes.single().after)) } }
        assertTrue(tool32.isFailure, "C_C_AUFTRAG must be blocked outside the coding service")
        assertArrayEquals(read.blocks[block.key], s.sim.codingBlocks[block.number!!.toInt()], "nothing written")
        assertFalse(s.iface.safetyGuard.codingWrite)

        s.cable.operations.clear()
        val report = service.write(s.sgbd, plan, UserConfirmation("coding"), r.identity.codingIndex!!)
        assertEquals(1, s.cable.operations.size, "checks, write, read back and the final read in one operation")
        assertTrue(report.ok, report.toString())
        assertArrayEquals(plan.changes.single().after, s.sim.codingBlocks[block.number!!.toInt()])
        assertFalse(s.iface.safetyGuard.codingWrite, "permission dropped after the job")
        assertTrue(report.after!!.complete)
        val v = report.verification!!
        assertTrue(v.ok, v.problems.toString())
        assertEquals(module.blocks.size, v.blocksChecked, "every block read again and compared")
        assertEquals(1, v.changed.size)
        val values = module.decode(report.after!!.blocks)
        assertTrue(values.any { (it as? CodingModule.Value.Chosen)?.option?.pswId == newPsw })
        // only the changed block is written: one 09 telegram
        assertTrue(module.blocks.all { b -> b == block || s.sim.codingBlocks[b.number!!.toInt()]!!.contentEquals(read.blocks[b.key]) })
    }

    @Test
    fun `a line glitch is caught by the double read`() = runBlocking {
        val s = setup("KMB")
        val module = s.module()
        s.fill(module)
        s.sim.corruptCodingReads = 1
        val read = CodingService(s.cable).read(s.sgbd, module)
        assertTrue(read.complete, read.errors.toString())
        module.blocks.forEach { b -> assertArrayEquals(s.sim.codingBlocks[b.number!!.toInt()], read.blocks[b.key], b.name) }

        s.sim.corruptCodingReads = 1000
        val bad = CodingService(s.cable).read(s.sgbd, module)
        assertFalse(bad.complete, "always different answers: not read")
    }

    @Test
    fun `nothing is written when the data changed, or the coding index`() = runBlocking {
        val s = setup("KMB")
        val service = CodingService(s.cable)
        val module = s.module()
        s.fill(module)
        val index = s.index()
        val read = service.read(s.sgbd, module)
        val (plan, _) = s.planOne(module, read)
        val nr = plan.changes.single().block.number!!.toInt()
        s.sim.codingBlocks[nr] = s.sim.codingBlocks[nr]!!.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        val before = s.sim.codingBlocks[nr]!!.copyOf()
        val report = service.write(s.sgbd, plan, UserConfirmation("coding"), index)
        assertNotNull(report.refused)
        assertTrue(report.blocks.isEmpty())
        assertArrayEquals(before, s.sim.codingBlocks[nr], "nothing written")

        val wrongIndex = service.write(s.sgbd, plan, UserConfirmation("coding"), index + 1)
        assertTrue(wrongIndex.refused!!.contains("coding index"), wrongIndex.refused)
    }

    @Test
    fun `a write the ECU ignores is tried twice, then reported`() = runBlocking {
        val s = setup("KMB")
        val service = CodingService(s.cable)
        val module = s.module()
        s.fill(module)
        val read = service.read(s.sgbd, module)
        val (plan, _) = s.planOne(module, read)
        s.sim.ignoreCodingWrites = true
        val report = service.write(s.sgbd, plan, UserConfirmation("coding"), s.index())
        assertNull(report.refused)
        assertFalse(report.ok)
        assertTrue(report.blocks.single().message.contains("kept its data"), report.blocks.single().message)
        assertArrayEquals(read.blocks[plan.changes.single().block.key], report.after!!.blocks[plan.changes.single().block.key], "the final read shows the ECU as it is")
        assertFalse(report.verification!!.ok, "the verification says it too")
        assertTrue(report.verification!!.problems.isNotEmpty())
    }

    @Test
    fun `no write over a Bluetooth adapter, nor with the ignition off`() = runBlocking {
        val s = setup("KMB")
        val module = s.module()
        s.fill(module)
        val read = CodingService(s.cable).read(s.sgbd, module)
        val (plan, _) = s.planOne(module, read)
        val nr = plan.changes.single().block.number!!.toInt()
        val before = s.sim.codingBlocks[nr]!!.copyOf()

        // the same ECUs through a Deep OBD Bluetooth adapter: reading works, writing is refused
        val adapter = io.github.jonathangtd.bimmerdata.ediabas.sim.DeepObdAdapterSimulator(s.sim.kLine(realisticTiming = false))
        val bt = EdInterfaceObd(io.github.jonathangtd.bimmerdata.ediabas.deepobd.DeepObdPort(adapter))
        val ed = EdiabasNet("EcuPath=${LiveTestData.ecuDirWith("${s.sgbd}.prg").path}")
        ed.edInterfaceClass = bt
        assertTrue(bt.interfaceConnect())
        val service = CodingService(DirectCable(ed, bt))
        assertTrue(service.read(s.sgbd, module).complete, "reading over Bluetooth")
        val report = service.write(s.sgbd, plan, UserConfirmation("coding"), s.index())
        assertTrue(report.refused!!.contains("K+DCAN"), report.refused)
        assertArrayEquals(before, s.sim.codingBlocks[nr], "nothing written")

        // the cable with the ignition off (DSR low): refused
        val line = s.sim.kLine(realisticTiming = false).also { it.dsrState = false }
        val off = EdInterfaceObd(line)
        val ed2 = EdiabasNet("EcuPath=${LiveTestData.ecuDirWith("${s.sgbd}.prg").path}")
        ed2.edInterfaceClass = off
        assertTrue(off.interfaceConnect())
        val r2 = CodingService(DirectCable(ed2, off)).write(s.sgbd, plan, UserConfirmation("coding"), s.index())
        assertTrue(r2.refused!!.contains("ignition off"), r2.refused)
        assertArrayEquals(before, s.sim.codingBlocks[nr], "nothing written")
    }

    @Test
    fun `engine - configuration bytes`() = runBlocking {
        val s = setup("EMS")
        val service = CodingService(s.cable)
        val module = s.module()
        val block = module.blocks.single()
        println("${module.fileName}: block ${block.name} ${block.number} ${block.length} bytes, ${module.order}")
        val read = service.read(s.sgbd, module)
        assertTrue(read.complete, read.errors.toString())
        assertArrayEquals(s.sim.emsConfig, read.blocks[block.key])
        val words = s.chassis.keywords()
        // change one value: the SGBD computes the CHECKSUM byte itself, the verification leaves it out
        val i = module.parameters.indexOfFirst { p -> p is CodingParameter.Choice && p.options.size >= 2 && (module.decode(p, read.blocks) as CodingModule.Value.Chosen).option != null }
        val p = module.parameters[i] as CodingParameter.Choice
        val now = (module.decode(p, read.blocks) as CodingModule.Value.Chosen).option
        val plan = CodingPlan.of(module, read.blocks, module.encode(read.blocks, p, p.options.first { it !== now }.data), computedFsw = words.computed)
        assertTrue(words.computed.isNotEmpty(), "CHECKSUM keyword")
        val report = service.write(s.sgbd, plan, UserConfirmation("coding"), s.index())
        println("EMS write: ${report.blocks} ${report.verification}")
        assertTrue(report.ok, report.toString())
        assertTrue(report.verification!!.recomputed.isNotEmpty(), "the checksum is listed as recomputed")
        module.decode(report.after!!.blocks).forEach { v ->
            val text = when (v) {
                is CodingModule.Value.Chosen -> v.option?.let { words.value(it.pswId) } ?: "? ${v.raw.hex()}"
                is CodingModule.Value.Plain -> "${v.number}"
                is CodingModule.Value.Missing -> "-"
            }
            println("  ${words.function(v.parameter.fswId)} = $text")
        }
    }

    @Test
    fun `E90 engine MSV70 (KWP2000 on BMW-FAST) - read, change, write, read back`() = runBlocking {
        val chassis = NcsData(LiveTestData.ncsDir()).chassisFor("E90")
        val codable = chassis?.ecusForSgbd("msv70")?.firstOrNull()
        assumeTrue(codable != null, "no E89 coding data for MSV70")
        val ecuDir = LiveTestData.ecuDirWith("msv70.prg")
        val module = chassis!!.module(codable!!, codable.indexes.last())!!
        val sim = io.github.jonathangtd.bimmerdata.ediabas.sim.EcuSimulator()
        module.blocks.forEach { b -> sim.codingData[b.number!!.toInt()] = ByteArray(b.length) { i -> (0x21 * (i + 1)).toByte() } }
        val iface = EdInterfaceObd(io.github.jonathangtd.bimmerdata.ediabas.sim.SimulatedKLine.withEcu(false, respond = sim::respond))
        val ed = EdiabasNet("EcuPath=${ecuDir.path}")
        ed.edInterfaceClass = iface
        assertTrue(iface.interfaceConnect())
        val cable = DirectCable(ed, iface)
        val service = CodingService(cable)
        val r = service.identifyAndRead("msv70") { module }
        val read = r.read!!
        println("${module.fileName}: ${module.blocks.map { "%04X".format(it.number) }} index ${r.identity.codingIndex}")
        assertTrue(read.complete, read.errors.toString())
        module.blocks.forEach { b -> assertArrayEquals(sim.codingData[b.number!!.toInt()], read.blocks[b.key], b.name) }
        val i = module.parameters.indexOfFirst { p -> p is CodingParameter.Choice && module.blocks[p.location.block].kind == BlockKind.Coding && p.options.size >= 2 }
        assumeTrue(i >= 0, "no parameter with a choice")
        val p = module.parameters[i] as CodingParameter.Choice
        val now = module.decode(p, read.blocks) as CodingModule.Value.Chosen
        val other = p.options.first { !it.data.contentEquals(now.unpacked) }
        val plan = CodingPlan.of(module, read.blocks, module.encode(read.blocks, p, other.data))
        val report = service.write("msv70", plan, UserConfirmation("coding"), r.identity.codingIndex!!)
        assertTrue(report.ok, report.toString())
        val block = plan.changes.single().block
        assertArrayEquals(plan.changes.single().after, sim.codingData[block.number!!.toInt()])
        assertEquals(other.pswId, (module.decode(p, report.after!!.blocks) as CodingModule.Value.Chosen).option?.pswId)
    }
}
