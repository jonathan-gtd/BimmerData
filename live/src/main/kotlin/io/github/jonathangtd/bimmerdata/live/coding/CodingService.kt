/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.coding

import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObd
import io.github.jonathangtd.bimmerdata.ediabas.ResultData
import io.github.jonathangtd.bimmerdata.live.CableAccess
import io.github.jonathangtd.bimmerdata.live.CableExecutor
import io.github.jonathangtd.bimmerdata.live.vehicle.EdiabasJobRunner
import io.github.jonathangtd.bimmerdata.live.vehicle.UserConfirmation
import java.util.Locale

/**
 * The binary argument of the coding jobs C_C_LESEN / C_C_AUFTRAG (layout documented in the SGBDs):
 * byte 0 = 1 (data), 1 = word width, 2 = byte order (1 = MSB first), 3 = addressing (1 = blocks),
 * 4..12 parameters and mask (0), 13-14 = byte count, 15-16 = word count, 17 = byte address in the
 * block, 18-20 = block number (or address), 21.. = data, then ETX (0x03). The jobs read and write
 * a whole block: the count must be the block length.
 */
object CodingBuffer {
    const val HEADER = 21

    fun build(module: CodingModule, block: CodingBlock, data: ByteArray?): ByteArray {
        val n = block.length
        require(data == null || data.size == n) { "block ${block.name}: ${data?.size} bytes for $n" }
        val b = ByteArray(HEADER + n + 1)
        b[0] = 1
        b[1] = module.order.wordBytes.toByte()
        b[2] = if (module.order.msbFirst) 1 else 0
        b[3] = if (module.blockAddressing) 1 else 0
        b[13] = n.toByte()
        b[14] = (n shr 8).toByte()
        val words = n / module.order.wordBytes
        b[15] = words.toByte()
        b[16] = (words shr 8).toByte()
        val address = if (module.blockAddressing) block.number ?: 0 else block.address
        b[17] = if (module.blockAddressing) block.address.toByte() else 0
        b[18] = address.toByte()
        b[19] = (address shr 8).toByte()
        b[20] = (address shr 16).toByte()
        data?.copyInto(b, HEADER)
        b[HEADER + n] = 3
        return b
    }

    /** The block data of a C_C_LESEN result (the same buffer with the data filled in). */
    fun data(result: ByteArray, block: CodingBlock): ByteArray? =
        if (result.size >= HEADER + block.length) result.copyOfRange(HEADER, HEADER + block.length) else null
}

/** What the ECU says about itself before coding: its coding index (IDENT). */
data class CodingIdentity(val codingIndex: Int?, val values: List<Pair<String, String>>, val error: String? = null)

/** The coding data read from one ECU: block key -> bytes; [errors] for the blocks not read. */
class CodingRead(
    val module: CodingModule,
    val blocks: Map<String, ByteArray>,
    val errors: Map<String, String>,
    val atMs: Long = System.currentTimeMillis(),
) {
    val complete: Boolean get() = errors.isEmpty() && module.blocks.all { it.key in blocks }
}

/** Result of writing one block. */
data class BlockWrite(val block: CodingBlock, val ok: Boolean, val message: String)

class CodingRefused(message: String) : Exception(message)

/** Which blocks a write would change, after the safety checks (pure, see [of]). */
class CodingPlan private constructor(val module: CodingModule, val changes: List<Change>) {
    class Change(val block: CodingBlock, val before: ByteArray, val after: ByteArray) {
        /** Offsets of the bytes that change. */
        val changedBytes: List<Int> get() = before.indices.filter { before[it] != after[it] }
    }

    val isEmpty: Boolean get() = changes.isEmpty()

