/*
 * BimmerData - Copyright (C) 2026 Jonathan G - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.ediabas

import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObdTest.Companion.bytes
import io.github.jonathangtd.bimmerdata.ediabas.sim.SimulatedKLine
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** DS2 (concept 6) layer of [EdInterfaceObd] against a [SimulatedKLine] (no ECU files needed). */
class Ds2InterfaceTest {

    private var ediabas: EdiabasNet? = null

    @AfterEach
    fun tearDown() {
        ediabas?.close()
    }

    private fun xor(hex: String): ByteArray = bytes(hex).let { it + EdInterfaceObd.calcChecksumXor(it, it.size) }

    /** KOMBIR50 INITIALISIERUNG: 9600 baud, timeout 500 ms, regeneration 25 ms, telegram end 20 ms. */
    private val kombiPars = uintArrayOf(0x0006u, 9600u, 0x80u, 0u, 0u, 500u, 25u, 20u, 0u)

    private fun line(framing: SimulatedKLine.Framing = SimulatedKLine.Framing.Ds2(), respond: (ByteArray) -> ByteArray?): SimulatedKLine =
        SimulatedKLine({ r -> respond(r)?.let { listOf(SimulatedKLine.Reply(it)) } ?: emptyList() }, ecuBaudRate = 9600, framing = framing)
            .also { it.ecuParity = SerialPort.Parity.Even }

    private fun connect(line: SimulatedKLine, pars: UIntArray = kombiPars): EdInterfaceObd {
        val ed = EdiabasNet("IfhTrace=0")
        ediabas = ed
        val iface = EdInterfaceObd(line)
        ed.edInterfaceClass = iface
        assertTrue(iface.interfaceConnect())
        iface.commParameter = pars
        return iface
    }

    private fun errorOf(block: () -> Unit): ErrorCodes? =
        (runCatching(block).exceptionOrNull() as? EdiabasNetException)?.errorCode

    @Test
    fun `communication parameters set 9600 baud 8E1 like EdiabasLib`() {
        val line = line { null }
        val iface = connect(line)
        assertFalse(iface.bmwFastProtocol)
        assertEquals(9600, line.baudRate)
        assertEquals(SerialPort.Parity.Even, line.parity)
        assertFalse(line.dtr, "DS2 leaves DTR off with an echoing cable")
        assertEquals(listOf<Short>(-1, 0), iface.commAnswerLen.toList(), "length byte right after the address")
        assertEquals(ErrorCodes.EDIABAS_IFH_0041, errorOf { iface.commParameter = uintArrayOf(0x0006u, 9600u, 0u, 0u, 0u, 500u, 25u) }, "too short")
    }

    @Test
    fun `XOR checksum is appended, the echo stripped, the answer length read from byte 1`() {
        val answer = xor("80 07 A0 12 34 56")
        val line = line { answer }
        val iface = connect(line)
        val response = iface.transmitData(bytes("80 04 00"))
        assertEquals("80 04 00 84", TestEcu.hex(line.requests.single()))
        assertEquals(0, line.checksumErrors)
        assertArrayEquals(answer, response)
    }

    @Test
    fun `answer length offset and addition from set_answer_length (EMS2K -3, 5)`() {
        val answer = xor("B8 F7 13 03 61 13 B8")
        val line = line(SimulatedKLine.Framing.Ds2(lengthOffset = 3, lengthAdd = 5)) { answer }
        val iface = connect(line, uintArrayOf(0x0006u, 9600u, 0x13u, 0u, 0u, 2000u, 100u, 20u, 0u))
        iface.commAnswerLen = shortArrayOf(-3, 5)
        val response = iface.transmitData(bytes("B8 13 F7 02 21 13"))
        assertEquals("B8 13 F7 02 21 13 6C", TestEcu.hex(line.requests.single()))
        assertArrayEquals(answer, response)
    }

    @Test
    fun `fixed answer length`() {
        val answer = xor("80 05 A0 01")
        val line = line { answer }
        val iface = connect(line)
        iface.commAnswerLen = shortArrayOf(5, 0)
        assertArrayEquals(answer, iface.transmitData(bytes("80 04 00")))
    }

