/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live.coding

import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** One codable ECU of a chassis, from `<BR>SGET.000` (SGAUSWAHL rows) and `<BR>SGFAM.DAT`. */
data class CodableEcu(
    /** Family short name (UMRSG / SGFAM), e.g. "KMB". */
    val family: String,
    /** Name of the coding data files, e.g. "KMB_R50" (files KMB_R50.C04, .C05...). */
    val dataName: String,
    /** SGBD the coding jobs run on (SGET), e.g. "KOMBI50F". */
    val sgbd: String,
    /** Coding indexes for which a data file is present, sorted. */
    val indexes: List<Int>,
    /** SGBD of the family in SGFAM when it is another one (older data: "KOMBIR50"); also has the coding jobs. */
    val familySgbd: String? = null,
) {
    /** SGBDs to try, in this order: the one of SGET, then the one of SGFAM. */
    val sgbds: List<String> get() = listOfNotNull(sgbd, familySgbd).distinct()
}

/** One chassis of the imported data: its folder and files. */
class NcsChassis internal constructor(
    /** Chassis name of the data, e.g. "R50", "E89". */
    val name: String,
    val dir: File,
) {
    @Volatile private var keywordsCache: NcsKeywords? = null
    @Volatile private var ecusCache: List<CodableEcu>? = null
    private val modules = ConcurrentHashMap<String, CodingModule>()

    /** Keyword tables of the folder (SWTFSW / SWTPSW, the highest version when there are several). */
    fun keywords(): NcsKeywords = keywordsCache ?: run {
        fun table(prefix: String): Map<Int, String> {
            val file = dir.listFiles()?.filter { it.isFile && it.name.uppercase(Locale.ROOT).startsWith(prefix) && it.name.uppercase(Locale.ROOT).endsWith(".DAT") }
                ?.maxByOrNull { it.name.uppercase(Locale.ROOT) } ?: return emptyMap()
            return NcsFile.read(file).rows("SWT_EINTRAG").mapNotNull { r -> r.int("KEYID")?.let { id -> r.string("KEYWORD")?.let { id to it } } }.toMap()
        }
        NcsKeywords(table("SWTFSW"), table("SWTPSW")).also { keywordsCache = it }
    }

    /** SGFAM.DAT: family -> SGBD of the family (text file: `S <family> <CABD> <SGBD> <ZCS> <FA>`). */
    fun families(): Map<String, String> {
        val file = NcsData.find(dir, "${name}SGFAM.DAT") ?: return emptyMap()
        return file.readLines(Charsets.ISO_8859_1).mapNotNull { line ->
            val f = line.trim().split(Regex("\\s+"))
            if (f.size >= 4 && f[0] == "S") f[1].uppercase(Locale.ROOT) to f[3].uppercase(Locale.ROOT) else null
        }.toMap()
    }

    /** The codable ECUs of the chassis (one entry per coding data name). */
    fun ecus(): List<CodableEcu> = ecusCache ?: run {
        val families = families()
        val sget = NcsData.find(dir, "${name}SGET.000")?.let { NcsFile.read(it) }
        val files = dir.listFiles()?.filter { it.isFile && CodingModule.indexOfFileName(it.name) != null }.orEmpty()
        val byName = files.groupBy { it.name.substringBeforeLast('.').uppercase(Locale.ROOT) }
        val out = LinkedHashMap<String, CodableEcu>()
        sget?.rows?.filter { it.table.startsWith("SGAUSWAHL") }?.forEach { r ->
            val dataName = r.string("SGNAME")?.uppercase(Locale.ROOT) ?: return@forEach
            val sgbd = r.string("SGBD")?.uppercase(Locale.ROOT) ?: return@forEach
            val indexes = byName[dataName]?.mapNotNull { CodingModule.indexOfFileName(it.name) }?.sorted().orEmpty()
            if (indexes.isEmpty() || dataName in out) return@forEach
            val family = r.string("UMRSG")?.uppercase(Locale.ROOT) ?: dataName
            out[dataName] = CodableEcu(family, dataName, sgbd, indexes, families[family]?.takeIf { it != sgbd })
        }
        out.values.sortedBy { it.family }.also { ecusCache = it }
    }

    /** The codable ECUs whose coding jobs run on [sgbd] (SGET or SGFAM; an SGBD file name, any case). */
    fun ecusForSgbd(sgbd: String): List<CodableEcu> {
        val name = sgbd.substringBeforeLast('.').uppercase(Locale.ROOT)
        return ecus().filter { name in it.sgbds }
    }

    /** The coding data of [ecu] for [codingIndex], null when this index has no data file. */
    fun module(ecu: CodableEcu, codingIndex: Int): CodingModule? {
        val fileName = "${ecu.dataName}.C%02X".format(codingIndex)
        modules[fileName]?.let { return it }
        val file = NcsData.find(dir, fileName) ?: return null
        return CodingModule.from(file.name.uppercase(Locale.ROOT), NcsFile.read(file)).also { modules[fileName] = it }
    }

    override fun toString(): String = "$name (${dir.name})"
}

/** Keyword id -> keyword (SWTFSW for the parameters, SWTPSW for the values). */
class NcsKeywords(val functions: Map<Int, String>, val values: Map<Int, String>) {
    fun function(id: Int): String = functions[id] ?: "FSW_%04X".format(id)
    fun value(id: Int): String = values[id] ?: "PSW_%04X".format(id)
    val isEmpty: Boolean get() = functions.isEmpty()

