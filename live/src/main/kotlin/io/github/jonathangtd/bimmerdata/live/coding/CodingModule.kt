/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.coding

import java.util.Locale

/** How the ECU stores its coding data (SPEICHERORG). */
enum class MemoryOrder(val wordBytes: Int, val msbFirst: Boolean) {
    Byte(1, true), WordMsb(2, true), WordLsb(2, false), DwordMsb(4, true), DwordLsb(4, false);

    companion object {
        fun of(text: String?): MemoryOrder = when (text?.uppercase(Locale.ROOT)) {
            "WORDMSB" -> WordMsb
            "WORDLSB" -> WordLsb
            "DWORDMSB" -> DwordMsb
            "DWORDLSB" -> DwordLsb
            else -> Byte
        }
    }
}

enum class BlockKind { Coding, Manufacturer, Reserved }

/** One block of the coding data: read and written whole. */
data class CodingBlock(
    val kind: BlockKind,
    /** Block number (block addressing), null with free addressing. */
    val number: Long?,
    /** Start address: in the block (block addressing, normally 0) or in the ECU (free addressing). */
    val address: Long,
    val length: Int,
    val name: String,
) {
    val key: String get() = number?.let { "B$it" } ?: "A$address"
}

/**
 * Where a value lives: [length] bytes at [offset] of block [block], masked with [masks] repeated
 * over the bytes (one mask byte per byte of a storage word).
 */
data class CodingLocation(val block: Int, val offset: Int, val length: Int, val masks: List<Int>)

/** A choice of a parameter: its keyword id (SWTPSW) and the value it stands for. */
class CodingOption(val pswId: Int, val data: ByteArray) {
    val hex: String get() = data.hex()
}

/** One coding operation (OPERATION column): `op` is the ASCII operator, applied in the read direction. */
data class CodingOperation(val op: Char, val operand: Long)

/** One parameter (FSW) of the ECU. */
sealed class CodingParameter {
    abstract val fswId: Int
    abstract val location: CodingLocation
    /** The INDEX column (letter flags of the BMW data), kept for display. */
    abstract val flag: Int?

    /** A value from a list ([options]). */
    class Choice(
        override val fswId: Int,
        override val location: CodingLocation,
        override val flag: Int?,
        val options: List<CodingOption>,
        /** INDIVID: only used by the individual (customer) coding. */
        val individual: Boolean,
    ) : CodingParameter()

    /** A value stored as such (PARZUWEISUNG_DIR): number, characters... */
    class Direct(
        override val fswId: Int,
        override val location: CodingLocation,
        override val flag: Int?,
        val operations: List<CodingOperation>,
        /** EINHEIT: 'h' binary value, 'd' decimal, 'a' ASCII character... */
        val unit: Char?,
    ) : CodingParameter()
}

/** Bits the data marks as unused, and the value NCS Expert writes there. */
data class UnusedBits(val location: CodingLocation, val value: ByteArray)

/**
 * The coding description of one ECU and coding index: one `*.Cxx` file (e.g. `KMB_R50.C07`, the
 * suffix is the coding index in hexadecimal). Pure data: [decode] turns the bytes of the blocks
 * into values, [encode] the other way round.
 */
