/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.ediabas.sim

import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObd
import io.github.jonathangtd.bimmerdata.ediabas.SerialPort

/**
 * The K-line of a MINI R50 (2001-2006) as the DS2 SGBDs EMS2K (engine, Siemens EMS2000) and
 * KOMBIR50 (instrument cluster) see it: both at 9600 baud 8E1, XOR checksum, in two layouts.
 *
 * - EMS2K, KWP-style header: request `B8 13 F7 len service data xor`, answer
 *   `B8 F7 13 len (service + 0x40) data xor` (set_answer_length -3, 5), negative `7F service nrc`.
 *   Local identifiers `21 xx` give the STATUS_ANA_* records, `1A 80` the identification, `18`
 *   `17` and `12` the fault memory ([faults]: code and status, made-up environment and freeze frame).
 * - KOMBIR50, classic DS2: request `80 len command data xor` (len = whole telegram), answer
 *   `80 len A0 data xor`. `00` identification, `06` memory read ([memory]: the fuel levers at
 *   0x3FE9 / 0x3FEB, 1/100 litre), `0B` status records ([statusRecords]), `08` / `09` coding
 *   block read / write ([codingBlocks]).
 * - EMS2K coding: `1A 88` / `3B 88` read and write the configuration bytes ([emsConfig]).
 * - EMS2K memory: `23 a2 a1 a0 L` reads L bytes ([emsFlash] for the flash 0x70000-0xEFFFF), after
 *   the development session or the security access when [memoryAccess] asks for it (`27 07` seed,
 *   `27 08` key checked with [ems2000Key]).
 *
 * The record contents are made up (plausible values: coolant 90 °C, 25 + 15 litres...), not
 * taken from a car. Unknown requests get a negative answer, never silence.
 */
class MiniR50Simulator {

    /** EMS2K local identifier -> record bytes after `61 xx`. */
    val localIds: MutableMap<Int, ByteArray> = HashMap<Int, ByteArray>().apply {
        // STATUS_ANA_ENGINE4: coolant (0.75 °C/bit - 48), intake air (same), then pressures, throttle...
        put(0x13, record(184, 97, 0x40, 0x41, 0x24, 0x10, 0x22, 0x23, 0x30, 0x31, 0x18, 0x19, 0x1A, 0x1B, 0x50, 0x51, 0x52, 0x53, 0x60, 0x61))
        put(0x14, record(0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x29, 0x2A, 0x2B, 0x2C, 0x2D, 0x2E, 0x2F, 0x30, 0x31))
        put(0x16, record(0x05, 0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E, 0x1F, 0x20, 0x21, 0x22))
        put(0x17, record(0x80, 0x00, 0x80, 0x00, 0x00, 0x10, 0x00, 0x10, 0x40, 0x00, 0x40, 0x00))
        put(0x18, record(0x8C, 0x00, 0x32, 0x0C, 0x80, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B))
        put(0x19, record(0x01, 0x20, 0x02, 0x30, 0x03, 0x40))
    }

    /** EMS2K identification record after `5A 80`. */
    var ident: ByteArray = ByteArray(40) { (0x30 + it % 10).toByte() }

    /** EMS2K configuration bytes (coding block 0x88: `1A 88` reads them, `3B 88` writes them). */
    var emsConfig: ByteArray = record(0x41, 0x10, 0x51)

    /**
     * EMS2K flash as `READ_MEMORY` (`23 a2 a1 a0 L`) reads it at 0x70000-0xEFFFF, in the order of
     * the addresses (null: a made-up pattern, the low byte of the address).
     */
    @Volatile var emsFlash: ByteArray? = null

    /** Tests: memory reads answer `7F 23 33` (security access denied). */
    @Volatile var refuseMemoryRead: Boolean = false

    /** Tests: the next N memory reads answer with a changed first byte (line glitches). */
    @Volatile var corruptMemoryReads: Int = 0

    enum class MemoryAccess { Open, Session, Key }

