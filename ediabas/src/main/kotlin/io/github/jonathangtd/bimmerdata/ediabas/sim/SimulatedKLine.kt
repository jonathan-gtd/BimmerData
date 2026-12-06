/*
 * BimmerData - Copyright (C) 2026 Jonathan GATARD - GPL-3.0-or-later, see LICENSE.
 */
package io.github.jonathangtd.bimmerdata.ediabas.sim

import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceBase
import io.github.jonathangtd.bimmerdata.ediabas.EdInterfaceObd
import io.github.jonathangtd.bimmerdata.ediabas.SerialPort
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A K+DCAN cable plugged into a simulated K-line, as a [SerialPort]: every written byte comes back
 * as echo (single-wire bus), and complete requests ([framing]: BMW-FAST or DS2) with a valid checksum are answered by
 * [responder] after a delay, at the line's byte rate. A functional request may get several
 * replies (one per ECU, see [VehicleSimulator.kLine]). With [realisticTiming] off every byte is
 * available immediately, which isolates the software cost for measurements.
 *
 * No threads: replies are scheduled at write time with a "visible from" timestamp per byte.
 */
class SimulatedKLine(
    /** ECU behaviour: complete request telegram (checksum included) to the replies, empty = silent. */
    var responder: (request: ByteArray) -> List<Reply>,
    var realisticTiming: Boolean = true,
    /** Baud rate the ECU talks at; requests sent at another rate are not understood. */
    var ecuBaudRate: Int = 115200,
    /** How requests are cut out of the written bytes and checked. */
    var framing: Framing = Framing.BmwFast,
) : SerialPort {

    /** Telegram format of the requests on the line. */
    sealed interface Framing {
        /**
         * Total length of the telegram (checksum included) starting at [head], null while more
         * bytes are needed, 0 when [head] cannot start a telegram (the first byte is dropped).
         */
        fun length(head: ByteArray): Int?

        /** True when the last byte is the right checksum. */
        fun checksumOk(telegram: ByteArray): Boolean

        /** BMW-FAST (KWP2000 with BMW header, additive checksum). */
        data object BmwFast : Framing {
            override fun length(head: ByteArray): Int? {
                if (head.size < 4) return null
                if ((head[0].toInt() and 0x80) != 0x80) return 0
                val len = head[0].toInt() and 0x3F
                if (len != 0) return len + 4
                if (head[3].toInt() != 0) return (head[3].toInt() and 0xFF) + 5
                if (head.size < 6) return null
                return ((head[4].toInt() and 0xFF) shl 8) + (head[5].toInt() and 0xFF) + 7
            }

            override fun checksumOk(telegram: ByteArray): Boolean =
                EdInterfaceBase.calcChecksumBmwFast(telegram, telegram.size - 1) == telegram.last()
        }

        /**
         * DS2 (EDIABAS concept 6): XOR checksum, the length byte at [lengthOffset] gives the total
         * length minus [lengthAdd] (classic DS2: offset 1, + 0; the KWP-style header of the MINI
         * EMS2000: offset 3, + 5).
         */
        class Ds2(val lengthOffset: Int = 1, val lengthAdd: Int = 0) : Framing {
            override fun length(head: ByteArray): Int? {
                if (head.size <= lengthOffset) return null
                val total = (head[lengthOffset].toInt() and 0xFF) + lengthAdd
                return if (total < lengthOffset + 2) 0 else total
            }

            override fun checksumOk(telegram: ByteArray): Boolean =
                EdInterfaceObd.calcChecksumXor(telegram, telegram.size - 1) == telegram.last()
        }
    }

    /** One ECU telegram, sent [delayMs] after the end of the request (or of the previous reply). */
    class Reply(val telegram: ByteArray, val delayMs: Int = DefaultP2Ms)

    override val name: String = "Simulated K-line"

    /** Parity the ECU talks with (DS2: even); requests sent with another one are not understood. */
    @Volatile var ecuParity: SerialPort.Parity = SerialPort.Parity.None

    /** DSR as reported by the cable: ignition on. */
    @Volatile var dsrState: Boolean = true

    /** Echo on/off and an optional corruption of the echoed bytes (wiring fault simulation). */
    @Volatile var echo: Boolean = true
    @Volatile var echoTransform: ((ByteArray) -> ByteArray)? = null

    val writes: MutableList<ByteArray> = java.util.Collections.synchronizedList(ArrayList())
    val requests: MutableList<ByteArray> = java.util.Collections.synchronizedList(ArrayList())

    /** Copy of [requests], safe to iterate while another thread keeps sending (the list itself is not). */
    fun requestsSnapshot(): List<ByteArray> = synchronized(requests) { requests.toList() }
    @Volatile var checksumErrors: Int = 0
        private set
    @Volatile var baudRate: Int = 9600
        private set
    @Volatile var parity: SerialPort.Parity = SerialPort.Parity.None
        private set
    @Volatile var dtr: Boolean = false
        private set
    @Volatile var rts: Boolean = false
        private set

    private class TimedByte(val visibleAt: Long, val value: Byte)

    private val lock = ReentrantLock()
    private val dataAvailable = lock.newCondition()
    private val rxQueue = ArrayDeque<TimedByte>()
    private val pending = ArrayList<Byte>()
    private var lineBusyUntil = 0L
    private var open = false
    private var cancelled = false

    override val isOpen: Boolean get() = lock.withLock { open }

    override fun open() = lock.withLock { open = true }

    override fun close() = lock.withLock {
        open = false
        rxQueue.clear()
        pending.clear()
        dataAvailable.signalAll()
    }

    override fun setParameters(baudRate: Int, dataBits: Int, parity: SerialPort.Parity, stopBits: Int) {
        checkOpen()
        this.baudRate = baudRate
        this.parity = parity
    }

    override fun write(data: ByteArray, offset: Int, length: Int) {
        checkOpen()
        val bytes = data.copyOfRange(offset, offset + length)
        keepLast(writes, bytes)
        lock.withLock {
            val now = System.nanoTime()
            var t = maxOf(now, lineBusyUntil)
            val echoBytes = echoTransform?.invoke(bytes) ?: bytes
            for (b in echoBytes) {
                t += byteNanos()
                if (echo) rxQueue.addLast(TimedByte(if (realisticTiming) t else now, b))
            }
            lineBusyUntil = if (realisticTiming) t else now
            pending.addAll(bytes.toList())
            assembleRequests()
            dataAvailable.signalAll()
        }
    }

    /** Extracts complete telegrams from the written bytes and schedules the ECU replies. */
    private fun assembleRequests() {
        while (pending.isNotEmpty()) {
            val head = ByteArray(minOf(pending.size, 6)) { pending[it] }
            val length = framing.length(head) ?: return
            if (length == 0) { // cannot start a telegram: drop a byte
                pending.removeAt(0)
                continue
            }
            if (pending.size < length) return
            val request = ByteArray(length) { pending[it] }
            repeat(length) { pending.removeAt(0) }
            keepLast(requests, request)
            if (!framing.checksumOk(request)) {
                checksumErrors++
                continue // the ECU ignores corrupted telegrams
            }
            if (baudRate != ecuBaudRate || parity != ecuParity) continue
            val now = System.nanoTime()
            var t = if (realisticTiming) lineBusyUntil else now
            for (reply in responder(request)) {
                if (realisticTiming) t += reply.delayMs * 1_000_000L
                for (b in reply.telegram) {
                    if (realisticTiming) t += byteNanos()
                    rxQueue.addLast(TimedByte(t, b))
                }
            }
            lineBusyUntil = maxOf(lineBusyUntil, t)
        }
    }

    /** Start, 8 data bits, parity when set, stop. */
    private fun byteNanos(): Long = (if (parity == SerialPort.Parity.None) 10L else 11L) * 1_000_000_000L / baudRate

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        checkOpen()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        lock.withLock {
            while (true) {
                if (cancelled) {
                    cancelled = false
                    return 0
                }
                val now = System.nanoTime()
                var n = 0
                while (n < length && rxQueue.isNotEmpty() && rxQueue.first().visibleAt <= now) {
                    buffer[offset + n] = rxQueue.removeFirst().value
                    n++
                }
                if (n > 0) return n
                if (now >= deadline || !open) return 0
                val next = rxQueue.firstOrNull()?.visibleAt ?: deadline
                dataAvailable.awaitNanos(minOf(deadline, next) - now)
            }
        }
    }

    /** Drops what has been received so far; bytes still "on the line" arrive later, like on a real bus. */
    override fun purgeInput() = lock.withLock {
        val now = System.nanoTime()
        while (rxQueue.isNotEmpty() && rxQueue.first().visibleAt <= now) rxQueue.removeFirst()
    }

    override fun setDtr(value: Boolean) {
        dtr = value
    }

    override fun setRts(value: Boolean) {
        rts = value
    }

    override fun getDsr(): Boolean {
        checkOpen()
        return dsrState
    }

    override fun cancelRead() = lock.withLock {
        cancelled = true
        dataAvailable.signalAll()
    }

    private fun checkOpen() {
        if (!isOpen) throw IOException("$name not open")
    }

    companion object {
        /** Typical delay between request end and the first answer byte of a K-line ECU (P2). */
        const val DefaultP2Ms = 8

        /** Line with one ECU answering through a single-telegram responder (null = silent), e.g. [EcuSimulator.respond]. */
        fun withEcu(realisticTiming: Boolean = true, p2Ms: Int = DefaultP2Ms, respond: (ByteArray) -> ByteArray?): SimulatedKLine =
            SimulatedKLine({ request -> respond(request)?.let { listOf(Reply(it, p2Ms)) } ?: emptyList() }, realisticTiming)

        /** Line with [simulator] answering after its per-service [EcuSimulator.responseDelayMs] (MSV70-like timing). */
        fun withSimulator(simulator: EcuSimulator, realisticTiming: Boolean = true): SimulatedKLine =
            SimulatedKLine(
                { request -> simulator.respond(request)?.let { listOf(Reply(it, simulator.responseDelayMs(request))) } ?: emptyList() },
                realisticTiming,
            )
    }
}

/** Frames kept by [SimulatedKLine]: the app may run the simulation for hours. */
private const val MaxKeptFrames = 10_000

private fun keepLast(list: MutableList<ByteArray>, frame: ByteArray) {
    synchronized(list) {
        list.add(frame)
        val extra = list.size - MaxKeptFrames
        if (extra > 0) list.subList(0, extra).clear()
    }
}
