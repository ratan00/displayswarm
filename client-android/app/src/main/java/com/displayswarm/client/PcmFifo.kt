package com.displayswarm.client

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Between the music player, which hands over sound in bursts ahead of time, and
 * the sender, which needs an even 20 ms: a queue of stereo 16-bit samples. The
 * player keeps it as full as its own output buffer, so taking from it at the
 * speed of the clock keeps the listeners in step with this phone.
 */
class PcmFifo(capacityFrames: Int) {
    private val buf = ShortArray(capacityFrames * 2)
    private var start = 0
    private var size = 0

    val frames: Int @Synchronized get() = size / 2

    /** Adds 16-bit samples of [channels] channels: mono is doubled, of more than two the front pair is kept. A full queue loses its oldest. */
    @Synchronized
    fun put(pcm: ByteBuffer, channels: Int) {
        // Read through a view: the buffer's position belongs to the player.
        val s = pcm.slice().order(ByteOrder.nativeOrder()).asShortBuffer()
        val n = s.remaining() / channels
        for (i in 0 until n) {
            push(s.get(i * channels))
            push(s.get(i * channels + if (channels > 1) 1 else 0))
        }
    }

    private fun push(v: Short) {
        if (size == buf.size) {
            // Two at a time, or left and right would swap.
            start = (start + 2) % buf.size
            size -= 2
        }
        buf[(start + size) % buf.size] = v
        size++
    }

    /** Fills [out] (interleaved stereo), or takes nothing and returns false if there is not enough. */
    @Synchronized
    fun take(out: ShortArray): Boolean {
        if (size < out.size) return false
        for (i in out.indices) out[i] = buf[(start + i) % buf.size]
        start = (start + out.size) % buf.size
        size -= out.size
        return true
    }

    @Synchronized
    fun clear() {
        start = 0
        size = 0
    }
}
