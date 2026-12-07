/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.coding

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

/** A codable ECU that answered in the car: its coding data, SGBD and coding index. */
@Serializable
data class DetectedCodingEcu(
    val family: String,
    val dataName: String,
    val sgbd: String,
    val codingIndex: Int,
    /** The NCS data has a coding data file for this index. */
    val hasData: Boolean,
)

/** The last detection of the codable ECUs of one car (for one chassis of the NCS data). */
@Serializable
data class CodingDetection(val carId: String, val chassis: String, val atMs: Long, val ecus: List<DetectedCodingEcu>)

/**
 * Detections per car, one JSON file each (`<dir>/<car>.json`): the coding screen shows the ECUs
 * found the last time instead of asking the car again at each visit. Pure JVM.
 */
class CodingDetectionStore(private val dir: File) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun load(carId: String, chassis: String): CodingDetection? =
        runCatching { json.decodeFromString(CodingDetection.serializer(), file(carId).readText()) }.getOrNull()?.takeIf { it.chassis == chassis }

    fun save(d: CodingDetection) {
        dir.mkdirs()
        val f = file(d.carId)
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(json.encodeToString(CodingDetection.serializer(), d))
        if (!tmp.renameTo(f)) {
            tmp.delete()
            throw java.io.IOException("Cannot write $f")
        }
    }

    private fun file(carId: String) = File(dir, carId.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9_.-]"), "_").ifEmpty { "_" } + ".json")

    companion object {
        /**
         * The ECUs to keep from all those that answered: in a family with several answering
         * variants (e.g. the airbag ECUs MRS4 / MRS5K at the same address), only those whose coding
         * index has a data file, when there is one.
         */
        fun keep(found: List<DetectedCodingEcu>): List<DetectedCodingEcu> =
            found.groupBy { it.family }.values.flatMap { list -> list.filter { it.hasData }.ifEmpty { list } }
    }
}