    /** What the EMS2K wants before giving its memory (tests): nothing, the development session 0x86, or SEED_KEY. */
    @Volatile var memoryAccess: MemoryAccess = MemoryAccess.Open

    /** Seed of the security access (mode 7). */
    @Volatile var seed: Int = 0x5A3C

    /** Tests: every key is refused (`7F 27 35`). */
    @Volatile var rejectKeys: Boolean = false

    /** Keys refused. */
    @Volatile var wrongKeys: Int = 0

    @Volatile private var emsSession = 0x81
    @Volatile private var emsUnlocked = false

    /** Memory reads answered. */
    @Volatile var memoryReads: Int = 0

    private fun emsMemory(address: Int): Int {
        val flash = emsFlash
        return if (flash != null && address >= 0x70000 && address - 0x70000 < flash.size) flash[address - 0x70000].toInt() and 0xFF else address and 0xFF
    }

    /** EMS2K fault memory: DTC (2 bytes) to status byte. */
    val faults: MutableMap<Int, Int> = linkedMapOf(0x0130 to 0xE0)

    /** KOMBIR50 memory (address -> byte). Fuel levers: 2 bytes each, 1/100 litre. */
    val memory: MutableMap<Int, Int> = HashMap<Int, Int>().apply {
        putWord(0x3FE9, 2500) // lever 1: 25.00 l
        putWord(0x3FEB, 1500) // lever 2: 15.00 l
        putWord(0x3FE1, 0x00F0)
    }

    /** KOMBIR50 status records (`0B xx`) -> data after `A0`. */
    val statusRecords: MutableMap<Int, ByteArray> = HashMap<Int, ByteArray>().apply {
        // STATUS_ANALOG: A/D words of the fuel senders 2 and 1, ambient temperature, ...
        put(0x0A, ByteArray(30) { (it * 5 + 1).toByte() })
    }

    /**
     * KOMBIR50 coding blocks (`08 block` reads one: answer `A0 block data`; `09 block data` writes
     * one) -> block contents. Made-up contents; tests set the blocks of the coding data they use.
     */
    val codingBlocks: MutableMap<Int, ByteArray> = HashMap<Int, ByteArray>().apply {
        put(1, record(0x8A, 0x14, 0xB8, 0x2D, 0x80, 0x70))
        put(12, ByteArray(22) { (0x10 + it).toByte() })
    }

    /** Tests: the next N coding block reads answer with a changed first byte, never twice the same (line glitches). */
    @Volatile var corruptCodingReads: Int = 0
    private var glitches = 0

    /** Tests: coding block writes answer OK but change nothing. */
    @Volatile var ignoreCodingWrites: Boolean = false

    /** KOMBIR50 identification after `A0`. */
    var kombiIdent: ByteArray = record(0x06, 0x93, 0x12, 0x34, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, 0x19, 0x1A)

    /** Requests answered, in order. */
    val requests: MutableList<ByteArray> = java.util.Collections.synchronizedList(ArrayList())

    /** Answer to one request (checksum included), null = not for these ECUs. */
    fun respond(request: ByteArray): ByteArray? {
        requests += request
        return when ((request[0].toInt() and 0xFF)) {
            EmsTarget -> respondEms(request)
            KombiAddress -> respondKombi(request)
            else -> null
        }
    }

