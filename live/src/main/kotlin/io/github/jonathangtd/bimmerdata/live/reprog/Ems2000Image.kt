/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.reprog

/**
 * Checks of a Siemens EMS2000 flash (MINI R50 / R53 DME, 512 kB): which order of the bytes is the
 * one of the reprogramming tools, and the three CRC-16/ARC sums (boot, program, calibration).
 * Same algorithm as `outils/lire_flash.py` of the ems2k-r50 project.
 *
 * READ_MEMORY gives the flash at 0x70000-0xEFFFF. Two orders are possible: the order of the
 * addresses ("raw", offset = address - 0x70000) and offset = address modulo 0x80000 (calibration
 * at 0x70000-0x7FFFF, program at 0x00000-0x6FFFF, as the long pointers of the code suggest). The
 * right one holds the CRC table at 0x11232.
 */
object Ems2000Image {
    const val FlashStart = 0x70000L
    const val Size = 0x80000
    const val CrcTable = 0x11232

    private val arc: IntArray = IntArray(256) { i ->
        var c = i
        repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xA001 else c ushr 1 }
        c
    }

    /** The CRC-16/ARC table (also what the image holds at [CrcTable]). */
    fun arcTable(): IntArray = arc.copyOf()

    /** A sum: computed, stored in the image; [computed] -1 when the header is not recognized. */
    data class Sum(val name: String, val computed: Int, val stored: Int) {
        val ok: Boolean get() = computed >= 0 && computed == stored
    }

    data class Check(
        /** The image in the reprogramming tools' order (512 kB), or null when neither order has the CRC table. */
        val image: ByteArray?,
        /** "modulo" (offset = address mod 0x80000) or "raw" (order of the addresses). */
        val order: String?,
        val sums: List<Sum>,
    ) {
        val ok: Boolean get() = image != null && sums.isNotEmpty() && sums.all { it.ok }
    }

    /** [raw] (address order) with offset = address modulo 0x80000. */
    fun moduloOrder(raw: ByteArray): ByteArray {
        val modulo = ByteArray(Size)
        for (i in 0 until Size) modulo[((FlashStart + i) % Size).toInt()] = raw[i]
        return modulo
    }

    /** [raw]: the 512 kB read at 0x70000-0xEFFFF in address order. */
    fun check(raw: ByteArray): Check {
        require(raw.size == Size) { "${raw.size} bytes, 512 kB expected" }
        val modulo = moduloOrder(raw)
        val (image, order) = when {
            hasCrcTable(modulo) -> modulo to "modulo"
            hasCrcTable(raw) -> raw to "raw"
            else -> return Check(null, null, emptyList())
        }
        return Check(image, order, sums(image))
    }

    fun hasCrcTable(img: ByteArray): Boolean = img.size == Size && (0 until 256).all { word(img, CrcTable + 2 * it) == arc[it] }

    private fun word(img: ByteArray, i: Int): Int = (img[i].toInt() and 0xFF) or ((img[i + 1].toInt() and 0xFF) shl 8)

    private fun longPointer(img: ByteArray, i: Int): Int {
        val a = word(img, i + 2) * 0x10000 + word(img, i)
        return if (a >= 0x80000) a - 0x80000 else a
    }

    fun crc(img: ByteArray, start: Int, ranges: List<Pair<Int, Int>>): Int {
        var acc = start
        for ((from, to) in ranges) for (a in from..to) acc = (acc ushr 8) xor arc[(acc xor img[a].toInt()) and 0xFF]
        return acc and 0xFFFF
    }

    /** The boot, program and calibration sums (headers at 0x3ED4, 0x10010, 0x77FE0). */
    fun sums(img: ByteArray): List<Sum> {
        fun ranges(base: Int, count: Int): List<Pair<Int, Int>> {
            if (count > 64) throw IndexOutOfBoundsException("too many ranges")
            return (0 until count).map { k -> longPointer(img, base + 8 * k) to longPointer(img, base + 4 + 8 * k) }
        }
        val headers = listOf(
            Triple("boot", 0x3ED4) { word(img, 0x3FE6) to listOf(longPointer(img, 0x3ED8) to longPointer(img, 0x3EDC)) },
            Triple("program", 0x10010) { word(img, longPointer(img, 0x10B9C)) to ranges(0x10014, word(img, 0x10012)) },
            Triple("calibration", 0x77FE0) { word(img, longPointer(img, 0x10BBC)) to ranges(0x77FE4, img[0x77FE2].toInt() and 0xFF) },
        )
        return headers.map { (name, storedAt, header) ->
            val stored = word(img, storedAt)
            try {
                val (start, r) = header()
                if (r.isEmpty() || r.any { (a, b) -> a < 0 || b < a || b >= img.size }) throw IndexOutOfBoundsException("range outside the image")
                Sum(name, crc(img, start, r), stored)
            } catch (_: IndexOutOfBoundsException) {
                Sum(name, -1, stored)
            }
        }
    }
}
