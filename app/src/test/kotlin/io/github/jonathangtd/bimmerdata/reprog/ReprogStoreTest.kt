/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.reprog

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ReprogStoreTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `a read cut short resumes with its blocks`() {
        val store = ReprogStore(dir)
        val end = 0x70000L + 254 * 4 - 1
        val (state, started) = store.partial("ems2k", "car-1", 0x70000, end, 254)
        assertNull(started)
        state.done.set(0)
        state.done.set(2)
        state.data[0] = 0x42
        state.data[254 * 2] = 0x43
        store.savePartial("ems2k", "car-1", state, 1000)
        val (again, started2) = store.partial("ems2k", "car-1", 0x70000, end, 254)
        assertEquals(1000L, started2)
        assertEquals(listOf(0, 2), (0 until again.blocks).filter { again.done[it] })
        assertEquals(0x42.toByte(), again.data[0])
        assertEquals(0x43.toByte(), again.data[254 * 2])
        // another block size: not the same read
        assertEquals(0, store.partial("ems2k", "car-1", 0x70000, end, 128).first.done.cardinality())
        store.dropPartial("ems2k", "car-1", 0x70000, end)
        assertNull(store.partial("ems2k", "car-1", 0x70000, end, 254).second)
    }

    @Test
    fun `finished reads with their record`() {
        val store = ReprogStore(dir)
        val ident = listOf("ID_BMW_NR" to "7545150")
        val name = ReprogStore.fileName(1_765_000_000_000, "Mini R50", "ems2k", ident)
        assertTrue(name.endsWith("_Mini_R50_EMS2K_7545150.bin"), name)
        val rec = FlashReadRecord("car-1", "Mini R50", "ems2k", "EMS2000", 0x70000, 0xEFFFF, 1_765_000_000_000, 1000, ident, name, "raw.bin", "modulo", listOf(SumRecord("boot", 1, 1)))
        store.saveRead(rec, byteArrayOf(1, 2, 3), byteArrayOf(3, 2, 1))
        assertEquals(listOf(rec), store.reads())
        assertArrayEquals(byteArrayOf(1, 2, 3), store.file(name).readBytes())
        assertArrayEquals(byteArrayOf(3, 2, 1), store.file("raw.bin").readBytes())
        store.delete(rec)
        assertTrue(store.reads().isEmpty())
        assertTrue(dir.listFiles()!!.isEmpty())
    }
}