    private fun respondEms(r: ByteArray): ByteArray {
        val service = r[4].toInt() and 0xFF
        val data = r.copyOfRange(5, r.size - 1)
        val answer: ByteArray? = when (service) {
            0x21 -> localIds[data.firstOrNull()?.toInt()?.and(0xFF) ?: -1]?.let { byteArrayOf(0x61, data[0]) + it }
            0x1A -> when (data.firstOrNull()?.toInt()?.and(0xFF)) {
                0x80 -> byteArrayOf(0x5A, 0x80.toByte()) + ident
                EmsConfigId -> byteArrayOf(0x5A, EmsConfigId.toByte()) + emsConfig
                else -> null
            }
            0x23 -> if (data.size >= 4) { // readMemoryByAddress: 24-bit address, length 1-254
                val address = ((data[0].toInt() and 0xFF) shl 16) or ((data[1].toInt() and 0xFF) shl 8) or (data[2].toInt() and 0xFF)
                val length = data[3].toInt() and 0xFF
                val allowed = when (memoryAccess) {
                    MemoryAccess.Open -> true
                    MemoryAccess.Session -> emsSession == 0x86 || emsUnlocked
                    MemoryAccess.Key -> emsUnlocked
                }
                when {
                    refuseMemoryRead || !allowed -> byteArrayOf(0x7F, 0x23, 0x33) // securityAccessDenied
                    length == 0 -> null
                    else -> {
                        memoryReads++
                        val bytes = ByteArray(length) { i -> emsMemory(address + i).toByte() }
                        if (corruptMemoryReads > 0) {
                            corruptMemoryReads--
                            glitches++
                            bytes[0] = (bytes[0].toInt() xor (glitches % 255 + 1)).toByte()
                        }
                        byteArrayOf(0x63) + bytes
                    }
                }
            } else {
                null
            }
            0x3B -> if (data.size >= 2 && (data[0].toInt() and 0xFF) == EmsConfigId) {
                emsConfig = data.copyOfRange(1, data.size)
                byteArrayOf(0x7B, EmsConfigId.toByte())
            } else {
                null
            }
            0x18 -> {
                val out = ArrayList<Byte>()
                out += 0x58
                out += faults.size.toByte()
                for ((code, status) in faults) {
                    out += (code shr 8).toByte()
                    out += code.toByte()
                    out += status.toByte()
                }
                out.toByteArray()
            }
            0x17 -> { // readStatusOfDTC: status and environment of one code
                val code = if (data.size >= 2) ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF) else -1
                faults[code]?.let { status ->
                    byteArrayOf(0x57, 0x01, (code shr 8).toByte(), code.toByte(), status.toByte()) +
                        record(0x02, 0xB8, 0x0B, 0x40, 0x1F, 0x5A, 0x22, 0x80, 0x01, 0x00)
                }
            }
            0x12 -> // readFreezeFrameData of one code
                if (data.size >= 4) byteArrayOf(0x52) + data.copyOfRange(0, 4) + record(0x8C, 0x0C, 0x32, 0x40, 0x5A, 0x22, 0x10, 0x00) else null
            0x14 -> {
                faults.clear()
                byteArrayOf(0x54, 0x00, 0x00)
            }
            0x20, 0x3E -> byteArrayOf((service + 0x40).toByte())
            0x10 -> data.firstOrNull()?.let { mode -> // startDiagnosticSession
                emsSession = mode.toInt() and 0xFF
                byteArrayOf(0x50, mode)
            }
            0x27 -> when (data.firstOrNull()?.toInt()?.and(0xFF)) { // securityAccess, mode 7 (programming)
                0x07 -> byteArrayOf(0x67, 0x07, (seed shr 8).toByte(), seed.toByte())
                0x08 -> if (!rejectKeys && data.size >= 3 && (((data[1].toInt() and 0xFF) shl 8) or (data[2].toInt() and 0xFF)) == ems2000Key(seed)) {
                    emsUnlocked = true
                    byteArrayOf(0x67, 0x08, 0x34)
                } else {
                    wrongKeys++
                    byteArrayOf(0x7F, 0x27, 0x35) // invalidKey
                }
                else -> null
            }
            else -> null
        }
        val body = answer ?: byteArrayOf(0x7F, service.toByte(), 0x12) // subFunctionNotSupported
        return xor(byteArrayOf(EmsTarget.toByte(), EmsSource.toByte(), EmsTester.toByte(), body.size.toByte()) + body)
    }

    private fun respondKombi(r: ByteArray): ByteArray {
        val command = r[2].toInt() and 0xFF
        val data = r.copyOfRange(3, r.size - 1)
        val answer: ByteArray? = when (command) {
            0x00 -> kombiIdent
            0x06 -> if (data.size >= 5) {
                val address = ((data[1].toInt() and 0xFF) shl 16) or ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
                val count = data[4].toInt() and 0xFF
                ByteArray(count) { (memory[address + it] ?: 0).toByte() }
            } else {
                null
            }
            0x0B -> data.firstOrNull()?.let { statusRecords[it.toInt() and 0xFF] }
            0x08 -> data.firstOrNull()?.let { block ->
                codingBlocks[block.toInt() and 0xFF]?.let { content ->
                    val sent = if (corruptCodingReads > 0 && content.isNotEmpty()) {
                        corruptCodingReads--
                        glitches++
                        content.copyOf().also { it[0] = (it[0].toInt() xor (glitches % 255 + 1)).toByte() }
                    } else {
                        content
                    }
                    byteArrayOf(block) + sent
                }
            }
            0x09 -> if (data.size >= 2) {
                if (!ignoreCodingWrites) codingBlocks[data[0].toInt() and 0xFF] = data.copyOfRange(1, data.size)
                ByteArray(0)
            } else {
                null
            }
            0x9F -> ByteArray(0)
            else -> null
        }
        val body = if (answer != null) byteArrayOf(DS2Ok.toByte()) + answer else byteArrayOf(DS2Rejected.toByte())
        return xor(byteArrayOf(KombiAddress.toByte(), (body.size + 3).toByte()) + body)
    }

    /** One K-line with both ECUs (9600 baud 8E1), as [EdInterfaceObd] or a Deep OBD adapter sees it. */
    fun kLine(realisticTiming: Boolean = true, p2Ms: Int = SimulatedKLine.DefaultP2Ms): SimulatedKLine =
        SimulatedKLine(
            { request -> respond(request)?.let { listOf(SimulatedKLine.Reply(it, p2Ms)) } ?: emptyList() },
            realisticTiming,
            ecuBaudRate = 9600,
            framing = Framing,
        ).also { it.ecuParity = SerialPort.Parity.Even }

    /** EMS2K telegrams start with 0xB8 (length in byte 3), the others are classic DS2. */
    object Framing : SimulatedKLine.Framing {
        private val ems = SimulatedKLine.Framing.Ds2(lengthOffset = 3, lengthAdd = 5)
        private val ds2 = SimulatedKLine.Framing.Ds2()

        private fun of(head: ByteArray) = if ((head[0].toInt() and 0xFF) == EmsTarget) ems else ds2

        override fun length(head: ByteArray): Int? = if (head.isEmpty()) null else of(head).length(head)

        override fun checksumOk(telegram: ByteArray): Boolean = of(telegram).checksumOk(telegram)
    }

    companion object {
        /**
         * Key of the EMS2000 security access mode 7 for [seed] (both on 2 bytes), as the SEED_KEY job
         * of EMS2K.prg computes it (ems2k-r50, outils/ecrire_calibration.py, checked on the 65 536
         * seeds): a 16-bit shift register, ((seed >> 8) xor 0x34) and 0x0F plus 5 rounds, the bit
         * coming in being bits 14 xor 6 xor 5 xor 1 xor 0.
         */
        fun ems2000Key(seed: Int): Int {
            var v = seed and 0xFFFF
            repeat((((seed shr 8) xor 0x34) and 0x0F) + 5) {
                val bit = ((v shr 14) xor (v shr 6) xor (v shr 5) xor (v shr 1) xor v) and 1
                v = ((v shl 1) or bit) and 0xFFFF
            }
            return v
        }

        const val EmsTarget = 0xB8
        const val EmsSource = 0xF7
        const val EmsTester = 0x13
        const val KombiAddress = 0x80
        const val EmsConfigId = 0x88
        const val DS2Ok = 0xA0
        const val DS2Rejected = 0xA2

        private fun record(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

        private fun MutableMap<Int, Int>.putWord(address: Int, value: Int) {
            put(address, value shr 8)
            put(address + 1, value and 0xFF)
        }

        private fun xor(b: ByteArray): ByteArray = b + EdInterfaceObd.calcChecksumXor(b, b.size)
    }
}