class CodingModule(
    val fileName: String,
    val codingIndexes: List<Int>,
    val order: MemoryOrder,
    val blockAddressing: Boolean,
    val deliveryState: List<Int>,
    val blocks: List<CodingBlock>,
    val parameters: List<CodingParameter>,
    val unused: List<UnusedBits>,
    /** Rows the model could not place (unknown block...): shown, never written. */
    val warnings: List<String>,
) {
    /** The value of one parameter in the data read from the ECU. */
    sealed class Value {
        abstract val parameter: CodingParameter
        /** The masked bytes of the parameter, as stored. */
        abstract val raw: ByteArray

        /** [option] is the stored choice; null when the bytes match none of the options. */
        class Chosen(override val parameter: CodingParameter.Choice, override val raw: ByteArray, val option: CodingOption?, val unpacked: ByteArray) : Value()

        class Plain(override val parameter: CodingParameter.Direct, override val raw: ByteArray, val unpacked: ByteArray, val number: Long?, val text: String?) : Value()

        /** The block of the parameter was not read. */
        class Missing(override val parameter: CodingParameter) : Value() {
            override val raw: ByteArray = ByteArray(0)
        }
    }

    fun decode(blocks: Map<String, ByteArray>): List<Value> = parameters.map { decode(it, blocks) }

    fun decode(p: CodingParameter, data: Map<String, ByteArray>): Value {
        val bytes = data[this.blocks[p.location.block].key] ?: return Value.Missing(p)
        if (p.location.offset + p.location.length > bytes.size) return Value.Missing(p)
        val units = unpack(bytes, p.location)
        val raw = ByteArray(p.location.length) { i ->
            (bytes[p.location.offset + i].toInt() and maskAt(p.location, i)).toByte()
        }
        return when (p) {
            is CodingParameter.Choice -> {
                val option = p.options.firstOrNull { o -> sameValue(o.data, units, p.location) }
                Value.Chosen(p, raw, option, units)
            }
            is CodingParameter.Direct -> {
                val number = if (units.size <= 8) {
                    var v = 0L
                    for (b in units) v = (v shl 8) or (b.toLong() and 0xFF)
                    applyOperations(v, p.operations)
                } else {
                    null
                }
                val text = if (p.unit == 'a' && p.operations.isEmpty()) String(units, Charsets.ISO_8859_1).trimEnd('\u0000') else null
                Value.Plain(p, raw, units, number, text)
            }
        }
    }

    /**
     * Writes [option] of [p] into [data] (the blocks as read). Returns the new blocks; only the
     * masked bits of the parameter change.
     */
    fun encode(data: Map<String, ByteArray>, p: CodingParameter, value: ByteArray): Map<String, ByteArray> {
        val key = blocks[p.location.block].key
        val bytes = (data[key] ?: throw IllegalStateException("block ${blocks[p.location.block].name} not read")).copyOf()
        if (p.location.offset + p.location.length > bytes.size) throw IllegalStateException("${blocks[p.location.block].name}: block shorter than expected")
        pack(bytes, p.location, value)
        return data + (key to bytes)
    }

    /** Value of a [CodingParameter.Direct] from a number typed by the user (inverse operations); null if not possible. */
    fun directBytes(p: CodingParameter.Direct, number: Long): ByteArray? {
        var v = number
        for (o in p.operations.asReversed()) {
            v = when (o.op) {
                '+' -> v - o.operand
                '-' -> v + o.operand
                '!' -> v.inv() and 0xFFFFFFFFL
                '^' -> v xor o.operand
                '>' -> v shl o.operand.toInt()
                '*' -> if (o.operand != 0L && v % o.operand == 0L) v / o.operand else return null
                '/' -> v * o.operand
                else -> return null
            }
        }
        val n = units(p.location)
        val widthBits = valueBits(p.location)
        if (widthBits < 63 && (v < 0 || v >= (1L shl widthBits))) return null
        val out = ByteArray(n)
        for (i in n - 1 downTo 0) {
            out[i] = (v and 0xFF).toByte()
            v = v shr 8
        }
        return out
    }

    /** Number of value bits a location can hold (sum of the mask bits). */
    fun valueBits(loc: CodingLocation): Int = (0 until loc.length).sumOf { Integer.bitCount(maskAt(loc, it)) }

    private fun applyOperations(start: Long, ops: List<CodingOperation>): Long {
        var v = start
        for (o in ops) {
            v = when (o.op) {
                '!' -> v.inv() and 0xFFFFFFFFL
                '&' -> v and o.operand
                '*' -> v * o.operand
                '+' -> v + o.operand
                '-' -> v - o.operand
                '/' -> if (o.operand != 0L) v / o.operand else v
                '>' -> v ushr o.operand.toInt()
                '^' -> v xor o.operand
                '|' -> v or o.operand
                else -> v
            }
        }
        return v
    }

    private fun maskAt(loc: CodingLocation, i: Int): Int = if (loc.masks.isEmpty()) 0xFF else loc.masks[i % loc.masks.size]

    /** Bytes of one storage word (the masks repeat per word); 1 when the length is not a multiple. */
    private fun wordSize(loc: CodingLocation): Int {
        val w = loc.masks.size.coerceAtLeast(1)
        return if (w > 1 && loc.length % w == 0) w else 1
    }

    /** Length of the unpacked value: one byte per stored byte, the bits of each word shifted down to bit 0. */
    private fun units(loc: CodingLocation): Int = loc.length

    /**
     * The value of [loc]: for each storage word, its masked bits shifted down to bit 0 (the data
     * of the options and of the direct values is stored that way), in the order of the bytes.
     */
    private fun unpack(bytes: ByteArray, loc: CodingLocation): ByteArray {
        val w = wordSize(loc)
        val out = ByteArray(loc.length)
        var i = 0
        while (i < loc.length) {
            val word = readWord(bytes, loc.offset + i, w)
            val mask = maskWord(loc, i, w)
            val value = if (mask == 0L) 0L else (word and mask) ushr java.lang.Long.numberOfTrailingZeros(mask)
            writeWordBigEndian(out, i, w, value)
            i += w
        }
        return out
    }

    private fun pack(bytes: ByteArray, loc: CodingLocation, value: ByteArray) {
        require(value.size == loc.length) { "value of ${value.size} bytes for a ${loc.length}-byte parameter" }
        val w = wordSize(loc)
        var i = 0
        while (i < loc.length) {
            val mask = maskWord(loc, i, w)
            if (mask != 0L) {
                var v = 0L
                for (k in 0 until w) v = (v shl 8) or (value[i + k].toLong() and 0xFF)
                val shift = java.lang.Long.numberOfTrailingZeros(mask)
                if ((v shl shift) and mask.inv() and wordLimit(w) != 0L) throw IllegalArgumentException("value does not fit the mask")
                val word = readWord(bytes, loc.offset + i, w)
                writeWord(bytes, loc.offset + i, w, (word and mask.inv()) or ((v shl shift) and mask))
            }
            i += w
        }
    }

    private fun sameValue(option: ByteArray, units: ByteArray, loc: CodingLocation): Boolean {
        if (option.size != units.size) return false
        val w = wordSize(loc)
        var i = 0
        while (i < loc.length) {
            val mask = maskWord(loc, i, w)
            val limit = if (mask == 0L) 0L else mask ushr java.lang.Long.numberOfTrailingZeros(mask)
            var a = 0L
            var b = 0L
            for (k in 0 until w) {
                a = (a shl 8) or (option[i + k].toLong() and 0xFF)
                b = (b shl 8) or (units[i + k].toLong() and 0xFF)
            }
            if ((a and limit) != (b and limit)) return false
            i += w
        }
        return true
    }

    private fun wordLimit(w: Int): Long = if (w >= 8) -1L else (1L shl (8 * w)) - 1

    /** Mask of the word at byte [i] of the location, as a number in the ECU's byte order. */
    private fun maskWord(loc: CodingLocation, i: Int, w: Int): Long {
        val m = ByteArray(w) { k -> maskAt(loc, i + k).toByte() }
        return toNumber(m, 0, w)
    }

    private fun readWord(bytes: ByteArray, at: Int, w: Int): Long = toNumber(bytes, at, w)

    private fun toNumber(b: ByteArray, at: Int, w: Int): Long {
        var v = 0L
        if (order.msbFirst || w == 1) {
            for (k in 0 until w) v = (v shl 8) or (b[at + k].toLong() and 0xFF)
        } else {
            for (k in w - 1 downTo 0) v = (v shl 8) or (b[at + k].toLong() and 0xFF)
        }
        return v
    }

    private fun writeWord(bytes: ByteArray, at: Int, w: Int, value: Long) {
        var v = value
        if (order.msbFirst || w == 1) {
            for (k in w - 1 downTo 0) {
                bytes[at + k] = (v and 0xFF).toByte()
                v = v shr 8
            }
        } else {
            for (k in 0 until w) {
                bytes[at + k] = (v and 0xFF).toByte()
                v = v shr 8
            }
        }
    }

    private fun writeWordBigEndian(out: ByteArray, at: Int, w: Int, value: Long) {
        var v = value
        for (k in w - 1 downTo 0) {
            out[at + k] = (v and 0xFF).toByte()
            v = v shr 8
        }
    }

    companion object {
        /** Coding index of a `*.Cxx` file name (hexadecimal suffix), null if it is not one. */
        fun indexOfFileName(name: String): Int? {
            val ext = name.substringAfterLast('.', "")
            if (ext.length != 3 || !ext.startsWith('C', ignoreCase = true)) return null
            return ext.substring(1).toIntOrNull(16)
        }

        fun from(fileName: String, file: NcsFile): CodingModule {
            val warnings = ArrayList<String>()
            val org = file.first("SPEICHERORG")
            val order = MemoryOrder.of(org?.string("STRUKTUR"))
            val blockAddressing = org?.string("TYP")?.uppercase(Locale.ROOT) != "FREI"
            val indexRow = file.first("SGID_CODIERINDEX")
            val indexes = buildList {
                indexRow?.int("WERT")?.let { add(it) }
                addAll(indexRow?.ints("WERT2").orEmpty())
            }.ifEmpty { listOfNotNull(indexOfFileName(fileName)) }
            val blocks = ArrayList<CodingBlock>()
            for (r in file.rows) {
                val kind = when (r.table) {
                    "CODIERDATENBLOCK" -> BlockKind.Coding
                    "HERSTELLERDATENBLOCK" -> BlockKind.Manufacturer
                    "RESERVIERTDATENBLOCK" -> BlockKind.Reserved
                    else -> continue
                }
                blocks += CodingBlock(kind, r.long("BLOCKNR"), r.long("WORTADR") ?: 0, r.int("BYTEADR") ?: 0, r.string("BEZEICHNUNG") ?: "")
            }

            fun locate(r: NcsFile.Row): CodingLocation? {
                val blockNr = r.long("BLOCKNR")
                val address = r.long("WORTADR") ?: return null
                val length = r.int("BYTEADR") ?: return null
                val masks = r.ints("MASKE")
                val index = if (blockAddressing && blockNr != null) {
                    blocks.indexOfFirst { it.number == blockNr }.takeIf { it >= 0 }?.let { it to (address - blocks[it].address) }
                } else {
                    blocks.indexOfFirst { b -> address >= b.address && address + length <= b.address + b.length }
                        .takeIf { it >= 0 }?.let { it to (address - blocks[it].address) }
                }
                if (index == null) {
                    warnings += "${r.table} FSW ${r.int("FSW") ?: "-"}: no block for ${blockNr ?: "-"}/$address"
                    return null
                }
                val (block, offset) = index
                if (offset < 0 || offset + length > blocks[block].length) {
                    warnings += "${r.table} FSW ${r.int("FSW") ?: "-"}: outside block ${blocks[block].name}"
                    return null
                }
                return CodingLocation(block, offset.toInt(), length, masks)
            }

            val parameters = ArrayList<CodingParameter>()
            val unused = ArrayList<UnusedBits>()
            var choice: Triple<NcsFile.Row, CodingLocation, MutableList<CodingOption>>? = null
            var pendingUnused: CodingLocation? = null

            fun closeChoice() {
                choice?.let { (row, loc, options) ->
                    parameters += CodingParameter.Choice(row.int("FSW") ?: 0, loc, row.int("INDEX"), options.toList(), (row.int("INDIVID") ?: 0) != 0)
                }
                choice = null
            }

            for (r in file.rows) {
                when (r.table) {
                    "PARZUWEISUNG_FSW" -> {
                        closeChoice()
                        val loc = locate(r) ?: continue
                        choice = Triple(r, loc, ArrayList())
                    }
                    "PARZUWEISUNG_PSW1" -> choice?.third?.add(CodingOption(r.int("PSW") ?: 0, r.ints("DATUM").map { it.toByte() }.toByteArray()))
                    "PARZUWEISUNG_PSW2" -> choice?.third?.let { list ->
                        val last = list.removeLastOrNull() ?: return@let
                        list += CodingOption(last.pswId, last.data + r.ints("DATUM").map { it.toByte() }.toByteArray())
                    }
                    "PARZUWEISUNG_DIR" -> {
                        closeChoice()
                        val loc = locate(r) ?: continue
                        val ops = r.byteLists("OPERATION").flatMap { bytes ->
                            (0 until bytes.size / 5).map { k ->
                                var operand = 0L
                                for (j in 4 downTo 1) operand = (operand shl 8) or (bytes[k * 5 + j].toLong() and 0xFF)
                                CodingOperation((bytes[k * 5].toInt() and 0xFF).toChar(), operand)
                            }
                        }
                        parameters += CodingParameter.Direct(r.int("FSW") ?: 0, loc, r.int("INDEX"), ops, r.int("EINHEIT")?.toChar())
                    }
                    "UNBELEGT1" -> {
                        closeChoice()
                        pendingUnused = locate(r)
                    }
                    "UNBELEGT2" -> {
                        pendingUnused?.let { unused += UnusedBits(it, r.ints("WERT").map { v -> v.toByte() }.toByteArray()) }
                        pendingUnused = null
                    }
                    else -> if (r.table.endsWith("DATENBLOCK")) closeChoice()
                }
            }
            closeChoice()
            return CodingModule(
                fileName, indexes, order, blockAddressing,
                file.first("ANLIEFERZUSTAND")?.ints("WERT").orEmpty(),
                blocks, parameters, unused, warnings,
            )
        }
    }
}

internal fun ByteArray.hex(sep: String = " "): String = joinToString(sep) { String.format("%02X", it.toInt() and 0xFF) }
