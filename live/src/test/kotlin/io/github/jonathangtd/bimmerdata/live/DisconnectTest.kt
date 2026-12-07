/*
 * BimmerData - Copyright (C) 2026 Jonathan GATARD - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.live

import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObd
import io.github.jonathangtd.bimmerdata.ediabas.SerialPort
import io.github.jonathangtd.bimmerdata.ediabas.sim.EcuSimulator
import io.github.jonathangtd.bimmerdata.ediabas.sim.SimulatedKLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Disconnect by the user ([AcquisitionEngine.abort]): the loop stops at once even when it is
 * blocked in a connect (a Bluetooth connect to an adapter that does not answer takes seconds)
 * or in a job, and nothing connects again behind it.
 */
class DisconnectTest {

    /** A port whose open() hangs like an RFCOMM connect to nobody, until [abort]. */
    private class Hanging(private val line: SerialPort) : SerialPort by line {
        val opens = AtomicInteger()
        private val released = CountDownLatch(1)
        @Volatile var aborted = false

        override fun open() {
            opens.incrementAndGet()
            if (aborted) throw IOException("Disconnected")
            released.await(30, TimeUnit.SECONDS)
            throw IOException(if (aborted) "Disconnected" else "Cannot connect: no answer")
        }

        override fun abort() {
            aborted = true
            released.countDown()
            line.abort()
        }
    }

    /** A K-line that counts its opens. */
    private class Counting(private val line: SerialPort) : SerialPort by line {
        val opens = AtomicInteger()
        override fun open() {
            opens.incrementAndGet()
            line.open()
        }
    }

    private fun line() = SimulatedKLine.withSimulator(EcuSimulator(), realisticTiming = false)

    private fun engine(port: SerialPort) = AcquisitionEngine(
        EdInterfaceObd(port),
        EdiabasMeasurementCatalog(LiveTestData.ecuDir()),
        AcquisitionEngine.Config(retryDelayMinMs = 20, retryDelayMaxMs = 50, firstConnectAttempts = 3),
    )

    @Test
    fun `a connect that hangs ends at once and no other is tried`(): Unit = runBlocking {
        val port = Hanging(line())
        val engine = engine(port)
        try {
            engine.start()
            withTimeout(5_000) { while (port.opens.get() < 1) delay(5) }
            delay(50) // well inside the hanging connect
            val t0 = System.nanoTime()
            engine.abort()
            withTimeout(3_000) { while (engine.isRunning) delay(5) }
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(ms < 1_000, "loop stopped $ms ms after the disconnect")
            delay(300)
            assertEquals(1, port.opens.get(), "no connect attempt after the disconnect")
            assertNotEquals(AcquisitionEngine.LinkState.Up, engine.link.value)
            assertThrows<CableUnavailableException> { runBlocking { engine.exclusive("after") { } } }
        } finally {
            engine.close()
        }
    }

    @Test
    fun `a running job is cut and the cable is not opened again`(): Unit = runBlocking {
        val port = Counting(line())
        val engine = engine(port)
        try {
            engine.start()
            val link = withTimeout(10_000) { engine.link.first { it != AcquisitionEngine.LinkState.Pending } }
            assertEquals(AcquisitionEngine.LinkState.Up, link)
            val opens = port.opens.get()
            val started = CompletableDeferred<Unit>()
            val long = async(Dispatchers.Default) {
                runCatching {
                    engine.exclusive("long") { a ->
                        started.complete(Unit)
                        while (true) a.executeJob("msv70", "IDENT")
                    }
                }
            }
            withTimeout(10_000) { started.await() }
            delay(100)
            val t0 = System.nanoTime()
            engine.abort()
            val result = withTimeout(3_000) { long.await() }
            withTimeout(3_000) { while (engine.isRunning) delay(5) }
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(result.isFailure, "the running job is aborted")
            assertTrue(ms < 1_000, "job and loop stopped $ms ms after the disconnect")
            delay(300)
            assertEquals(opens, port.opens.get(), "the cable is not opened again")
        } finally {
            engine.close()
        }
    }

    @Test
    fun `abort reaches the port through the interface`() {
        var aborted = 0
        val port = object : SerialPort by line() {
            override fun abort() {
                aborted++
            }
        }
        EdInterfaceObd(port).interfaceAbort()
        assertEquals(1, aborted)
    }
}
