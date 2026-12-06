/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.ediabas

import io.github.jonathangtd.bimmerdata.ediabas.deepobd.DeepObdPort
import io.github.jonathangtd.bimmerdata.ediabas.sim.DeepObdAdapterSimulator
import io.github.jonathangtd.bimmerdata.ediabas.sim.MiniR50Simulator
import io.github.jonathangtd.bimmerdata.ediabas.sim.SimulatedKLine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Real MINI R50 jobs (EMS2K.PRG engine, KOMBIR50.PRG instrument cluster, both DS2) through the
 * whole stack: interpreter -> [EdInterfaceObd] (DS2: 9600 8E1, XOR, answer length) -> K+DCAN cable
 * or Deep OBD adapter -> simulated K-line -> [MiniR50Simulator]. Needs both files in
 * BIMMERDATA_ECU_DIR, skipped otherwise.
 */
class Ds2JobExecutionTest {

    private class Stack(val ediabas: EdiabasNet, val line: SimulatedKLine, val sim: MiniR50Simulator, val adapter: DeepObdAdapterSimulator?)

    private fun stack(sgbd: String, bluetooth: Boolean = false): Stack {
        TestEcu.file("$sgbd.prg")
        val sim = MiniR50Simulator()
        val line = sim.kLine()
        val adapter = if (bluetooth) DeepObdAdapterSimulator(line) else null
        val port: SerialPort = if (adapter != null) DeepObdPort(adapter) else line
        val iface = EdInterfaceObd(port)
        val ediabas = TestEcu.ediabas(sgbd)
        ediabas.edInterfaceClass = iface
        assertTrue(iface.interfaceConnect())
        return Stack(ediabas, line, sim, adapter)
    }

    private fun Stack.run(job: String, args: String = ""): List<Map<String, ResultData>> {
        line.requests.clear()
        ediabas.argString = args
        val start = System.nanoTime()
        ediabas.executeJob(job)
        val ms = (System.nanoTime() - start) / 1e6
        val sets = ediabas.resultSets!!
        println("== $job($args) %.1f ms".format(ms))
        line.requestsSnapshot().forEach { println("  sent: ${TestEcu.hex(it)}") }
        assertEquals("OKAY", sets.last()["JOB_STATUS"]?.opData ?: sets[1]["JOB_STATUS"]?.opData, "$job JOB_STATUS")
        assertEquals(0, line.checksumErrors, "XOR checksums")
        return sets
    }

    private fun Map<String, ResultData>.double(name: String): Double = (this[name] ?: error("$name missing in $keys")).opData.let {
        when (it) {
            is Double -> it
            is Number -> it.toDouble()
            else -> error("$name = $it")
        }
    }

    private fun emsJobs(s: Stack) {
        val ident = s.run("IDENT")
        assertEquals(9600, s.line.baudRate)
        assertEquals(SerialPort.Parity.Even, s.line.parity)
        assertEquals("B8 13 F7 02 1A 80 C4", TestEcu.hex(s.line.requests.single()))
        assertTrue(ident[1].containsKey("ID_BMW_NR"))

        // the six jobs of the "Mini · Moteur" profile, one telegram each
        val engine4 = s.run("STATUS_ANA_ENGINE4")[1]
        assertEquals("B8 13 F7 02 21 13 6C", TestEcu.hex(s.line.requests.single()))
        assertEquals(90.0, engine4.double("STAT_TCO_WERT"), 1e-9, "coolant: 184 x 0.75 - 48")
        assertEquals(24.75, engine4.double("STAT_TIA_WERT"), 1e-9)
        for (name in listOf("STAT_MAP_WERT", "STAT_TPS_WERT", "STAT_PV_AV_WERT", "STAT_VLS_UP_1_WERT", "STAT_VLS_DOWN_1_WERT")) engine4.double(name)
        val engine5 = s.run("STATUS_ANA_ENGINE5")[1]
        engine5.double("STAT_IGA_SP_WERT")
        engine5.double("STAT_IGA_CYL_KNK0_WERT")
        engine5.double("STAT_KNKS_0_WERT")
        s.run("STATUS_ANA_ENGINE7")[1].double("STAT_MAF_KGH_WERT")
        val engine9 = s.run("STATUS_ANA_ENGINE9")[1]
        for (name in listOf("STAT_N_WERT", "STAT_VS_WERT", "STAT_VB_WERT", "STAT_LOAD_CLC_WERT")) engine9.double(name)
        val trim = s.run("STATUS_ANA_FUEL_TRIM")[1]
        for (name in listOf("STAT_TI_LAM_1_WERT", "STAT_TI_AD_ADD_MMV_REL_0_WERT", "STAT_TI_AD_FAC_MMV_REL_0_WERT")) trim.double(name)
        s.run("STATUS_ANA_INJ_TIME")[1].double("STAT_TI_V_000_WERT")
        assertEquals(listOf(0x13, 0x14, 0x16, 0x18, 0x17, 0x19), s.sim.requests.filter { it[4] == 0x21.toByte() }.map { it[5].toInt() and 0xFF })

        // fault memory: one entry in the simulator
        val faults = s.run("FS_LESEN")
        assertEquals(
            listOf("B8 13 F7 04 18 00 00 00 40", "B8 13 F7 03 17 01 30 79", "B8 13 F7 05 12 00 04 01 30 7E"),
            s.line.requests.map { TestEcu.hex(it) },
            "list of codes, then the status and the freeze frame of P0130",
        )
        println("  FS_LESEN sets: " + faults.drop(1).map { set -> set.filterKeys { it.startsWith("F_") }.mapValues { it.value.opData } })
        assertEquals(304L, (faults[1]["F_ORT_NR"]!!.opData as Number).toLong(), "P0130 decoded by the SGBD")
    }

