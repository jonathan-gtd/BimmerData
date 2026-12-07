/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.coding

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.jonathangtd.bimmerdata.live.coding.BlockKind
import io.github.jonathangtd.bimmerdata.live.coding.CodingIdentity
import io.github.jonathangtd.bimmerdata.live.coding.CodingModule
import io.github.jonathangtd.bimmerdata.live.coding.CodingParameter
import io.github.jonathangtd.bimmerdata.live.coding.CodingRead
import io.github.jonathangtd.bimmerdata.live.coding.NcsData
import io.github.jonathangtd.bimmerdata.ui.BimmerDataTheme
import io.github.jonathangtd.bimmerdata.ui.Cockpit
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Pictures of the coding screen with the user's NCS data (BIMMERDATA_NCS_DIR; MINI R50 instrument
 * cluster, made-up block contents), to look at the layout. Run with -Pscreenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "fr-w411dp-h891dp-xxhdpi")
class CodingScreenshotTest {
    private val out = File(System.getenv("BIMMERDATA_SCREENSHOT_DIR") ?: "build/screenshots", "coding").apply { mkdirs() }

    private fun capture(name: String, content: @Composable () -> Unit) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { BimmerDataTheme { Box(Modifier.fillMaxSize().background(Cockpit.Background)) { content() } } }
        repeat(4) { shadowOf(android.os.Looper.getMainLooper()).idle() }
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        File(out, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("screenshot: ${File(out, name).absolutePath}")
    }

    private fun state(): CodingUiState {
        val dir = System.getenv("BIMMERDATA_NCS_DIR")
        assumeTrue("BIMMERDATA_NCS_DIR not set", dir != null)
        val data = NcsData(File(dir!!))
        val r50 = data.chassisFor("R53")
        val kmb = r50?.ecus()?.firstOrNull { it.family == "KMB" }
        assumeTrue("no R50 cluster data", kmb != null)
        val module = r50!!.module(kmb!!, kmb.indexes.last())!!
        // made-up contents: every parameter on its first value, a few on the second
        var blocks: Map<String, ByteArray> = module.blocks.associate { it.key to ByteArray(it.length) }
        module.parameters.forEachIndexed { i, p ->
            if (p is CodingParameter.Choice && p.options.isNotEmpty()) {
                blocks = module.encode(blocks, p, p.options[if (i % 3 == 0 && p.options.size > 1) 1 else 0].data)
            }
        }
        val read = CodingRead(module, blocks, emptyMap())
        val words = r50.keywords()
        val bc = module.parameters.indexOfFirst { words.function(it.fswId) == "BC" }
        val edit = (module.parameters[bc] as CodingParameter.Choice).let { p ->
            val now = (module.decode(p, blocks) as CodingModule.Value.Chosen).option
            p.options.first { it !== now }.data
        }
        val rows = r50.ecus().map { CodingEcuRow(it, it.family in setOf("KMB", "EMS", "EWS"), it.sgbds.first()) }
        val detection = CodingDetection(
            "car", r50.name, 1_765_000_000_000,
            rows.filter { it.ecu.family in setOf("KMB", "EMS", "EWS") }.map { DetectedCodingEcu(it.ecu.family, it.ecu.dataName, it.sgbd!!, it.ecu.indexes.last(), true) },
        )
        return CodingUiState(
            loading = false, chassisNames = data.chassis.map { it.name }, carId = "car", carLabel = "Mini R50", carSeries = "R50",
            chassis = r50.name, ecus = rows, selected = kmb.dataName, identity = CodingIdentity(kmb.indexes.last(), emptyList()),
            module = module, read = read, keywords = words, translations = data.translations, edits = mapOf(bc to edit),
            detection = detection, connected = true,
            backups = listOf(CodingBackup("car", "Mini R50", "R50", kmb.dataName, module.fileName, kmb.indexes.last(), kmb.sgbd, 1_765_000_000_000, BackupReason.Read, CodingBackup.hex(blocks))),
        ).also { check(module.blocks.any { it.kind == BlockKind.Coding }) }
    }

    @Test
    @Config(qualifiers = "fr-w411dp-h2400dp-xxhdpi")
    fun parameters() = capture("coding_parameters.png") { CodingContent(state(), CodingActions(onBack = {})) }

    @Test
    fun filtered() = capture("coding_filter.png") { CodingContent(state(), CodingActions(onBack = {}), initialFilter = "tacho") }

