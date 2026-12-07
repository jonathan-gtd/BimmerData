/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.reprog

import io.github.jonathangtd.bimmerdata.live.CableAccess
import io.github.jonathangtd.bimmerdata.live.CableExecutor
import io.github.jonathangtd.bimmerdata.live.JobDescription
import io.github.jonathangtd.bimmerdata.live.SgbdDescription
import io.github.jonathangtd.bimmerdata.live.vehicle.EdiabasJobRunner
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext
import java.util.BitSet
import java.util.Locale

/**
 * How to read the memory of one ECU with its own SGBD: the job (`READ_MEMORY address;length`,
 * result `MEM_DATA`), the largest block it accepts and the flash range, all taken from the job's
 * documentation (e.g. EMS2K.prg: "0x70000 -> 0xEFFFF (FLASH)", "Length ... (1 - 254)").
 */
data class MemoryReadProfile(
    val sgbd: String,
    val ecu: String,
    val job: String,
    val result: String,
    val maxBlock: Int,
    /** Flash range, last address included. */
    val flashStart: Long,
    val flashEnd: Long,
    /** Other documented ranges (RAM, EEPROM...), for information. */
    val otherRanges: List<Triple<Long, Long, String>>,
) {
    val flashSize: Long get() = flashEnd - flashStart + 1

    /** EMS2000 (MINI R50 / R53 DME): the image can be checked ([Ems2000Image]). */
    val isEms2000: Boolean get() = sgbd.uppercase(Locale.ROOT).contains("EMS2K")

    companion object {
        private val Range = Regex("""0x([0-9A-Fa-f]+)\s*-+>\s*0x([0-9A-Fa-f]+)\s*\(([^)]*)\)""")
        private val Length = Regex("""\(\s*1\s*-\s*(\d+)\s*\)""")

        /** The profile of [sgbd] when its description has a usable memory read job, else null. */
        fun of(sgbd: String, description: SgbdDescription): MemoryReadProfile? {
            val job = description.jobs.firstOrNull { it.name.equals("READ_MEMORY", ignoreCase = true) } ?: return null
            return of(sgbd, description.ecu, job)
        }

        internal fun of(sgbd: String, ecu: String, job: JobDescription): MemoryReadProfile? {
            if (job.args.size != 2) return null
            val result = job.results.firstOrNull { it.isBinary && !it.name.startsWith("_") }?.name ?: return null
            val ranges = job.args.flatMap { it.comments }.mapNotNull { c ->
                Range.find(c)?.let { m -> Triple(m.groupValues[1].toLong(16), m.groupValues[2].toLong(16), m.groupValues[3].trim()) }
            }
            val flash = ranges.firstOrNull { it.third.uppercase(Locale.ROOT).contains("FLASH") } ?: return null
            val max = job.args[1].comments.firstNotNullOfOrNull { Length.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 254
            return MemoryReadProfile(
                sgbd.substringBeforeLast('.').lowercase(Locale.ROOT), ecu, job.name, result, max.coerceIn(1, 254),
                flash.first, flash.second, ranges.filter { it != flash },
            )
        }
    }
}

/** A read in progress or interrupted: blocks done and their bytes (in address order). */
class FlashReadState(val start: Long, val end: Long, val block: Int) {
    val size: Int = (end - start + 1).toInt()
    val data: ByteArray = ByteArray(size) { 0xFF.toByte() }
    val blocks: Int = (size + block - 1) / block
    val done: BitSet = BitSet(blocks)

    val complete: Boolean get() = done.cardinality() == blocks
    fun blockAddress(i: Int): Long = start + i.toLong() * block
    fun blockLength(i: Int): Int = minOf(block, size - i * block)
}

/** Progress of a read: [done] of [total] blocks, [retries] reads done again (two reads differed, no answer). */
data class FlashReadProgress(val done: Int, val total: Int, val retries: Int, val address: Long)

/** How a read ended. */
sealed class FlashReadEnd {
    data object Complete : FlashReadEnd()
    data object Cancelled : FlashReadEnd()
    /** The ECU refused the memory read ([status]: the job's JOB_STATUS, e.g. a security access needed). */
    data class Refused(val address: Long, val status: String) : FlashReadEnd()
    /** A block could not be read the same twice after [FlashReader.Attempts] tries. */
    data class Failed(val address: Long, val reason: String) : FlashReadEnd()
}

/**
 * Reads the flash of a DME / DDE through its own SGBD, block by block on the shared cable (one
 * operation per block: a cancel stops between two blocks). Read only: the memory read job sends
 * `23` (readMemoryByAddress), which the SafetyGuard lets through; nothing is ever written.
 *
 * Each block is read twice and kept only when both reads are the same ([Attempts] tries); a read
 * cut short resumes where it stopped ([FlashReadState]). The caller stops the live reading for
 * the whole read ([io.github.jonathangtd.bimmerdata.live.CableExecutor] operations would
 * otherwise go between two read cycles).
 */
class FlashReader(private val cable: CableExecutor, private val label: String = "Reprog") {

    /** IDENT of the ECU (for the name of the file and the record of the read). */
    suspend fun ident(sgbd: String): List<Pair<String, String>> = cable.exclusive("$label: ${sgbd.uppercase(Locale.ROOT)} IDENT") { a ->
        try {
            a.executeJob(sgbd, "IDENT").drop(1).flatMap { set ->
                set.entries.filter { !it.key.startsWith("_") && it.key != "JOB_STATUS" }.map { (k, v) ->
                    k to when (val d = v.opData) {
                        is ByteArray -> d.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
                        else -> d?.toString() ?: ""
                    }
                }
            }
        } catch (e: Exception) {
            listOf("error" to EdiabasJobRunner.describe(e))
        }
    }

    /** Opens a diagnostic session first ([mode], e.g. 0x86 development), when the ECU wants one. */
    suspend fun session(sgbd: String, mode: Int): String? = cable.exclusive("$label: session %02X".format(mode)) { a ->
        try {
            val status = a.executeJob(sgbd, "START_DIAGNOSTIC_SESSION", "0x%02X".format(mode)).drop(1).lastOrNull()?.get("JOB_STATUS")?.opData as? String
            if (status == "OKAY") null else status ?: "no status"
        } catch (e: Exception) {
            EdiabasJobRunner.describe(e)
        }
    }

    /** Reads the blocks of [state] not done yet; [onProgress] after each block (any thread). */
    suspend fun read(profile: MemoryReadProfile, state: FlashReadState, onProgress: (FlashReadProgress) -> Unit): FlashReadEnd {
        var retries = 0
        for (i in 0 until state.blocks) {
            if (state.done[i]) continue
            try {
                coroutineContext.ensureActive()
            } catch (_: kotlinx.coroutines.CancellationException) {
                return FlashReadEnd.Cancelled
            }
            val address = state.blockAddress(i)
            val length = state.blockLength(i)
            val result = try {
                cable.exclusive("$label: ${profile.sgbd.uppercase(Locale.ROOT)} ${profile.job} %06X".format(address)) { a -> readBlock(a, profile, address, length) }
            } catch (e: Exception) {
                // cancelled (the operation is aborted between two opcodes), or the connection went away
                return if (!coroutineContext.isActive || e is kotlinx.coroutines.CancellationException) FlashReadEnd.Cancelled
                else FlashReadEnd.Failed(address, e.message ?: e.javaClass.simpleName)
            }
            retries += result.retries
            when (result) {
                is Block.Ok -> {
                    result.data.copyInto(state.data, (address - state.start).toInt())
                    state.done.set(i)
                    onProgress(FlashReadProgress(state.done.cardinality(), state.blocks, retries, address))
                }
                is Block.Refused -> return FlashReadEnd.Refused(address, result.status)
                is Block.Failed -> return FlashReadEnd.Failed(address, result.reason)
            }
        }
        return FlashReadEnd.Complete
    }

    private sealed class Block(val retries: Int) {
        class Ok(val data: ByteArray, retries: Int) : Block(retries)
        class Refused(val status: String, retries: Int) : Block(retries)
        class Failed(val reason: String, retries: Int) : Block(retries)
    }

    /** One block read twice, the two reads the same; [Attempts] tries. On the engine thread. */
    private fun readBlock(a: CableAccess, profile: MemoryReadProfile, address: Long, length: Int): Block {
        var last = "not read"
        var retries = 0
        repeat(Attempts) { attempt ->
            if (attempt > 0) retries++
            val first = readOnce(a, profile, address, length)
            if (first is Once.Refused) return Block.Refused(first.status, retries)
            if (first !is Once.Data) {
                last = (first as Once.Error).reason
                return@repeat
            }
            val second = readOnce(a, profile, address, length)
            if (second !is Once.Data) {
                last = (second as? Once.Error)?.reason ?: (second as Once.Refused).status
                return@repeat
            }
            if (first.bytes.contentEquals(second.bytes)) return Block.Ok(first.bytes, retries)
            last = "two reads differ"
        }
        return Block.Failed(last, retries)
    }

    private sealed class Once {
        class Data(val bytes: ByteArray) : Once()
        class Refused(val status: String) : Once()
        class Error(val reason: String) : Once()
    }

    private fun readOnce(a: CableAccess, profile: MemoryReadProfile, address: Long, length: Int): Once = try {
        val sets = a.executeJob(profile.sgbd, profile.job, "0x%X;%d".format(address, length)).drop(1)
        val status = sets.lastOrNull()?.get("JOB_STATUS")?.opData as? String
        val bytes = sets.firstNotNullOfOrNull { it[profile.result]?.opData as? ByteArray }
        when {
            status != null && status != "OKAY" && refusal(status) -> Once.Refused(status)
            status != null && status != "OKAY" -> Once.Error(status)
            bytes == null -> Once.Error("no ${profile.result}")
            bytes.size != length -> Once.Error("${bytes.size} bytes instead of $length")
            else -> Once.Data(bytes)
        }
    } catch (e: Exception) {
        if (a.aborted) throw kotlinx.coroutines.CancellationException("cancelled")
        Once.Error(EdiabasJobRunner.describe(e))
    }

    companion object {
        const val Attempts = 5

        /** JOB_STATUS texts that mean "not allowed" rather than a line problem (the read will not work by trying again). */
        internal fun refusal(status: String): Boolean =
            Regex("ACCESS|ZUGRIFF|SECURITY|DENIED|VERWEIGERT|BERECHTIGUNG|NICHT ERLAUBT|NOT ALLOWED|REFUSED|SEED", RegexOption.IGNORE_CASE).containsMatchIn(status)

        /**
         * Seconds to read [bytes] in [block]-byte blocks twice at [baud] (DS2: 11 bits a byte, request
         * and echo ~10 bytes, regeneration and answer delay ~0.15 s a read).
         */
        fun estimateSeconds(bytes: Long, block: Int, baud: Int = 9600): Long {
            val blocks = (bytes + block - 1) / block
            val perRead = (block + 15) * 11.0 / baud + 0.15
            return (blocks * 2 * perRead).toLong()
        }
    }
}