    /** Parameters the SGBD / ECU computes itself when coding (checksums): ids of their keywords. */
    val computed: Set<Int> by lazy {
        functions.filterValues { Regex("CHECKSUM|CHECK_SUM|PRUEFSUMME|CHKSUM|CRC", RegexOption.IGNORE_CASE).containsMatchIn(it) }.keys
    }
}

/**
 * English texts of the keywords (the `Translations.csv` of NcsDummy: `keyword,translation`),
 * looked up without case. Optional.
 */
class NcsTranslations(private val map: Map<String, String>) {
    fun of(keyword: String): String? = map[keyword.lowercase(Locale.ROOT)]
        ?: map[keyword.substringBefore('[').lowercase(Locale.ROOT)]?.let { t -> keyword.substringAfter('[', "").takeIf { it.isNotEmpty() }?.let { "$t [$it" } ?: t }

    val size: Int get() = map.size

    companion object {
        val Empty = NcsTranslations(emptyMap())

        fun read(file: File): NcsTranslations {
            val map = HashMap<String, String>()
            file.readLines(Charsets.ISO_8859_1).forEach { line ->
                val fields = csvFields(line)
                if (fields.size >= 2 && fields[1].isNotBlank() && fields[0] !in setOf("CONTRIBUTORS", "LASTMODIFIED")) {
                    map[fields[0].lowercase(Locale.ROOT)] = fields[1]
                }
            }
            return NcsTranslations(map)
        }

        private fun csvFields(line: String): List<String> {
            val out = ArrayList<String>()
            val sb = StringBuilder()
            var quoted = false
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when {
                    quoted && c == '"' && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                    c == '"' -> quoted = !quoted
                    c == ',' && !quoted -> { out += sb.toString(); sb.clear() }
                    else -> sb.append(c)
                }
                i++
            }
            out += sb.toString()
            return out
        }
    }
}

/**
 * The imported NCS Expert data: a `DATEN` folder of NCS Expert (one folder per chassis group) or
 * the `daten` folder of an SP-Daten chassis, under [root]. Each folder holding a `<BR>SGFAM.DAT`
 * is a chassis; `BR_REF.DAT` maps the other names of a chassis (E90 -> E89, R53 -> R50).
 */
class NcsData(val root: File) {
    val chassis: List<NcsChassis> by lazy {
        val out = ArrayList<NcsChassis>()
        root.walkTopDown().maxDepth(4).filter { it.isFile && it.name.uppercase(Locale.ROOT).endsWith("SGFAM.DAT") }.forEach { f ->
            val name = f.name.uppercase(Locale.ROOT).removeSuffix("SGFAM.DAT")
            if (name.isNotEmpty()) out += NcsChassis(name, f.parentFile)
        }
        // a chassis found twice: the folder named after it first (SP-Daten), then the most files
        out.groupBy { it.name }.map { (name, list) ->
            list.sortedWith(compareByDescending<NcsChassis> { it.dir.name.equals(name, ignoreCase = true) }.thenByDescending { it.dir.listFiles()?.size ?: 0 }).first()
        }.sortedBy { it.name }
    }

    /** Other chassis names -> chassis of the data (BR_ERSATZ rows of BR_REF.DAT). */
    val aliases: Map<String, String> by lazy {
        val out = HashMap<String, String>()
        root.walkTopDown().maxDepth(4).filter { it.isFile && it.name.equals("BR_REF.DAT", ignoreCase = true) }.forEach { f ->
            runCatching { NcsFile.read(f) }.getOrNull()?.rows("BR_ERSATZ")?.forEach { r ->
                val from = r.string("BR1")?.uppercase(Locale.ROOT)
                val to = r.string("BR2")?.uppercase(Locale.ROOT)
                if (from != null && to != null) out.putIfAbsent(from, to)
            }
        }
        out
    }

    val translations: NcsTranslations by lazy {
        root.walkTopDown().maxDepth(3).firstOrNull { it.isFile && it.name.equals("Translations.csv", ignoreCase = true) }
            ?.let { runCatching { NcsTranslations.read(it) }.getOrNull() } ?: NcsTranslations.Empty
    }

    val isEmpty: Boolean get() = chassis.isEmpty()

    /** The chassis of a car series (e.g. "E90" -> E89, "R53" -> R50), null when the data has none. */
    fun chassisFor(series: String?): NcsChassis? {
        val s = series?.uppercase(Locale.ROOT)?.trim() ?: return null
        val target = aliases[s] ?: s
        return chassis.firstOrNull { it.name == target } ?: chassis.firstOrNull { it.name == s }
    }

    /** The chassis whose coding jobs run on [sgbd], when the car's series is unknown. */
    fun chassisForSgbd(sgbd: String): List<NcsChassis> = chassis.filter { it.ecusForSgbd(sgbd).isNotEmpty() }

    companion object {
        /** File [name] in [dir], whatever the case of its name. */
        fun find(dir: File, name: String): File? =
            File(dir, name).takeIf { it.isFile } ?: dir.listFiles()?.firstOrNull { it.isFile && it.name.equals(name, ignoreCase = true) }

        /** Files of the NCS data worth importing: binary tables, coding data, keyword tables, translations. */
        fun isNcsFile(name: String): Boolean {
            val n = name.uppercase(Locale.ROOT)
            return n.endsWith(".DAT") || n.endsWith(".000") || CodingModule.indexOfFileName(n) != null || n == "TRANSLATIONS.CSV"
        }
    }
}
