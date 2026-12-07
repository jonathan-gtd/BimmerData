/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.coding

import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObd
import io.github.jonathangtd.bimmerdata.ediabas.ResultData
import io.github.jonathangtd.bimmerdata.ediabas.SafetyGuard
import io.github.jonathangtd.bimmerdata.live.CableAccess
import io.github.jonathangtd.bimmerdata.live.CableExecutor
import io.github.jonathangtd.bimmerdata.live.vehicle.EdiabasJobRunner
import io.github.jonathangtd.bimmerdata.live.vehicle.UserConfirmation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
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

/** IDENT, then the coding data of the index found, then every block: one operation on the cable. */
data class IdentifiedRead(val identity: CodingIdentity, val module: CodingModule?, val read: CodingRead?, val problem: String? = null)

/** Result of writing one block. */
data class BlockWrite(val block: CodingBlock, val ok: Boolean, val message: String)

/**
 * Result of a write: the blocks written (stops at the first failure), and the whole coding read
 * again at the end ([after], null when that read failed), so the screen always shows the ECU as
 * it is. [refused]: nothing was sent (checks before writing).
 */
data class WriteReport(
    val blocks: List<BlockWrite>,
    val after: CodingRead?,
    val refused: String? = null,
    /** The final read compared with what the ECU must hold now ([CodingPlan.verify]); null when nothing was written. */
    val verification: CodingVerification? = null,
) {
    val ok: Boolean get() = refused == null && blocks.isNotEmpty() && blocks.all { it.ok } && verification?.ok == true
}

/**
 * The coding read again after a write, compared with what the ECU must hold: the new values in the
 * blocks written, every other block unchanged byte for byte.
 */
data class CodingVerification(
    /** Blocks read again and compared. */
    val blocksChecked: Int,
    /** Parameters whose value changed as planned. */
    val changed: List<CodingParameter>,
    /** What does not match: block not read, parameter with another value, untouched block that changed. */
    val problems: List<Problem>,
    /** Parameters computed by the SGBD / ECU in the blocks written (checksums): not compared. */
    val recomputed: List<CodingParameter> = emptyList(),
) {
    val ok: Boolean get() = problems.isEmpty()

    enum class Kind { NotReadAgain, ParameterDiffers, BlockChanged }

    /** One mismatch: [parameter] null for a whole block (not read again, or changed although not written). */
    data class Problem(val kind: Kind, val block: CodingBlock, val parameter: CodingParameter?, val expected: ByteArray?, val found: ByteArray?, val text: String)
}

class CodingRefused(message: String) : Exception(message)

