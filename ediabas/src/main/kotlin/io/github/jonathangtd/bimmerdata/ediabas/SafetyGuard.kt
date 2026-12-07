/*
 * BimmerData - Copyright (C) 2026 Jonathan GATARD - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.ediabas

/**
 * Last line of defence against jobs that could brick or re-code an ECU. Checked by the interface
 * right before a telegram goes on the bus, whatever SGBD job produced it.
 *
 * Blocked KWP2000 services (unless [allowDangerous]):
 * - 0x34 requestDownload, 0x35 requestUpload, 0x36 transferData, 0x37 requestTransferExit (flashing)
 * - 0x2E writeDataByCommonIdentifier, 0x3B writeDataByLocalIdentifier (coding / data writes)
 * - 0x3D writeMemoryByAddress (raw memory write)
 * - 0x27 securityAccess (seed/key, only needed before writes and flashing)
 * - 0x10 0x85 startDiagnosticSession(programmingSession)
 *
 * Reading, fault memory clear (0x14), dynamic record definition (0x2C), routines (0x31) and
 * actuator control (0x30) stay allowed. DS2 telegrams: see [checkDs2Telegram].
 *
 * [codingWrite] lets the coding data writes through (KWP 0x2E / 0x3B, DS2 command 0x09) for the
 * time of one coding job, after the user confirmed it; [securityAccess] lets 0x27 through for the
 * time of one SEED_KEY job (memory read of a DME that asks for it). Flashing, memory writes, the
 * programming session and the other DS2 writes stay blocked in both cases.
 */
class SafetyGuard(@Volatile var allowDangerous: Boolean = false) {

    /** Set by the coding screen around one coding write job only (see [withCodingWrite]). */
    @Volatile var codingWrite: Boolean = false
        private set

    /** Set around one security access job only (see [withSecurityAccess]). */
    @Volatile var securityAccess: Boolean = false
        private set

    /**
     * Runs [block] (a SEED_KEY job, e.g. to read the memory of a DME that refuses it) with the
     * security access (0x27) allowed; flashing, memory writes and the programming session stay
     * blocked, and 0x27 is blocked again afterwards.
     */
    fun <T> withSecurityAccess(block: () -> T): T {
        securityAccess = true
        try {
            return block()
        } finally {
            securityAccess = false
        }
    }

    /** Runs [block] with the coding data writes allowed, and blocks them again afterwards. */
    fun <T> withCodingWrite(block: () -> T): T {
        codingWrite = true
        try {
            return block()
        } finally {
            codingWrite = false
        }
    }

    /** Returns null if the KWP2000 service payload ([data] starts with the service id) may be sent, else the reason. */
    fun checkKwpService(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): String? {
        if (allowDangerous || length <= 0) return null
        val sid = data[offset].toInt() and 0xFF
        if (codingWrite && (sid == 0x2E || sid == 0x3B)) return null
        if (securityAccess && sid == 0x27) return null
        val reason = when (sid) {
            0x34 -> "requestDownload (flash)"
            0x35 -> "requestUpload (flash)"
            0x36 -> "transferData (flash)"
            0x37 -> "requestTransferExit (flash)"
            0x2E -> "writeDataByCommonIdentifier (coding)"
            0x3B -> "writeDataByLocalIdentifier (coding)"
            0x3D -> "writeMemoryByAddress"
            0x27 -> "securityAccess"
            0x10 -> if (length >= 2 && (data[offset + 1].toInt() and 0xFF) == 0x85) "programmingSession" else null
            else -> null
        } ?: return null
        return String.format("service 0x%02X %s blocked by SafetyGuard", sid, reason)
    }

    /**
     * Same check on a BMW-FAST telegram (format, target, source, [length], data, [checksum]).
     * The service id is located from the header alone, so a telegram whose length field does not
     * match its size is still checked on the bytes that would actually be sent.
     */
    fun checkBmwFastTelegram(telegram: ByteArray, length: Int = telegram.size): String? {
        if (allowDangerous || length < 4) return null
        val dataOffset = when {
            (telegram[0].toInt() and 0x3F) != 0 -> 3
            telegram[3].toInt() != 0 -> 4
            else -> 6
        }
        if (dataOffset >= length) return null
        return checkKwpService(telegram, dataOffset, length - dataOffset)
    }

    /**
     * Same idea on a DS2 telegram (EDIABAS concept 6), checksum included or not. Two layouts:
     * - KWP-style header `target source ? length service data` (MINI EMS2000: `B8 13 F7 02 21 13`):
     *   byte 3 is the data length, the KWP2000 services above apply to byte 4;
     * - classic DS2 `address length command data` (byte 1 = whole length with checksum): the
     *   command byte is checked against [Ds2WriteCommands].
     * A telegram that matches neither layout is let through (the job-name rules still apply).
     */
    fun checkDs2Telegram(telegram: ByteArray, length: Int = telegram.size): String? {
        if (allowDangerous || length < 3) return null
        if (length >= 5) {
            val dataLen = telegram[3].toInt() and 0xFF
            if (dataLen > 0 && (dataLen + 4 == length || dataLen + 5 == length)) {
                checkKwpService(telegram, 4, dataLen)?.let { return it }
            }
        }
        val total = telegram[1].toInt() and 0xFF
        if (total == length || total == length + 1) {
            val cmd = telegram[2].toInt() and 0xFF
            if (codingWrite && cmd == Ds2CodingWrite) return null
            Ds2WriteCommands[cmd]?.let { return String.format("DS2 command 0x%02X %s blocked by SafetyGuard", cmd, it) }
        }
        return null
    }

    companion object {
        /** DS2 coding data write (C_C_AUFTRAG of the DS2 SGBDs). */
        const val Ds2CodingWrite = 0x09

        /**
         * Classic DS2 commands that write to the ECU, as sent by the SGBD jobs that write (seen in
         * the MINI R50 instrument cluster KOMBIR50: GWSZ_RESET, C_FG_AUFTRAG, GWSZ_OFFSET_SCHREIBEN,
         * PRUEFSTEMPEL_SCHREIBEN). 0x07 is the memory write of the DS2 convention (0x06 reads).
         * Reading (0x00 ident, 0x04 faults, 0x06 memory, 0x08 coding, 0x0B status), fault clear
         * (0x05) and actuator control (0x0C) stay allowed.
         */
        val Ds2WriteCommands: Map<Int, String> = mapOf(
            0x02 to "(counter reset, e.g. odometer)",
            0x03 to "(data / vehicle order write)",
            0x07 to "(memory write)",
            0x09 to "(coding write)",
            0x0F to "(test stamp write)",
        )
    }
}
