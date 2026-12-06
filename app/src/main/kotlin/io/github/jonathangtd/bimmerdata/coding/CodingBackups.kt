/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.coding

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

/** Why a backup was taken. */
@Serializable
enum class BackupReason { Read, BeforeWrite, AfterWrite }

/**
 * The coding data of one ECU as read from the car (every block, hexadecimal), with what is needed
 * to decode it again and to write it back: chassis, coding data file, coding index, SGBD.
 */
@Serializable
data class CodingBackup(
    val carId: String,
    val carLabel: String,
    val chassis: String,
    /** Coding data name, e.g. KMB_R50. */
    val dataName: String,
    /** Coding data file, e.g. KMB_R50.C07. */
    val fileName: String,
    val codingIndex: Int,
    val sgbd: String,
    val atMs: Long,
    val reason: BackupReason,
    /** Block key (B<number> / A<address>) -> bytes in hexadecimal. */
    val blocks: Map<String, String>,
) {
    fun bytes(): Map<String, ByteArray> = blocks.mapValues { (_, hex) -> hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }

    companion object {
        fun hex(blocks: Map<String, ByteArray>): Map<String, String> =
            blocks.mapValues { (_, b) -> b.joinToString("") { "%02X".format(it.toInt() and 0xFF) } }
    }
}

/**
 * Coding backups of every car, one JSON file each: `<dir>/<car>/<data name>/<time>.json`. Every
 * read of the coding is kept (never deleted by the app unless the user asks), so the state before
 * any write can always be found again. Pure JVM.
 */
class CodingBackupStore(private val dir: File) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun save(backup: CodingBackup): File {
        val folder = File(File(dir, safe(backup.carId)), safe(backup.dataName))
        folder.mkdirs()
        var file = File(folder, "${backup.atMs}.json")
        var n = 1
        while (file.exists()) file = File(folder, "${backup.atMs}-${n++}.json")
        val tmp = File(folder, file.name + ".tmp")
        tmp.writeText(json.encodeToString(CodingBackup.serializer(), backup))
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw java.io.IOException("Cannot write $file")
        }
        return file
    }

    /** Backups of one ECU of one car, newest first. */
    fun list(carId: String, dataName: String): List<CodingBackup> =
        File(File(dir, safe(carId)), safe(dataName)).listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { f -> runCatching { json.decodeFromString(CodingBackup.serializer(), f.readText()) }.getOrNull() }
            ?.sortedByDescending { it.atMs }.orEmpty()

    /** Every backup of a car, newest first. */
    fun listCar(carId: String): List<CodingBackup> =
        File(dir, safe(carId)).listFiles { f -> f.isDirectory }?.flatMap { list(carId, it.name) }?.sortedByDescending { it.atMs }.orEmpty()

    fun delete(backup: CodingBackup): Boolean {
        val folder = File(File(dir, safe(backup.carId)), safe(backup.dataName))
        return folder.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.firstOrNull { f -> runCatching { json.decodeFromString(CodingBackup.serializer(), f.readText()) }.getOrNull() == backup }
            ?.delete() ?: false
    }

    private fun safe(name: String): String = name.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9_.-]"), "_").ifEmpty { "_" }
}