/** Which blocks a write would change, after the safety checks (pure, see [of]). */
class CodingPlan private constructor(
    val module: CodingModule,
    val changes: List<Change>,
    /** Every block as read before the write (block key -> bytes). */
    val before: Map<String, ByteArray>,
    /** Parameters the SGBD or the ECU computes itself (checksums, FSW ids): not compared after the write. */
    val computedFsw: Set<Int>,
) {
    /** Bits of a block the write must leave as planned: the parameters, minus the computed ones. */
    fun checkedMask(blockIndex: Int): ByteArray = parameterMask(module, blockIndex) { it.fswId !in computedFsw }

    /** What the ECU must hold after the write: [before] with the changed blocks replaced. */
    val expected: Map<String, ByteArray> get() = before + changes.associate { it.block.key to it.after }

    /**
     * Compares [read] (the coding read again after the write) with [expected]: in the blocks written,
     * every parameter must have its new value (bits outside the parameters may be set by the SGBD,
     * e.g. a checksum byte); every other block must be unchanged byte for byte.
     */
    fun verify(read: CodingRead): CodingVerification {
        val problems = ArrayList<CodingVerification.Problem>()
        val changedKeys = changes.map { it.block.key }.toSet()
        val expect = expected
        var checked = 0
        for (block in module.blocks) {
            val want = expect[block.key] ?: continue
            val got = read.blocks[block.key]
            if (got == null) {
                problems += CodingVerification.Problem(CodingVerification.Kind.NotReadAgain, block, null, want, null, "not read again (${read.errors[block.key] ?: "?"})")
                continue
            }
            checked++
            if (block.key !in changedKeys) {
                if (!got.contentEquals(want)) problems += CodingVerification.Problem(CodingVerification.Kind.BlockChanged, block, null, want, got, "changed although not written")
            }
        }
        val changed = ArrayList<CodingParameter>()
        val recomputed = ArrayList<CodingParameter>()
        for (p in module.parameters) {
            val key = module.blocks[p.location.block].key
            if (key !in changedKeys || read.blocks[key] == null) continue
            if (p.fswId in computedFsw) {
                recomputed += p
                continue
            }
            val want = module.decode(p, expect)
            val got = module.decode(p, read.blocks)
            val wasBefore = module.decode(p, before)
            if (!got.raw.contentEquals(want.raw)) {
                problems += CodingVerification.Problem(CodingVerification.Kind.ParameterDiffers, module.blocks[p.location.block], p, want.raw, got.raw, "other value than written")
            } else if (!want.raw.contentEquals(wasBefore.raw)) {
                changed += p
            }
        }
        return CodingVerification(checked, changed, problems, recomputed)
    }

    class Change(val block: CodingBlock, val before: ByteArray, val after: ByteArray) {
        /** Offsets of the bytes that change. */
        val changedBytes: List<Int> get() = before.indices.filter { before[it] != after[it] }
    }

    val isEmpty: Boolean get() = changes.isEmpty()

    companion object {
        /** Bits of a block covered by the parameters of the data (the only ones a normal write may change). */
        fun parameterMask(module: CodingModule, blockIndex: Int, include: (CodingParameter) -> Boolean = { true }): ByteArray {
            val mask = ByteArray(module.blocks[blockIndex].length)
            for (p in module.parameters) {
                val loc = p.location
                if (loc.block != blockIndex || !include(p)) continue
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
        fun of(
            module: CodingModule,
            before: Map<String, ByteArray>,
            after: Map<String, ByteArray>,
            restore: Boolean = false,
            computedFsw: Set<Int> = emptySet(),
        ): CodingPlan {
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
            return CodingPlan(module, changes, before.mapValues { it.value.copyOf() }, computedFsw)
        }
    }
}

/**
 * Reads and writes the coding data of one ECU on the shared cable, the way NCS Expert does it for
 * the DS2 / KWP2000 ECUs of the E-series and the first MINI: C_CI_LESEN or IDENT gives the coding index (which
 * `*.Cxx` file describes the data), C_C_LESEN reads a block, C_C_AUFTRAG writes one.
 *
 * Reliability rules:
 * - a read and a write are each ONE operation on the cable: the live reading stops for their whole
 *   duration, nothing else goes on the line between their telegrams;
 * - every block is read twice and the two reads must agree (else read again, [ReadAttempts] times);
 * - a write cannot be cancelled once started (leaving the screen does not stop it half way);
 * - before writing: a K+DCAN cable with the ignition on (never a Bluetooth adapter, which cannot
 *   tell the ignition and may drop the link), same coding index, every block still as read;
 * - each block is written whole (with the SafetyGuard's coding permission for that job only),
 *   read back and compared on the parameter bits. When the write job fails, the block is read to
 *   know what the ECU holds: the new data (done), the old data (written once more), anything else
 *   (stop: restore the backup);
 * - the whole coding is read again at the end and checked ([CodingPlan.verify]): the new values
 *   in the blocks written, every other block unchanged.
 */
class CodingService(private val cable: CableExecutor, private val label: String = "Coding") {

    /** The coding index only (one operation). */
    suspend fun identify(sgbd: String): CodingIdentity = cable.exclusive("$label: ${name(sgbd)} coding index") { a -> identify(a, sgbd) }

    /** IDENT, the coding data of the index ([moduleFor], null: no data file), every block: one operation. */
    suspend fun identifyAndRead(sgbd: String, moduleFor: (Int) -> CodingModule?): IdentifiedRead =
        cable.exclusive("$label: ${name(sgbd)} read coding") { a ->
            val ident = identify(a, sgbd)
            val index = ident.codingIndex ?: return@exclusive IdentifiedRead(ident, null, null, "no coding index: ${ident.error ?: "IDENT gave no ID_COD_INDEX"}")
            val module = try {
                moduleFor(index)
            } catch (e: Exception) {
                return@exclusive IdentifiedRead(ident, null, null, e.message ?: e.javaClass.simpleName)
            } ?: return@exclusive IdentifiedRead(ident, null, null, null)
            IdentifiedRead(ident, module, readAll(a, sgbd, module))
        }

    /** Reads every block of [module] (one operation); a block that fails is reported in [CodingRead.errors]. */
    suspend fun read(sgbd: String, module: CodingModule): CodingRead =
        cable.exclusive("$label: ${name(sgbd)} read coding") { a -> readAll(a, sgbd, module) }

    /** Writes [plan] after the user's [confirmation]: one operation that cannot be cancelled (see the class). */
    suspend fun write(sgbd: String, plan: CodingPlan, confirmation: UserConfirmation, expectedIndex: Int): WriteReport {
        require(confirmation.action.isNotEmpty())
        if (plan.isEmpty) return WriteReport(emptyList(), null, "nothing to write")
        return withContext(NonCancellable) {
            cable.exclusive("$label: ${name(sgbd)} write coding") { a -> writeAll(a, sgbd, plan, expectedIndex) }
        }
    }

    // ---------------------------------------------------------------- on the cable (engine thread)

    /**
     * The coding index the way NCS Expert reads it: C_CI_LESEN when the SGBD has it (KWP2000 ECUs:
     * `1A 9B`, the manufacturer coding index, else `1A 80`), IDENT otherwise (DS2 ECUs).
     */
    private fun identify(a: CableAccess, sgbd: String): CodingIdentity {
        val ci = runJob(a, sgbd, "C_CI_LESEN")
        if (ci.codingIndex != null) return ci
        val ident = runJob(a, sgbd, "IDENT")
        return if (ident.codingIndex == null && ident.error == null) ident.copy(error = ci.error) else ident
    }

    private fun runJob(a: CableAccess, sgbd: String, job: String): CodingIdentity = try {
        val sets = a.executeJob(sgbd, job).drop(1)
        val values = sets.flatMap { set -> set.entries.filter { !it.key.startsWith("_") }.map { it.key to show(it.value) } }
        val status = sets.lastOrNull()?.get("JOB_STATUS")?.opData as? String
        val index = if (status == null || status == "OKAY") sets.firstNotNullOfOrNull { it["ID_COD_INDEX"]?.opData }?.let(::toInt) else null
        CodingIdentity(index, values, if (status != null && status != "OKAY") "$job: $status" else null)
    } catch (e: Exception) {
        CodingIdentity(null, emptyList(), "$job: ${EdiabasJobRunner.describe(e)}")
    }

    private fun readAll(a: CableAccess, sgbd: String, module: CodingModule): CodingRead {
        val blocks = LinkedHashMap<String, ByteArray>()
        val errors = LinkedHashMap<String, String>()
        for (block in module.blocks) {
            if (a.aborted) {
                errors[block.key] = "cancelled"
                continue
            }
            val (data, error) = readBlockChecked(a, sgbd, module, block)
            data?.let { blocks[block.key] = it }
            error?.let { errors[block.key] = it }
        }
        return CodingRead(module, blocks, errors)
    }

    /** One block read twice, the two reads agreeing; [ReadAttempts] tries. */
    private fun readBlockChecked(a: CableAccess, sgbd: String, module: CodingModule, block: CodingBlock): Pair<ByteArray?, String?> {
        var last = "not read"
        repeat(ReadAttempts) {
            val (first, e1) = readBlock(a, sgbd, module, block)
            if (first == null) {
                last = e1 ?: "not read"
                return@repeat
            }
            val (second, e2) = readBlock(a, sgbd, module, block)
            if (second == null) {
                last = e2 ?: "not read"
                return@repeat
            }
            if (first.contentEquals(second)) return first to null
            last = "two reads differ (${first.hex()} / ${second.hex()})"
        }
        return null to last
    }

    private fun writeAll(a: CableAccess, sgbd: String, plan: CodingPlan, expectedIndex: Int): WriteReport {
        val module = plan.module
        val obd = a.iface as? EdInterfaceObd
        // writing needs a cable that tells the ignition (K+DCAN: DSR line), never a Bluetooth adapter
        when (obd?.readIgnitionLine()) {
            null -> return WriteReport(emptyList(), null, "writing the coding needs the K+DCAN USB cable (ignition line): not over Bluetooth")
            false -> return WriteReport(emptyList(), null, "ignition off: switch the ignition on")
            true -> Unit
        }
        val ident = identify(a, sgbd)
        if (ident.codingIndex != expectedIndex) {
            return WriteReport(emptyList(), null, "coding index ${ident.codingIndex?.let { "%02X".format(it) } ?: "? (${ident.error})"} instead of %02X: read again".format(expectedIndex))
        }
        // every block still as read, before writing anything
        for (change in plan.changes) {
            val (now, error) = readBlockChecked(a, sgbd, module, change.block)
            if (now == null) return WriteReport(emptyList(), null, "${change.block.name}: read before writing failed ($error)")
            if (!now.contentEquals(change.before)) return WriteReport(emptyList(), null, "${change.block.name}: the ECU data changed since it was read: read again")
        }
        val guard = obd?.safetyGuard
        val out = ArrayList<BlockWrite>()
        for (change in plan.changes) {
            val result = writeBlock(a, sgbd, plan, change, guard)
            out += result
            if (!result.ok) break
        }
        // read everything again and check it against what the ECU must hold now
        val after = readAll(a, sgbd, module)
        return WriteReport(out, after, verification = plan.verify(after))
    }

    private fun writeBlock(a: CableAccess, sgbd: String, plan: CodingPlan, change: CodingPlan.Change, guard: SafetyGuard?): BlockWrite {
        val module = plan.module
        val block = change.block
        val mask = plan.checkedMask(module.blocks.indexOf(block))
        fun written(data: ByteArray) = data.indices.all { i -> (data[i].toInt() and mask[i].toInt()) == (change.after[i].toInt() and mask[i].toInt()) }
        var status = ""
        for (attempt in 1..WriteAttempts) {
            status = try {
                val run = { a.executeJob(sgbd, "C_C_AUFTRAG", CodingBuffer.build(module, block, change.after)).drop(1) }
                val sets = guard?.withCodingWrite(run) ?: run()
                sets.lastOrNull()?.get("JOB_STATUS")?.opData as? String ?: "no status"
            } catch (e: Exception) {
                EdiabasJobRunner.describe(e)
            }
            // whatever the job said, what does the ECU hold now?
            val (back, error) = readBlockChecked(a, sgbd, module, block)
            when {
                back == null -> return BlockWrite(block, false, "write: $status; read back failed ($error): state unknown, read again and restore the backup if needed")
                written(back) -> return BlockWrite(block, true, if (status == "OKAY") "OK" else "OK (job: $status, data read back)")
                back.contentEquals(change.before) && attempt < WriteAttempts -> Unit // not written: once more
                back.contentEquals(change.before) -> return BlockWrite(block, false, "not written ($status): the ECU kept its data")
                else -> return BlockWrite(block, false, "write: $status; the ECU holds ${back.hex()}: restore the backup")
            }
        }
        return BlockWrite(block, false, status)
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
        const val ReadAttempts = 3
        const val WriteAttempts = 2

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