    companion object {
        /** Bits of a block covered by the parameters of the data (the only ones a normal write may change). */
        fun parameterMask(module: CodingModule, blockIndex: Int): ByteArray {
            val mask = ByteArray(module.blocks[blockIndex].length)
            for (p in module.parameters) {
                val loc = p.location
                if (loc.block != blockIndex) continue
                for (i in 0 until loc.length) {
                    val m = if (loc.masks.isEmpty()) 0xFF else loc.masks[i % loc.masks.size]
                    mask[loc.offset + i] = (mask[loc.offset + i].toInt() or m).toByte()
                }
            }
            return mask
        }

        /**
         * Checks a write of [after] over [before] (both as read from the ECU, block key -> bytes):
         * only coding blocks (never manufacturer or reserved data), only block addressing (the one
         * checked against the SGBDs), same lengths, and - unless [restore] - only bits that belong
         * to a parameter. Throws [CodingRefused] otherwise.
         */
        fun of(module: CodingModule, before: Map<String, ByteArray>, after: Map<String, ByteArray>, restore: Boolean = false): CodingPlan {
            if (!module.blockAddressing) throw CodingRefused("${module.fileName}: free addressing, writing is not supported")
            val changes = ArrayList<Change>()
            module.blocks.forEachIndexed { index, block ->
                val a = after[block.key] ?: return@forEachIndexed
                val b = before[block.key] ?: throw CodingRefused("${block.name}: block not read")
                if (a.size != block.length || b.size != block.length) throw CodingRefused("${block.name}: ${a.size} bytes instead of ${block.length}")
                if (a.contentEquals(b)) return@forEachIndexed
                if (block.kind != BlockKind.Coding) throw CodingRefused("${block.name}: ${block.kind} data is never written")
                if (!restore) {
                    val mask = parameterMask(module, index)
                    for (i in a.indices) {
                        if (((a[i].toInt() xor b[i].toInt()) and mask[i].toInt().inv() and 0xFF) != 0) {
                            throw CodingRefused("${block.name}: byte $i changes outside the parameters")
                        }
                    }
                }
                changes += Change(block, b.copyOf(), a.copyOf())
            }
            return CodingPlan(module, changes)
        }
    }
}

/**
 * Reads and writes the coding data of one ECU on the shared cable, the way NCS Expert does it for
 * the DS2 / KWP2000 ECUs of the E-series and the first MINI: IDENT gives the coding index (which
 * `*.Cxx` file describes the data), C_C_LESEN reads a block, C_C_AUFTRAG writes one and reads it
 * back. Writes go through the SafetyGuard's coding permission for the time of the job only; every
 * written block is read again and compared on the parameter bits.
 */
class CodingService(private val cable: CableExecutor, private val label: String = "Coding") {

    suspend fun identify(sgbd: String): CodingIdentity = cable.exclusive("$label: ${name(sgbd)} IDENT") { a ->
        try {
            val sets = a.executeJob(sgbd, "IDENT").drop(1)
            val values = sets.flatMap { set -> set.entries.filter { !it.key.startsWith("_") }.map { it.key to show(it.value) } }
            val status = sets.lastOrNull()?.get("JOB_STATUS")?.opData as? String
            val index = sets.firstNotNullOfOrNull { it["ID_COD_INDEX"]?.opData }?.let(::toInt)
            CodingIdentity(index, values, if (status != null && status != "OKAY") status else null)
        } catch (e: Exception) {
            CodingIdentity(null, emptyList(), EdiabasJobRunner.describe(e))
        }
    }

    /** Reads every block of [module]; a block that fails is reported in [CodingRead.errors]. */
    suspend fun read(sgbd: String, module: CodingModule): CodingRead {
        val blocks = LinkedHashMap<String, ByteArray>()
        val errors = LinkedHashMap<String, String>()
        for (block in module.blocks) {
            val result = cable.exclusive("$label: ${name(sgbd)} C_C_LESEN ${block.name}") { a -> readBlock(a, sgbd, module, block) }
            result.first?.let { blocks[block.key] = it }
            result.second?.let { errors[block.key] = it }
        }
        return CodingRead(module, blocks, errors)
    }

