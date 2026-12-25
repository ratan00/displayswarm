package com.displayswarm.client

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/**
 * Outgoing packets of a session, in order. When a slow link lets it fill up,
 * only packets a later one makes up for are dropped, oldest first: movement,
 * microphone sound and housekeeping. A lost key-up or finger-up would leave the
 * key or button held on the PC, so those stay.
 */
class SendQueue(private val limit: Int = 256, private val hardLimit: Int = 4096) {
    private val packets = ArrayDeque<ByteArray>()
    private val ready = Channel<Unit>(1, BufferOverflow.DROP_OLDEST)
    private var closed = false

    /** Queues [packet]; false if it was dropped instead. */
    fun offer(packet: ByteArray): Boolean {
        synchronized(packets) {
            if (closed) return false
            if (packets.size >= limit) {
                val old = packets.indexOfFirst(::isDisposable)
                if (old >= 0) packets.removeAt(old)
                // The link has been stuck for long; its watchdog is about to end the session.
                else if (isDisposable(packet) || packets.size >= hardLimit) return false
            }
            packets.addLast(packet)
        }
        ready.trySend(Unit)
        return true
    }

    /** The next packet, waiting for one; null once closed and empty. */
    suspend fun next(): ByteArray? {
        while (true) {
            synchronized(packets) {
                packets.removeFirstOrNull()?.let { return it }
                if (closed) return null
            }
            ready.receiveCatching()
        }
    }

    fun close() {
        synchronized(packets) { closed = true }
        ready.close()
    }

    companion object {
        /** Whether a framed message may be lost without leaving the PC in a wrong state. */
        fun isDisposable(packet: ByteArray): Boolean {
            if (packet.size < Wire.HEADER_SIZE) return false
            val first = packet.getOrNull(Wire.HEADER_SIZE)?.toInt()
            return when (packet[4].toInt() and 0xFF) {
                Wire.MSG_TOUCH, Wire.MSG_PEN, Wire.MSG_MOUSE ->
                    first == Wire.ACTION_MOVE || first == Wire.ACTION_HOVER_MOVE
                Wire.MSG_MIC_FRAME, Wire.MSG_PING, Wire.MSG_HEARTBEAT, Wire.MSG_STATS -> true
                else -> false
            }
        }
    }
}