    @Test
    fun `wrong answer checksum gives IFH-0009, unless the parameters say not to check it`() {
        val bad = bytes("80 05 A0 01 00")
        val iface = connect(line { bad })
        assertEquals(ErrorCodes.EDIABAS_IFH_0009, errorOf { iface.transmitData(bytes("80 04 00")) })
        // parameter 9 bit 1: no check (bit 0 set: the interface still appends the checksum)
        iface.commParameter = kombiPars + uintArrayOf(0x03u)
        assertArrayEquals(bad, iface.transmitData(bytes("80 04 00")))
    }

    @Test
    fun `checksum by the job when parameter 9 bit 0 is clear`() {
        val answer = xor("80 05 A0 01")
        val line = line { answer }
        val iface = connect(line, kombiPars + uintArrayOf(0x00u))
        iface.transmitData(xor("80 04 00"))
        assertEquals("80 04 00 84", TestEcu.hex(line.requests.single()), "sent as given, nothing appended")
    }

    @Test
    fun `silent ECU times out with IFH-0009 after the parameter timeout`() {
        val iface = connect(line { null }, uintArrayOf(0x0006u, 9600u, 0x80u, 0u, 0u, 100u, 25u, 20u, 0u))
        iface.commRepeats = 0u
        val start = System.nanoTime()
        assertEquals(ErrorCodes.EDIABAS_IFH_0009, errorOf { iface.transmitData(bytes("80 04 00")) })
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue(ms in 100..1000, "waited the 100 ms timeout: $ms ms")
    }

    @Test
    fun `an ECU at 8N1 does not understand 8E1 and the reverse`() {
        val line = line { xor("80 05 A0 01") }
        line.ecuParity = SerialPort.Parity.None
        val iface = connect(line, uintArrayOf(0x0006u, 9600u, 0x80u, 0u, 0u, 100u, 25u, 20u, 0u))
        iface.commRepeats = 0u
        assertEquals(ErrorCodes.EDIABAS_IFH_0009, errorOf { iface.transmitData(bytes("80 04 00")) })
    }

    @Test
    fun `wrong echo is an interface error IFH-0003`() {
        val line = line { xor("80 05 A0 01") }
        line.echoTransform = { b -> b.copyOf().also { it[0] = 0x81.toByte() } }
        val iface = connect(line)
        iface.commRepeats = 0u
        assertEquals(ErrorCodes.EDIABAS_IFH_0003, errorOf { iface.transmitData(bytes("80 04 00")) })
    }

    @Test
    fun `regeneration time separates two telegrams`() {
        val line = line { xor("80 05 A0 01") }
        val iface = connect(line, uintArrayOf(0x0006u, 9600u, 0x80u, 0u, 0u, 500u, 60u, 20u, 0u))
        iface.transmitData(bytes("80 04 00"))
        val start = System.nanoTime()
        iface.transmitData(bytes("80 04 00"))
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue(ms >= 60, "waited the 60 ms regeneration time: $ms ms")
    }

    @Test
    fun `blocked DS2 commands never reach the line`() {
        val line = line { xor("80 04 A0") }
        val iface = connect(line)
        assertEquals(ErrorCodes.EDIABAS_IFH_0006, errorOf { iface.transmitData(bytes("80 05 02 01")) }, "odometer reset")
        assertEquals(ErrorCodes.EDIABAS_IFH_0006, errorOf { iface.transmitData(bytes("B8 13 F7 06 3D 00 00 00 01 02")) }, "EMS2K memory write")
        assertTrue(line.requests.isEmpty())
    }

    @Test
    fun `inter-byte time spaces the bytes on a plain cable`() {
        val line = line { xor("80 05 A0 01") }
        val iface = connect(line, uintArrayOf(0x0006u, 9600u, 0x80u, 0u, 0u, 500u, 25u, 20u, 5u))
        val start = System.nanoTime()
        iface.transmitData(bytes("80 06 0B 14 03"))
        val sendMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(line.writes.size >= 6, "byte by byte: ${line.writes.size} writes")
        assertTrue(sendMs >= 6 * 5, "6 bytes, 5 ms apart: $sendMs ms")
    }
}
