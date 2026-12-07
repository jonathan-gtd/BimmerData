/*
 * BimmerData - Copyright (C) 2026 Jonathan GATARD - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.ediabas

import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObdTest.Companion.bytes
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class SafetyGuardTest {
    private val guard = SafetyGuard()

    private fun tel(data: String) = BmwFast.buildTelegram(0x12, 0xF1, bytes(data)).let { it.copyOf(it.size - 1) }

    @Test
    fun `flash, write, security access and programming session are blocked`() {
        for (data in listOf(
            "34 00 00 00 00 10", "35 00 00 00", "36 01 02 03", "37",
            "2E 30 00 01", "3B 90 41 42", "3D 00 10 00 01 FF",
            "27 01", "27 02 12 34",
            "10 85",
        )) {
            assertNotNull(guard.checkBmwFastTelegram(tel(data)), data)
        }
    }

    @Test
    fun `diagnostics, fault clear and dynamic records are allowed`() {
        for (data in listOf(
            "1A 80", "18 02 FF FF", "17 29 CD", "14 FF FF", "2C F0 04", "21 F0", "22 44 02",
            "10 86", "10 89", "3E", "31 01", "30 01 07 01", "11 01",
        )) {
            assertNull(guard.checkBmwFastTelegram(tel(data)), data)
        }
    }

    @Test
    fun `long header formats are inspected too`() {
        assertNotNull(guard.checkBmwFastTelegram(tel("36 " + List(0x50) { "AA" }.joinToString(" "))))
        assertNotNull(guard.checkBmwFastTelegram(tel("36 " + List(0x120) { "AA" }.joinToString(" "))))
        assertNull(guard.checkBmwFastTelegram(tel("61 " + List(0x50) { "AA" }.joinToString(" "))))
        // length field larger than the telegram: the bytes that would be sent are still checked
        assertNotNull(guard.checkBmwFastTelegram(bytes("85 12 F1 34 00")))
    }

    @Test
    fun `allowDangerous lifts the block`() {
        val open = SafetyGuard(allowDangerous = true)
        assertNull(open.checkBmwFastTelegram(tel("34 00 00 00 00 10")))
        assertNull(open.checkBmwFastTelegram(tel("10 85")))
    }

    @Test
    fun `plain service payload check`() {
        assertNotNull(guard.checkKwpService(bytes("2E 01")))
        assertNull(guard.checkKwpService(bytes("10")))
        assertNull(guard.checkKwpService(ByteArray(0)))
    }

    // ---- DS2 (concept 6): telegrams exactly as the MINI R50 SGBDs send them (checksum not yet appended) ----

    @Test
    fun `DS2 with KWP-style header (EMS2K) checks the KWP2000 service`() {
        for (data in listOf("B8 13 F7 06 3D 00 00 00 01 02", "B8 13 F7 03 10 85 01", "B8 13 F7 02 27 01", "B8 13 F7 03 34 00 10")) {
            assertNotNull(guard.checkDs2Telegram(bytes(data)), data)
        }
        // with the XOR checksum appended too
        assertNotNull(guard.checkDs2Telegram(bytes("B8 13 F7 06 3D 00 00 00 01 02 64")))
        for (data in listOf("B8 13 F7 02 1A 80", "B8 13 F7 02 21 13", "B8 13 F7 04 18 00 00 00", "B8 13 F7 03 14 00 00", "B8 13 F7 01 20", "B8 13 F7 02 11 01")) {
            assertNull(guard.checkDs2Telegram(bytes(data)), data)
        }
    }

    @Test
    fun `classic DS2 (KOMBIR50) blocks the write commands`() {
        for (data in listOf("80 05 02 01", "80 0A 03 02 54 43 00 00 00", "80 07 09 63 64 0B", "80 07 0F 01 02 03", "80 08 07 00 10 00 01")) {
            assertNotNull(guard.checkDs2Telegram(bytes(data)), data)
        }
        assertNotNull(guard.checkDs2Telegram(bytes("80 05 02 01 86")), "checksum included")
        for (data in listOf("80 04 00", "80 09 06 04 00 3F E9 02", "80 05 0B 0A", "80 05 08 00", "80 06 0C 0F 01", "80 04 9F", "80 04 05")) {
            assertNull(guard.checkDs2Telegram(bytes(data)), data)
        }
        assertNull(SafetyGuard(allowDangerous = true).checkDs2Telegram(bytes("80 05 02 01")))
    }

    @Test
    fun `the coding permission lets only the coding writes through, for one block of code`() {
        val kombiWrite = bytes("80 0B 09 01 0A 14 B8 2D 80 70")
        val emsWrite = bytes("B8 13 F7 05 3B 88 01 02 35")
        assertNotNull(guard.checkDs2Telegram(kombiWrite))
        assertNotNull(guard.checkDs2Telegram(emsWrite))
        guard.withCodingWrite {
            assertTrue(guard.codingWrite)
            assertNull(guard.checkDs2Telegram(kombiWrite), "DS2 coding write")
            assertNull(guard.checkDs2Telegram(emsWrite), "KWP 3B on DS2")
            assertNull(guard.checkBmwFastTelegram(tel("2E 30 00 01")), "KWP 2E")
            // everything else stays blocked
            for (data in listOf("34 00 00 00 00 10", "36 01 02 03", "3D 00 10 00 01 FF", "27 01", "10 85")) {
                assertNotNull(guard.checkBmwFastTelegram(tel(data)), data)
            }
            assertNotNull(guard.checkDs2Telegram(bytes("80 08 07 00 3F E9 02 00")), "DS2 memory write")
            assertNotNull(guard.checkDs2Telegram(bytes("80 05 02 00")), "DS2 counter reset")
        }
        assertFalse(guard.codingWrite)
        assertNotNull(guard.checkDs2Telegram(kombiWrite), "blocked again after the job")
        runCatching { guard.withCodingWrite { error("job failed") } }
        assertFalse(guard.codingWrite, "dropped when the job fails too")
    }

    @Test
    fun `the security access is let through for one SEED_KEY job only`() {
        val seed = bytes("B8 13 F7 02 27 07")
        assertNotNull(guard.checkDs2Telegram(seed))
        assertNotNull(guard.checkBmwFastTelegram(tel("27 01")))
        guard.withSecurityAccess {
            assertNull(guard.checkDs2Telegram(seed))
            assertNull(guard.checkBmwFastTelegram(tel("27 02 12 34")))
            for (data in listOf("34 00 00 00 00 10", "36 01 02 03", "3D 00 10 00 01 FF", "10 85", "2E 30 00 01")) {
                assertNotNull(guard.checkBmwFastTelegram(tel(data)), data)
            }
        }
        assertNotNull(guard.checkDs2Telegram(seed), "blocked again after the job")
    }
}