    private fun kombiJobs(s: Stack) {
        val ident = s.run("IDENT")
        assertEquals("80 04 00 84", TestEcu.hex(s.line.requests.single()))
        assertTrue(ident[1].containsKey("ID_BMW_NR"))

        // fuel levers: memory read of 2 bytes at 0x3FE9 and 0x3FEB, 1/100 litre
        val tank = s.run("STATUS_TANKINHALT_LESEN")[1]
        assertTrue(s.line.requests.any { TestEcu.hex(it) == "80 09 06 04 00 3F E9 02 5F" }, "lever 1 read")
        assertTrue(s.line.requests.any { TestEcu.hex(it) == "80 09 06 04 00 3F EB 02 5D" }, "lever 2 read")
        assertEquals(25.0, tank.double("STAT_TANKINHALT_HEBEL1_WERT"), 1e-9)
        assertEquals(15.0, tank.double("STAT_TANKINHALT_HEBEL2_WERT"), 1e-9)
        assertEquals(40.0, tank.double("STAT_TANKINHALT_WERT"), 1e-9)
        assertEquals("Liter", tank["STAT_TANKINHALT_EINH"]!!.opData)

        // fuel level senders (ohms) and other analog inputs, one telegram
        val analog = s.run("STATUS_ANALOG")[1]
        assertEquals("80 05 0B 0A 84", TestEcu.hex(s.line.requests.single()))
        val r1 = analog.double("STAT_FUEL_SENDER_1_WERT")
        val r2 = analog.double("STAT_FUEL_SENDER_2_WERT")
        assertEquals("Ohm", analog["STAT_FUEL_SENDER_1_EINH"]!!.opData)
        println("  fuel senders: %.1f / %.1f ohm".format(r1, r2))
        assertTrue(r1 > 0 && r2 > 0, "positive resistances: $r1 / $r2")
    }

    @Test
    fun `EMS2K engine jobs over a K+DCAN cable`() {
        val s = stack("ems2k")
        s.ediabas.use { emsJobs(s) }
    }

    @Test
    fun `KOMBIR50 fuel level and analog inputs over a K+DCAN cable`() {
        val s = stack("kombir50")
        s.ediabas.use { kombiJobs(s) }
    }

    @Test
    fun `the same jobs over a Deep OBD Bluetooth adapter (adapter telegrams at 9600 8E1)`() {
        val ems = stack("ems2k", bluetooth = true)
        ems.ediabas.use { emsJobs(ems) }
        assertTrue(ems.adapter!!.adapterTelegrams.isNotEmpty(), "sent as adapter telegrams")
        val kombi = stack("kombir50", bluetooth = true)
        kombi.ediabas.use { kombiJobs(kombi) }
    }

    @Test
    fun `KOMBIR50 has no fault memory job and the interpreter says so`() {
        val s = stack("kombir50")
        s.ediabas.use {
            val ex = runCatching { s.ediabas.executeJob("FS_LESEN") }.exceptionOrNull()
            assertTrue(ex is EdiabasNetException, "no FS_LESEN in KOMBIR50: $ex")
            assertTrue(s.line.requests.isEmpty(), "nothing sent")
        }
    }

    @Test
    fun `write jobs are stopped by the SafetyGuard before the line`() {
        val s = stack("kombir50")
        s.ediabas.use {
            s.ediabas.argString = ""
            runCatching { s.ediabas.executeJob("GWSZ_RESET") }
            assertTrue(s.line.requests.none { (it[2].toInt() and 0xFF) == 0x02 }, "odometer reset never sent")
        }
        val e = stack("ems2k")
        e.ediabas.use {
            e.ediabas.argString = "0;1;2"
            runCatching { e.ediabas.executeJob("WRITE_MEMORY") }
            assertTrue(e.line.requests.none { (it[4].toInt() and 0xFF) == 0x3D }, "memory write never sent")
        }
    }
}
