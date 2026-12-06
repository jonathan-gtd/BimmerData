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
import java.io.File
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * Coding read and write of the MINI R50 instrument cluster (KOMBIR50, DS2) and engine (EMS2K) with
 * the real SGBDs and NCS data, against [MiniR50Simulator]: what goes on the K-line, the SafetyGuard,
 * the read back. Needs KOMBIR50.PRG / EMS2K.PRG (BIMMERDATA_ECU_DIR) and the R50 NCS data
 * (BIMMERDATA_NCS_DIR).
 */
class CodingServiceTest {

    /** The whole cable for one test: every operation runs at once on this thread. */
    private class DirectCable(val ediabas: EdiabasNet, val iface: EdInterfaceBase) : CableExecutor {
        override suspend fun <T> exclusive(reason: String, block: (CableAccess) -> T): T = block(CableAccess(ediabas, iface) { false })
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

    private fun fillKombi(sim: MiniR50Simulator, module: CodingModule) {
        sim.codingBlocks.clear()
        module.blocks.forEach { b -> sim.codingBlocks[b.number!!.toInt()] = ByteArray(b.length) { i -> (0x11 * (i + 1) + b.number!!.toInt()).toByte() } }
    }

    @Test
    fun `instrument cluster - read, change one parameter, write, read back`() = runBlocking {
        val s = setup("KMB")
        val service = CodingService(s.cable)
        val ident = service.identify(s.sgbd)
        println("IDENT: index=${ident.codingIndex} ${ident.error ?: ""}")
        assertNotNull(ident.codingIndex, ident.values.toString())
        val ecu = s.ecu
        // the simulator's index has no data file: use the newest one (the jobs do not depend on it)
        val index = ident.codingIndex!!.takeIf { it in ecu.indexes } ?: ecu.indexes.last()
        val module = s.chassis.module(ecu, index)!!
        fillKombi(s.sim, module)
        val read = service.read(s.sgbd, module)
        assertTrue(read.complete, read.errors.toString())
        module.blocks.forEach { b -> assertArrayEquals(s.sim.codingBlocks[b.number!!.toInt()], read.blocks[b.key], b.name) }

        // one on/off parameter of a coding block: flip it
        val words = s.chassis.keywords()
        val values = module.decode(read.blocks)
        val target = values.filterIsInstance<CodingModule.Value.Chosen>().first { v ->
            module.blocks[v.parameter.location.block].kind == BlockKind.Coding && v.option != null && v.parameter.options.size == 2
        }
        val other = target.parameter.options.first { it !== target.option }
        println("change ${words.function(target.parameter.fswId)}: ${target.option?.let { words.value(it.pswId) }} -> ${words.value(other.pswId)}")
        val after = module.encode(read.blocks, target.parameter, other.data)
        val plan = CodingPlan.of(module, read.blocks, after)
        assertEquals(1, plan.changes.size)
        val block = plan.changes.single().block

        // without the coding permission, the interface refuses the write job (Tool32 path)
        val tool32 = runCatching { s.cable.exclusive("t") { a -> a.executeJob(s.sgbd, "C_C_AUFTRAG", CodingBuffer.build(module, block, after[block.key])) } }
        assertTrue(tool32.isFailure, "C_C_AUFTRAG must be blocked outside the coding service")
        assertArrayEquals(read.blocks[block.key], s.sim.codingBlocks[block.number!!.toInt()], "nothing written")
        assertFalse(s.iface.safetyGuard.codingWrite)

        val result = service.write(s.sgbd, plan, UserConfirmation("coding"), ident.codingIndex!!)
        assertEquals(1, result.size)
        assertTrue(result.single().ok, result.single().message)
        assertArrayEquals(after[block.key], s.sim.codingBlocks[block.number!!.toInt()])
        assertFalse(s.iface.safetyGuard.codingWrite, "permission dropped after the job")
        val again = module.decode(service.read(s.sgbd, module).blocks)
        assertEquals(other.pswId, (again[values.indexOf(target)] as CodingModule.Value.Chosen).option?.pswId)
    }

    @Test
    fun `instrument cluster - the data must not have changed since it was read`() = runBlocking {
        val s = setup("KMB")
        val service = CodingService(s.cable)
        val index = service.identify(s.sgbd).codingIndex!!
        val ecu = s.ecu
        val module = s.chassis.module(ecu, ecu.indexes.last())!!
        fillKombi(s.sim, module)
        val read = service.read(s.sgbd, module)
        val p = module.parameters.filterIsInstance<CodingParameter.Choice>().first { module.blocks[it.location.block].kind == BlockKind.Coding && it.options.size == 2 }
        val current = (module.decode(p, read.blocks) as CodingModule.Value.Chosen).unpacked
        val newValue = p.options.map { it.data }.first { !it.contentEquals(current) }
        val plan = CodingPlan.of(module, read.blocks, module.encode(read.blocks, p, newValue))
        val blockNr = plan.changes.single().block.number!!.toInt()
        s.sim.codingBlocks[blockNr] = s.sim.codingBlocks[blockNr]!!.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        val before = s.sim.codingBlocks[blockNr]!!.copyOf()
        val result = service.write(s.sgbd, plan, UserConfirmation("coding"), index)
        assertFalse(result.single().ok)
        assertArrayEquals(before, s.sim.codingBlocks[blockNr], "nothing written")

        // a wrong coding index stops before anything
        assertTrue(runCatching { service.write(s.sgbd, plan, UserConfirmation("coding"), index + 1) }.exceptionOrNull() is CodingRefused)
    }

    @Test
    fun `engine - configuration bytes`() = runBlocking {
        val s = setup("EMS")
        val service = CodingService(s.cable)
        val ecu = s.ecu
        val module = s.chassis.module(ecu, ecu.indexes.last())!!
        val block = module.blocks.single()
        println("${module.fileName}: block ${block.name} ${block.number} ${block.length} bytes, ${module.order}")
        val read = service.read(s.sgbd, module)
        assertTrue(read.complete, read.errors.toString())
        assertArrayEquals(s.sim.emsConfig, read.blocks[block.key])
        val words = s.chassis.keywords()
        module.decode(read.blocks).forEach { v ->
            val text = when (v) {
                is CodingModule.Value.Chosen -> v.option?.let { words.value(it.pswId) } ?: "? ${v.raw.hex()}"
                is CodingModule.Value.Plain -> "${v.number}"
                is CodingModule.Value.Missing -> "-"
            }
            println("  ${words.function(v.parameter.fswId)} = $text")
        }
    }
}