    private fun written(ok: Boolean): CodingUiState {
        val base = state()
        val m = base.module!!
        val before = base.read!!.blocks
        var after = before
        for ((i, v) in base.edits) after = m.encode(after, m.parameters[i], v)
        val plan = io.github.jonathangtd.bimmerdata.live.coding.CodingPlan.of(m, before, after)
        val reread = if (ok) after else before
        val read = CodingRead(m, reread, emptyMap())
        val block = plan.changes.single().block
        val report = io.github.jonathangtd.bimmerdata.live.coding.WriteReport(
            listOf(io.github.jonathangtd.bimmerdata.live.coding.BlockWrite(block, ok, if (ok) "OK" else "not written (OKAY): the ECU kept its data")),
            read, verification = plan.verify(read),
        )
        return base.copy(read = read, edits = if (ok) emptyMap() else base.edits, writeResult = report)
    }

    @Test
    fun writtenOk() = capture("coding_written_ok.png") { CodingContent(written(true), CodingActions(onBack = {})) }

    @Test
    fun writtenFailed() = capture("coding_written_failed.png") { CodingContent(written(false), CodingActions(onBack = {})) }

    @Test
    fun notDetected() = capture("coding_not_detected.png") { CodingContent(state().copy(detection = null, selected = null, read = null, module = null, edits = emptyMap()), CodingActions()) }

    @Test
    fun detecting() = capture("coding_detecting.png") {
        CodingContent(state().copy(detection = null, selected = null, read = null, module = null, edits = emptyMap(), phase = CodingPhase.Detecting, detecting = CodingDetectUi(6, 24, "KMB")), CodingActions())
    }

    @Test
    fun detectedList() = capture("coding_detected.png") { CodingContent(state().copy(read = null, module = null, edits = emptyMap()), CodingActions()) }

    @Test
    fun home() = capture("home.png") { io.github.jonathangtd.bimmerdata.ui.HomeContent("Mini R50 · R50", cars = 2, onMode = {}, onSettings = {}, onCars = {}) }

    private fun reprogState(reading: Boolean): io.github.jonathangtd.bimmerdata.reprog.ReprogUiState {
        val p = io.github.jonathangtd.bimmerdata.live.reprog.MemoryReadProfile("ems2k", "Siemens EMS2000", "READ_MEMORY", "MEM_DATA", 254, 0x70000, 0xEFFFF, emptyList())
        val rec = io.github.jonathangtd.bimmerdata.reprog.FlashReadRecord(
            "car", "Mini R50", "ems2k", "Siemens EMS2000", 0x70000, 0xEFFFF, 1_765_000_000_000, 31 * 60_000L,
            listOf("ID_BMW_NR" to "7545150"), "2026-12-07_0812_Mini_R50_EMS2K_7545150.bin", "2026-12-07_0812_Mini_R50_EMS2K_7545150_raw.bin", "modulo",
            listOf(io.github.jonathangtd.bimmerdata.reprog.SumRecord("boot", 0x1A2B, 0x1A2B), io.github.jonathangtd.bimmerdata.reprog.SumRecord("program", 0x3C4D, 0x3C4D), io.github.jonathangtd.bimmerdata.reprog.SumRecord("calibration", 0x5E6F, 0x5E6F)), 3,
        )
        return io.github.jonathangtd.bimmerdata.reprog.ReprogUiState(
            loading = false, carId = "car", carLabel = "Mini R50",
            ecus = listOf(io.github.jonathangtd.bimmerdata.reprog.ReprogEcu("DME", "ems2k", p), io.github.jonathangtd.bimmerdata.reprog.ReprogEcu("EGS", "gsf21", null, "no memory read job known for gsf21")),
            selected = "ems2k", connected = true, reading = reading,
            progress = if (reading) io.github.jonathangtd.bimmerdata.live.reprog.FlashReadProgress(812, 2065, 2, 0x7C9A8) else null,
            startedAtMs = System.currentTimeMillis() - 12 * 60_000L,
            last = if (reading) null else rec, reads = listOf(rec),
        )
    }

    @Test
    fun reprog() = capture("reprog.png") { io.github.jonathangtd.bimmerdata.reprog.ReprogContent(reprogState(false), io.github.jonathangtd.bimmerdata.reprog.ReprogActions(onBack = {})) }

    @Test
    fun reprogReading() = capture("reprog_reading.png") { io.github.jonathangtd.bimmerdata.reprog.ReprogContent(reprogState(true), io.github.jonathangtd.bimmerdata.reprog.ReprogActions(onBack = {})) }

    @Test
    fun noData() = capture("coding_nodata.png") { CodingContent(CodingUiState(loading = false), CodingActions(onBack = {})) }
}
