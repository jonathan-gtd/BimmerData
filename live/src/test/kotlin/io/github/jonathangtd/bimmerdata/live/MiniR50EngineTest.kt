/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live

import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObd
import io.github.jonathangtd.bimmerdata.ediabas.SerialPort
import io.github.jonathangtd.bimmerdata.ediabas.deepobd.DeepObdPort
import io.github.jonathangtd.bimmerdata.ediabas.sim.DeepObdAdapterSimulator
import io.github.jonathangtd.bimmerdata.ediabas.sim.MiniR50Simulator
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * The acquisition engine on a MINI R50 (DS2 at 9600 baud, job measurements only, no MESSWERTETAB
 * block): the 6 engine jobs of the "Mini · Moteur" profile plus the fuel level of the instrument
 * cluster, over a K+DCAN cable and over a Deep OBD adapter. Needs EMS2K.PRG and KOMBIR50.PRG.
 */
class MiniR50EngineTest {

    private val engineIds = listOf(
        "STATUS_ANA_ENGINE9/STAT_N_WERT", "STATUS_ANA_ENGINE9/STAT_LOAD_CLC_WERT", "STATUS_ANA_ENGINE9/STAT_VB_WERT", "STATUS_ANA_ENGINE9/STAT_VS_WERT",
        "STATUS_ANA_ENGINE4/STAT_TCO_WERT", "STATUS_ANA_ENGINE4/STAT_TIA_WERT", "STATUS_ANA_ENGINE4/STAT_TPS_WERT", "STATUS_ANA_ENGINE4/STAT_PV_AV_WERT",
        "STATUS_ANA_ENGINE4/STAT_MAP_WERT", "STATUS_ANA_ENGINE4/STAT_VLS_UP_1_WERT", "STATUS_ANA_ENGINE4/STAT_VLS_DOWN_1_WERT",
        "STATUS_ANA_ENGINE5/STAT_IGA_SP_WERT", "STATUS_ANA_ENGINE5/STAT_IGA_CYL_KNK0_WERT", "STATUS_ANA_ENGINE5/STAT_KNKS_0_WERT",
        "STATUS_ANA_FUEL_TRIM/STAT_TI_LAM_1_WERT", "STATUS_ANA_FUEL_TRIM/STAT_TI_AD_ADD_MMV_REL_0_WERT", "STATUS_ANA_FUEL_TRIM/STAT_TI_AD_FAC_MMV_REL_0_WERT",
        "STATUS_ANA_ENGINE7/STAT_MAF_KGH_WERT", "STATUS_ANA_INJ_TIME/STAT_TI_V_000_WERT",
    ).map { "ems2k/$it" }

    private val tankIds = listOf(
        "kombir50/STATUS_TANKINHALT_LESEN/STAT_TANKINHALT_WERT",
        "kombir50/STATUS_TANKINHALT_LESEN/STAT_TANKINHALT_HEBEL1_WERT",
        "kombir50/STATUS_TANKINHALT_LESEN/STAT_TANKINHALT_HEBEL2_WERT",
        "kombir50/STATUS_ANALOG/STAT_FUEL_SENDER_1_WERT",
        "kombir50/STATUS_ANALOG/STAT_FUEL_SENDER_2_WERT",
    )

    private suspend fun awaitUntil(timeoutMs: Long = 20_000, what: String, cond: () -> Boolean) {
        try {
            withTimeout(timeoutMs) { while (!cond()) delay(10) }
        } catch (ex: Exception) {
            throw AssertionError("timeout waiting for $what", ex)
        }
    }

    private fun read(port: (MiniR50Simulator) -> SerialPort) = runBlocking {
        val dir = LiveTestData.ecuDir()
        assumeTrue(listOf("ems2k.prg", "kombir50.prg").all { n -> dir.listFiles()!!.any { it.name.equals(n, true) } }, "EMS2K.PRG and KOMBIR50.PRG needed")
        val catalog = EdiabasMeasurementCatalog(dir)
        val measurements = (engineIds + tankIds).map { id -> catalog.measurement(id).also { assertNotNull(it, id) }!! }
        val sim = MiniR50Simulator()
        val engine = AcquisitionEngine(EdInterfaceObd(port(sim)), catalog)
        try {
            engine.setMeasurements(measurements)
            engine.start()
            awaitUntil(what = "every value") { measurements.all { it.id in engine.samples.value } }
            val v = engine.samples.value
            assertEquals(90.0, v["ems2k/STATUS_ANA_ENGINE4/STAT_TCO_WERT"]!!.value!!, 1e-9)
            assertEquals(40.0, v["kombir50/STATUS_TANKINHALT_LESEN/STAT_TANKINHALT_WERT"]!!.value!!, 1e-9)
            assertEquals(25.0, v["kombir50/STATUS_TANKINHALT_LESEN/STAT_TANKINHALT_HEBEL1_WERT"]!!.value!!, 1e-9)
            assertTrue(engine.unsupported.value.isEmpty(), "${engine.unsupported.value}")
            // a few cycles to see the pace of 8 jobs at 9600 baud
            val first = engineIds.first()
            val t0 = v[first]!!.timestampMs
            delay(3000)
            val msg = engine.status.value.message
            println("MINI R50: ${engine.status.value.cyclesPerSecond} cycles/s, last ${engine.samples.value[first]!!.timestampMs - t0} ms of samples; $msg")
            assertTrue((msg ?: "").contains("STATUS_ANA_ENGINE4"), "job groups in the plan: $msg")
            assertTrue(engine.samples.value[first]!!.timestampMs > t0, "values keep coming")
        } finally {
            engine.close()
        }
    }

    @Test
    fun `profile jobs and fuel level over a K+DCAN cable`() = read { it.kLine() }

    @Test
    fun `profile jobs and fuel level over a Deep OBD adapter`() = read { DeepObdPort(DeepObdAdapterSimulator(it.kLine())) }
}
