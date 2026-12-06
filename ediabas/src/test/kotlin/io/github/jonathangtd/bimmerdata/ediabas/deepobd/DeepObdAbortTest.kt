/*
 * BimmerData - Copyright (C) 2026 Jonathan GATARD - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.ediabas.deepobd

import io.github.jonathangtd.bimmerdata.ediabas.SerialPort
import io.github.jonathangtd.bimmerdata.ediabas.sim.EcuSimulator
import io.github.jonathangtd.bimmerdata.ediabas.sim.SimulatedKLine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/** A disconnect over Bluetooth must reach the RFCOMM link under the Deep OBD port. */
class DeepObdAbortTest {

    @Test
    fun `abort is passed to the link and the port is no longer open`() {
        var aborted = 0
        val link = object : SerialPort by SimulatedKLine.withSimulator(EcuSimulator(), realisticTiming = false) {
            override fun abort() {
                aborted++
            }
        }
        val port = DeepObdPort(link)
        port.abort()
        assertEquals(1, aborted)
        assertFalse(port.isOpen)
    }
}
