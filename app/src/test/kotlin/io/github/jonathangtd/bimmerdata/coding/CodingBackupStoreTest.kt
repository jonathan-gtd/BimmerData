/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.coding

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CodingBackupStoreTest {
    @TempDir
    lateinit var dir: File

    private fun backup(at: Long, reason: BackupReason = BackupReason.Read, data: String = "0A14B8") =
        CodingBackup("car-1", "Mini", "R50", "KMB_R50", "KMB_R50.C11", 0x11, "KOMBI50F", at, reason, mapOf("B1" to data))

    @Test
    fun `every backup is kept, newest first, and reads back the same bytes`() {
        val store = CodingBackupStore(dir)
        store.save(backup(1000))
        store.save(backup(3000, BackupReason.AfterWrite, "0B14B8"))
        store.save(backup(2000, BackupReason.BeforeWrite))
        store.save(backup(2000, BackupReason.BeforeWrite)) // same time: a second file, nothing replaced
        val list = store.list("car-1", "KMB_R50")
        assertEquals(listOf(3000L, 2000L, 2000L, 1000L), list.map { it.atMs })
        assertArrayEquals(byteArrayOf(0x0B, 0x14, 0xB8.toByte()), list.first().bytes()["B1"])
        assertEquals(mapOf("B1" to "0B14B8"), CodingBackup.hex(list.first().bytes()))
        assertEquals(4, store.listCar("car-1").size)
        assertTrue(store.list("car-2", "KMB_R50").isEmpty())

        assertTrue(store.delete(list.last()))
        assertEquals(3, store.list("car-1", "KMB_R50").size)
        assertTrue(dir.walkTopDown().none { it.name.endsWith(".tmp") })
    }
}
