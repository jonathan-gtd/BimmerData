/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.reprog

import io.github.jonathangtd.bimmerdata.live.reprog.FlashReadState
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

/** One sum of the image check (EMS2000: boot, program, calibration). */
@Serializable
data class SumRecord(val name: String, val computed: Int, val stored: Int) {
    val ok: Boolean get() = computed >= 0 && computed == stored

    /** Its header (start value, ranges) is not one of an EMS2000: not a wrong sum, a sum not computed. */
    val unknownHeader: Boolean get() = computed < 0
}

/** What was read, kept next to the files (`<name>.json`). */
@Serializable
data class FlashReadRecord(
    val carId: String,
    val carLabel: String,
    val sgbd: String,
    val ecu: String,
    val start: Long,
    val end: Long,
    val atMs: Long,
    val durationMs: Long,
    val ident: List<Pair<String, String>>,
    /** Main file (the tools' order for an EMS2000, else the address order). */
    val file: String,
    /** Second file: the address order (`_raw`) when the main one is in the tools' order, or the modulo order (`_mod80000`) when no order was found. */
    val rawFile: String? = null,
    /** EMS2000: "modulo" / "raw" (order found with the CRC table), null: not checked / not found. */
    val order: String? = null,
    val sums: List<SumRecord> = emptyList(),
    val retries: Int = 0,
) {
    val checked: Boolean get() = sums.isNotEmpty()
    val ok: Boolean get() = sums.isNotEmpty() && sums.all { it.ok }
}

/** A read cut short, to resume: range, block size, blocks done. */
@Serializable
private data class PartialState(val sgbd: String, val carId: String, val start: Long, val end: Long, val block: Int, val done: List<Int>, val startedAtMs: Long)

/**
 * Flash reads on the phone, in the app's folder on the shared storage
 * (`Android/data/<package>/files/reprog/`, reachable over USB or adb): the finished reads
 * (`.bin` + `.json`) and the read in progress (`.part` + `.state`), to resume it. Pure JVM.
 */
class ReprogStore(val dir: File) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    private fun key(sgbd: String, carId: String, start: Long, end: Long) =
        safe("${carId}_${sgbd}_%X-%X".format(start, end))

    /** The read in progress of this ECU and range, or a new one. */
    fun partial(sgbd: String, carId: String, start: Long, end: Long, block: Int): Pair<FlashReadState, Long?> {
        val k = key(sgbd, carId, start, end)
        val stateFile = File(dir, "$k.state")
        val data = File(dir, "$k.part")
        val state = FlashReadState(start, end, block)
        val saved = runCatching { json.decodeFromString(PartialState.serializer(), stateFile.readText()) }.getOrNull()
        if (saved != null && saved.block == block && data.isFile && data.length() == state.size.toLong()) {
            data.readBytes().copyInto(state.data)
            saved.done.forEach { if (it in 0 until state.blocks) state.done.set(it) }
            return state to saved.startedAtMs
        }
        return state to null
    }

    fun savePartial(sgbd: String, carId: String, state: FlashReadState, startedAtMs: Long) {
        dir.mkdirs()
        val k = key(sgbd, carId, state.start, state.end)
        write(File(dir, "$k.part"), state.data)
        val done = (0 until state.blocks).filter { state.done[it] }
        writeText(File(dir, "$k.state"), json.encodeToString(PartialState.serializer(), PartialState(sgbd, carId, state.start, state.end, state.block, done, startedAtMs)))
    }

    fun dropPartial(sgbd: String, carId: String, start: Long, end: Long) {
        val k = key(sgbd, carId, start, end)
        File(dir, "$k.part").delete()
        File(dir, "$k.state").delete()
    }

    /** Saves a finished read: [main] (and [raw] when another order), then the record. Returns the record. */
    fun saveRead(record: FlashReadRecord, main: ByteArray, raw: ByteArray?): FlashReadRecord {
        dir.mkdirs()
        write(File(dir, record.file), main)
        if (raw != null && record.rawFile != null) write(File(dir, record.rawFile), raw)
        writeText(File(dir, record.file.substringBeforeLast('.') + ".json"), json.encodeToString(FlashReadRecord.serializer(), record))
        return record
    }

    /** Finished reads, newest first. */
    fun reads(): List<FlashReadRecord> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.mapNotNull { f ->
            runCatching { json.decodeFromString(FlashReadRecord.serializer(), f.readText()) }.getOrNull()
        }?.sortedByDescending { it.atMs }.orEmpty()

    fun file(name: String): File = File(dir, name)

    fun delete(record: FlashReadRecord) {
        File(dir, record.file).delete()
        record.rawFile?.let { File(dir, it).delete() }
        File(dir, record.file.substringBeforeLast('.') + ".json").delete()
    }

    private fun write(f: File, bytes: ByteArray) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) {
            tmp.delete()
            throw java.io.IOException("Cannot write $f")
        }
    }

    private fun writeText(f: File, text: String) = write(f, text.toByteArray())

    companion object {
        fun safe(name: String): String = name.replace(Regex("[^A-Za-z0-9_.-]"), "_")

        /** File name of a read: date, car, SGBD, BMW part number when IDENT gave one. */
        fun fileName(atMs: Long, carLabel: String, sgbd: String, ident: List<Pair<String, String>>, suffix: String = ""): String {
            val date = java.text.SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.ROOT).format(java.util.Date(atMs))
            val part = ident.firstOrNull { it.first == "ID_BMW_NR" }?.second?.trim()?.takeIf { it.isNotEmpty() }
            return safe(listOfNotNull(date, carLabel, sgbd.uppercase(Locale.ROOT), part).joinToString("_")) + suffix + ".bin"
        }
    }
}