    /**
     * Writes [plan] after the user's [confirmation]: checks the coding index again, reads each
     * block again (it must still be the one shown), writes it (C_C_AUFTRAG), reads it back and
     * compares the parameter bits. Stops at the first failure.
     */
    suspend fun write(sgbd: String, plan: CodingPlan, confirmation: UserConfirmation, expectedIndex: Int): List<BlockWrite> {
        require(confirmation.action.isNotEmpty())
        val ident = identify(sgbd)
        if (ident.codingIndex != expectedIndex) {
            throw CodingRefused("coding index ${ident.codingIndex?.let { "%02X".format(it) } ?: "?"} instead of %02X".format(expectedIndex))
        }
        val out = ArrayList<BlockWrite>()
        val module = plan.module
        for (change in plan.changes) {
            val block = change.block
            val index = module.blocks.indexOf(block)
            val mask = CodingPlan.parameterMask(module, index)
            val result = cable.exclusive("$label: ${name(sgbd)} C_C_AUFTRAG ${block.name}") { a ->
                val (now, readError) = readBlock(a, sgbd, module, block)
                if (now == null) return@exclusive BlockWrite(block, false, "read before writing failed: $readError")
                if (!now.contentEquals(change.before)) return@exclusive BlockWrite(block, false, "the ECU data changed since it was read: read it again")
                val guard = (a.iface as? EdInterfaceObd)?.safetyGuard
                val status = try {
                    val run = { a.executeJob(sgbd, "C_C_AUFTRAG", CodingBuffer.build(module, block, change.after)).drop(1) }
                    val sets = guard?.withCodingWrite(run) ?: run()
                    sets.lastOrNull()?.get("JOB_STATUS")?.opData as? String
                } catch (e: Exception) {
                    return@exclusive BlockWrite(block, false, "write failed: ${EdiabasJobRunner.describe(e)}")
                }
                if (status != "OKAY") return@exclusive BlockWrite(block, false, "write: ${status ?: "no status"}")
                val (back, backError) = readBlock(a, sgbd, module, block)
                if (back == null) return@exclusive BlockWrite(block, false, "written, read back failed: $backError")
                val same = back.indices.all { i -> (back[i].toInt() and mask[i].toInt()) == (change.after[i].toInt() and mask[i].toInt()) }
                if (!same) BlockWrite(block, false, "written, but the read back differs: ${back.hex()}") else BlockWrite(block, true, "OK")
            }
            out += result
            if (!result.ok) break
        }
        return out
    }

    private fun readBlock(a: CableAccess, sgbd: String, module: CodingModule, block: CodingBlock): Pair<ByteArray?, String?> = try {
        val sets = a.executeJob(sgbd, "C_C_LESEN", CodingBuffer.build(module, block, null)).drop(1)
        val status = sets.lastOrNull()?.get("JOB_STATUS")?.opData as? String
        val raw = sets.firstNotNullOfOrNull { it["CODIER_DATEN"]?.opData as? ByteArray }
        when {
            status != "OKAY" -> null to (status ?: "no status")
            raw == null -> null to "no CODIER_DATEN"
            else -> CodingBuffer.data(raw, block)?.let { it to null } ?: (null to "${raw.size} bytes, block of ${block.length}")
        }
    } catch (e: Exception) {
        null to EdiabasJobRunner.describe(e)
    }

    private fun name(sgbd: String) = sgbd.substringBeforeLast('.').uppercase(Locale.ROOT)

    companion object {
        internal fun toInt(v: Any?): Int? = when (v) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull() ?: v.trim().toIntOrNull(16)
            else -> null
        }

        internal fun show(r: ResultData): String = when (val v = r.opData) {
            is ByteArray -> v.hex()
            is Double -> if (v == Math.floor(v)) v.toLong().toString() else v.toString()
            else -> v?.toString() ?: ""
        }
    }
}
