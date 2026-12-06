/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.coding

import java.io.File

class NcsFormatException(message: String) : Exception(message)

/**
 * One binary file of the NCS Expert data (`DATEN`): coding descriptions (`*.Cxx`), ECU selection
 * (`<BR>SGET.000`), keyword tables (`SWTFSW*.DAT`, `SWTPSW*.DAT`), chassis index (`BR_REF.DAT`)...
 *
 * The file is a stream of frames `size:u8 type:u16le payload[size] check:u8` where `check` is the
 * XOR of every byte before it in the frame. Types 0x0100 / 0x0200 are the file signature, 0x0300 /
 * 0x0400 / 0x0500 declare a table (id + name, format string, column names), 0xFF00 ends the
 * declarations; any other type is a row of the table whose id it is. Rows keep the file order,
 * which matters: the value rows of a coding parameter follow the parameter row.
 *
 * Format string: `B` u8, `W` u16le, `L` u32le, `S` NUL-terminated Latin-1 string, `A` u8 length +
 * that many bytes; `{X}` optional (a presence byte, then X when it is not 0); `(XY..)` a list (u16le
 * count, then that many groups). A row shorter than its format leaves the last columns empty.
 */
class NcsFile(val tables: List<Table>, val rows: List<Row>) {

    class Table(val id: Int, val name: String, val format: String, val columns: List<String>) {
        internal val fields: List<Field> = parseFormat(format)
    }

    class Row(val table: String, private val values: Map<String, Any?>) {
        operator fun get(column: String): Any? = values[column]

        fun int(column: String): Int? = when (val v = values[column]) {
            is Int -> v
            is Long -> v.toInt()
            else -> null
        }

        fun long(column: String): Long? = when (val v = values[column]) {
            is Int -> v.toLong()
            is Long -> v
            else -> null
        }

        fun string(column: String): String? = values[column] as? String

        fun bytes(column: String): ByteArray? = values[column] as? ByteArray

        /** A list of single bytes / words, e.g. MASKE, DATUM, WERT. */
        fun ints(column: String): List<Int> = (values[column] as? List<*>)?.mapNotNull {
            when (it) {
                is Int -> it
                is Long -> it.toInt()
                else -> null
            }
        } ?: listOfNotNull(int(column))

        /** A list of byte strings (`(A)` columns, e.g. OPERATION). */
        fun byteLists(column: String): List<ByteArray> = (values[column] as? List<*>)?.filterIsInstance<ByteArray>() ?: emptyList()

        override fun toString(): String = "$table ${values.entries.joinToString { (k, v) -> "$k=${show(v)}" }}"

        private fun show(v: Any?): String = when (v) {
            is ByteArray -> v.joinToString("") { String.format("%02X", it.toInt() and 0xFF) }
            is List<*> -> v.joinToString(",", "(", ")") { show(it) }
            else -> v.toString()
        }
    }

    fun rows(table: String): List<Row> = rows.filter { it.table == table }

    fun first(table: String): Row? = rows.firstOrNull { it.table == table }

    internal sealed class Field {
        data class Scalar(val type: Char) : Field()
        data class Optional(val type: Char) : Field()
        data class Collection(val group: List<Char>) : Field()
    }

