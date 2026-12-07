/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.coding

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CodingDetectionStoreTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `saved per car and chassis`() {
        val store = CodingDetectionStore(dir)
        val d = CodingDetection("car-1", "R50", 1000, listOf(DetectedCodingEcu("KMB", "KMB_R50", "KOMBI50F", 0x11, true)))
        store.save(d)
        assertEquals(d, store.load("car-1", "R50"))
        assertNull(store.load("car-1", "E89"), "another chassis: detect again")
        assertNull(store.load("car-2", "R50"))
    }

    @Test
    fun `of several answering variants of a family, those with coding data are kept`() {
        val found = listOf(
            DetectedCodingEcu("ABG", "MRS4_12", "MRS4", 0x50, false),
            DetectedCodingEcu("ABG", "MRS5K", "MRS5K", 0x22, true),
            DetectedCodingEcu("KMB", "KMB_R50", "KOMBI50F", 0x30, false),
        )
        val kept = CodingDetectionStore.keep(found)
        assertEquals(listOf("MRS5K", "KMB_R50"), kept.map { it.dataName }, "the ABG variant without data goes; KMB stays (only one)")
    }
}
