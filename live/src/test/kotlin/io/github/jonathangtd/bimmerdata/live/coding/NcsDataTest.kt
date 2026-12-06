/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.coding

import io.github.jonathangtd.bimmerdata.live.LiveTestData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * The user's NCS Expert data (BIMMERDATA_NCS_DIR, never committed): every coding file reads, and
 * the MINI R50 instrument cluster decodes with sensible keywords. Skipped without the data.
 */
class NcsDataTest {

    @Test
    fun `every coding file of the data reads`() {
        val data = NcsData(LiveTestData.ncsDir())
        assumeTrue(!data.isEmpty, "no chassis in the NCS data")
        var files = 0
        var parameters = 0
        val failures = ArrayList<String>()
        for (chassis in data.chassis) {
            chassis.dir.listFiles()?.filter { CodingModule.indexOfFileName(it.name) != null }?.forEach { f ->
                try {
                    val m = CodingModule.from(f.name, NcsFile.read(f))
                    files++
                    parameters += m.parameters.size
                    // every parameter stays inside its block
                    m.parameters.forEach { p -> assertTrue(p.location.offset + p.location.length <= m.blocks[p.location.block].length, "${f.name} ${p.fswId}") }
                } catch (e: Exception) {
                    failures += "${chassis.name}/${f.name}: ${e.message}"
                }
            }
        }
        println("${data.chassis.size} chassis ${data.chassis.map { it.name }}, $files coding files, $parameters parameters")
        assertTrue(failures.isEmpty(), failures.take(20).joinToString("\n"))
        assertTrue(files > 0)
    }

    @Test
    fun `MINI R50 instrument cluster`() {
        val data = NcsData(LiveTestData.ncsDir())
        val r50 = data.chassisFor("R53")
        val kmb = r50?.ecus()?.firstOrNull { it.family == "KMB" }
        assumeTrue(kmb != null, "no R50 instrument cluster data")
        assertEquals("R50", r50!!.name, "R53 is coded as R50 (BR_REF.DAT)")
        assertTrue(r50.ecusForSgbd("${kmb!!.sgbd}.prg").contains(kmb))
        println("KMB: data ${kmb.dataName}, SGBD ${kmb.sgbds}, indexes ${kmb.indexes}")
        val words = r50.keywords()
        assumeTrue(!words.isEmpty, "no keyword table")
        val module = r50.module(kmb, kmb.indexes.last())
        assertNotNull(module)
        assertEquals(MemoryOrder.WordMsb, module!!.order)
        assertTrue(module.blockAddressing)
        assertTrue(module.warnings.isEmpty(), module.warnings.joinToString())

        // with the right keyword table, the on/off parameters read "aktiv" / "nicht_aktiv"
        val choices = module.parameters.filterIsInstance<CodingParameter.Choice>()
        val onOff = choices.count { c -> c.options.map { words.value(it.pswId).lowercase() }.toSet() == setOf("aktiv", "nicht_aktiv") }
        println("${module.fileName}: ${module.blocks.size} blocks, ${module.parameters.size} parameters, $onOff on/off")
        assertTrue(onOff >= 20, "keyword table does not match the coding data ($onOff on/off parameters)")
        val bc = choices.firstOrNull { words.function(it.fswId) == "BC" }
        assertNotNull(bc, "BC (on-board computer)")
        assertEquals(setOf("aktiv", "nicht_aktiv"), bc!!.options.map { words.value(it.pswId) }.toSet())

        // the ANLIEFERZUSTAND / unused bits / values are all within their masks
        for (c in choices) for (o in c.options) {
            assertEquals(c.location.length, o.data.size, "${words.function(c.fswId)} ${words.value(o.pswId)}")
        }
        if (data.translations.size > 0) assertNotNull(data.translations.of("BC"))
    }
}