    companion object {
        private const val SIGNATURE1 = 0x0100
        private const val SIGNATURE2 = 0x0200
        private const val DECLARE = 0x0300
        private const val FORMAT = 0x0400
        private const val NAMES = 0x0500
        private const val END_OF_DECLARATIONS = 0xFF00

        fun read(file: File): NcsFile = try {
            parse(file.readBytes())
        } catch (e: NcsFormatException) {
            throw NcsFormatException("${file.name}: ${e.message}")
        }

        fun parse(data: ByteArray): NcsFile {
            val tables = LinkedHashMap<Int, Table>()
            val rows = ArrayList<Row>()
            var id = -1
            var name = ""
            var format = ""
            var pos = 0
            while (pos < data.size) {
                if (pos + 4 > data.size) throw NcsFormatException("truncated frame at 0x%X".format(pos))
                val size = data[pos].toInt() and 0xFF
                val type = (data[pos + 1].toInt() and 0xFF) or ((data[pos + 2].toInt() and 0xFF) shl 8)
                val end = pos + 3 + size
                if (end >= data.size) throw NcsFormatException("truncated frame at 0x%X".format(pos))
                var xor = 0
                for (i in pos until end) xor = xor xor (data[i].toInt() and 0xFF)
                if (xor != (data[end].toInt() and 0xFF)) throw NcsFormatException("check byte error at 0x%X".format(pos))
                val payload = data.copyOfRange(pos + 3, end)
                when (type) {
                    SIGNATURE1, SIGNATURE2, END_OF_DECLARATIONS -> Unit
                    DECLARE -> {
                        if (payload.size < 3) throw NcsFormatException("bad table declaration at 0x%X".format(pos))
                        id = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
                        name = cString(payload, 2)
                        format = ""
                    }
                    FORMAT -> format = cString(payload, 0)
                    NAMES -> {
                        if (id < 0) throw NcsFormatException("column names without table at 0x%X".format(pos))
                        tables[id] = Table(id, name, format, cString(payload, 0).split(',').map { it.trim() })
                    }
                    else -> {
                        val table = tables[type] ?: throw NcsFormatException("row of unknown table 0x%04X at 0x%X".format(type, pos))
                        rows += Row(table.name, decodeRow(table, payload))
                    }
                }
                pos = end + 1
            }
            return NcsFile(tables.values.toList(), rows)
        }

        private fun cString(b: ByteArray, from: Int): String {
            var end = from
            while (end < b.size && b[end].toInt() != 0) end++
            return String(b, from, end - from, Charsets.ISO_8859_1)
        }

        internal fun parseFormat(format: String): List<Field> {
            val out = ArrayList<Field>()
            var i = 0
            while (i < format.length) {
                when (val c = format[i]) {
                    '{' -> {
                        val close = format.indexOf('}', i)
                        if (close < 0) break // some files end the format mid-modifier: ignore the rest
                        format.substring(i + 1, close).forEach { out += Field.Optional(it) }
                        i = close + 1
                    }
                    '(' -> {
                        val close = format.indexOf(')', i)
                        if (close < 0) break
                        out += Field.Collection(format.substring(i + 1, close).toList())
                        i = close + 1
                    }
                    else -> {
                        out += Field.Scalar(c)
                        i++
                    }
                }
            }
            return out
        }

        private class Reader(val b: ByteArray) {
            var pos = 0
            val more: Boolean get() = pos < b.size

            fun u8(): Int {
                if (pos >= b.size) throw NcsFormatException("row too short")
                return b[pos++].toInt() and 0xFF
            }

            fun u16(): Int = u8() or (u8() shl 8)

            fun scalar(type: Char): Any = when (type) {
                'B' -> u8()
                'W' -> u16()
                'L' -> (u16().toLong() or (u16().toLong() shl 16))
                'S' -> {
                    val start = pos
                    while (pos < b.size && b[pos].toInt() != 0) pos++
                    val s = String(b, start, pos - start, Charsets.ISO_8859_1)
                    if (pos < b.size) pos++
                    s
                }
                'A' -> {
                    val n = u8()
                    if (pos + n > b.size) throw NcsFormatException("row too short")
                    b.copyOfRange(pos, pos + n).also { pos += n }
                }
                else -> throw NcsFormatException("unknown format character '$type'")
            }
        }

        private fun decodeRow(table: Table, payload: ByteArray): Map<String, Any?> {
            val r = Reader(payload)
            val values = LinkedHashMap<String, Any?>()
            table.fields.forEachIndexed { index, field ->
                val column = table.columns.getOrElse(index) { "#$index" }
                if (!r.more) {
                    values[column] = null
                    return@forEachIndexed
                }
                values[column] = when (field) {
                    is Field.Scalar -> r.scalar(field.type)
                    is Field.Optional -> if (r.u8() != 0) r.scalar(field.type) else null
                    is Field.Collection -> {
                        val count = r.u16()
                        List(count) {
                            if (field.group.size == 1) r.scalar(field.group[0]) else field.group.map { t -> r.scalar(t) }
                        }
                    }
                }
            }
            return values
        }
    }
}
