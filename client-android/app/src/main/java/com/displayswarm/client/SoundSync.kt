package com.displayswarm.client

import kotlin.math.abs

/** What one phone measured of itself. [errorUs] is how far its sound is from where it should be, null while unknown. */
data class SyncReport(val latencyUs: Long?, val errorUs: Long?)

/** How the phones of one share stand, for the screen. [delayUs] 0 means that nobody waits for anybody. */
data class SyncStatus(val delayUs: Long = 0, val worstErrorUs: Long? = null, val latencyUs: Long? = null)

/**
 * The one play-out delay all phones of a share use: what the sharer stamped with
 * time T is heard everywhere at T + delay. The slowest phone sets it. It grows at
 * once, as a phone that cannot keep up is out of step now, and shrinks only after
 * a calm while, as each change is a small gap for everyone.
 */
class SyncGroup(private val minUs: Long = MIN_US) {
    var delayUs = 0L
        private set
    private var lowSinceMs: Long? = null
    private var again = false

    /** [latencies] of the phones that have reported so far; [complete] if that is all of them. */
    fun update(latencies: List<Long>, nowMs: Long, complete: Boolean = true): Long {
        val slowest = latencies.maxOrNull()
        if (slowest == null) {
            if (delayUs == 0L) delayUs = START_US
            return delayUs
        }
        val need = (slowest + MARGIN_US).coerceIn(minUs, MAX_US)
        val fresh = again && complete
        if (fresh) again = false
        if (need > delayUs || (fresh && need < delayUs - MARGIN_US)) {
            // Some to spare, so that the next slightly slower report does not move everyone again.
            delayUs = (need + MARGIN_US).coerceAtMost(MAX_US)
            lowSinceMs = null
        } else if (need < delayUs - SHRINK_US) {
            val since = lowSinceMs ?: nowMs.also { lowSinceMs = it }
            if (nowMs - since >= CALM_MS) {
                delayUs = need + MARGIN_US
                lowSinceMs = null
            }
        } else lowSinceMs = null
        return delayUs
    }

    /** Lets the delay shrink at once, but only when every phone has reported anew: two changes would be two gaps. */
    fun remeasure() {
        again = true
    }

    companion object {
        const val START_US = 250_000L
        const val MIN_US = 150_000L
        const val MAX_US = 1_000_000L
        const val MARGIN_US = 20_000L
        const val SHRINK_US = 80_000L
        const val CALM_MS = 30_000L
    }
}

/** What to do with one chunk: put [silence] samples before it, take [drop] off its front, or play it as [length] samples. */
data class SyncStep(val silence: Int = 0, val drop: Int = 0, val length: Int)

/**
 * Holds the sound on its time. [SyncAlign], for the PC's sound, cuts pieces out or
 * puts silence in; in music that is heard as clicks. This one plays a hair faster
 * or slower instead, too little to notice, and jumps only where it is far off.
 */
class SyncServo(private val sampleRate: Int = 48_000) {
    private var smoothUs = 0.0
    private var settled = false
    private var steering = false
    private var far = 0
    private var toDrop = 0
    private var measured = 0

    /** The smoothed distance from where the sound should be, null until that has been measured for a while. */
    @Volatile
    var errorUs: Long? = null
        private set

    /** The sound was interrupted, or everything is measured anew: jump right to the place. */
    fun reset() {
        settled = false
        far = 0
        toDrop = 0
    }

    /** [errorUs]: how much later than it should the next chunk of [samples] would be heard. */
    fun next(errorUs: Long, samples: Int): SyncStep {
        if (toDrop > 0) return dropping(samples)
        if (abs(errorUs) > JUMP_US) {
            // One odd reading of the clock of the output is no reason for a gap.
            if (settled && ++far < FAR_CHUNKS) return SyncStep(length = samples)
            return jump(errorUs, samples)
        }
        far = 0
        if (!settled) return jump(errorUs, samples)
        smoothUs += (errorUs - smoothUs) / SMOOTHING
        if (measured < MEASURED_CHUNKS) measured++ else this.errorUs = smoothUs.toLong()
        steering = abs(smoothUs) > if (steering) STOP_US else START_US
        if (!steering) return SyncStep(length = samples)
        val most = samples / MAX_STRETCH
        val by = (smoothUs * sampleRate / 1e6 / CHUNKS_TO_CORRECT).let { if (it > 0) maxOf(it, 1.0) else minOf(it, -1.0) }.toInt().coerceIn(-most, most)
        // What is corrected now need not be measured first.
        smoothUs -= by * 1e6 / sampleRate
        return SyncStep(length = samples - by)
    }

    private fun jump(errorUs: Long, samples: Int): SyncStep {
        far = 0
        settled = true
        steering = false
        smoothUs = 0.0
        measured = 0
        this.errorUs = null
        val n = (abs(errorUs) * sampleRate / 1_000_000).toInt()
        if (errorUs <= 0) return SyncStep(silence = n, length = samples)
        toDrop = n
        return dropping(samples)
    }

    private fun dropping(samples: Int): SyncStep {
        val d = minOf(toDrop, samples)
        toDrop -= d
        return SyncStep(drop = d, length = samples - d)
    }

    companion object {
        const val JUMP_US = 50_000L
        private const val FAR_CHUNKS = 4
        private const val SMOOTHING = 16
        private const val MEASURED_CHUNKS = 2 * SMOOTHING
        private const val START_US = 2_000.0
        private const val STOP_US = 500.0
        private const val CHUNKS_TO_CORRECT = 25
        /** At most one sample in this many: half a percent, less than a tenth of a semitone. */
        private const val MAX_STRETCH = 200

        /** [pcm] played as [length] samples per channel; the ends stay, so chunks still join without a click. */
        fun stretch(pcm: ShortArray, channels: Int, length: Int): ShortArray {
            val from = pcm.size / channels
            if (from == length || from < 2 || length < 2) return pcm
            val out = ShortArray(length * channels)
            for (i in 0 until length) {
                val at = i.toDouble() * (from - 1) / (length - 1)
                val a = at.toInt().coerceAtMost(from - 2)
                val f = at - a
                for (c in 0 until channels) {
                    val x = pcm[a * channels + c]
                    out[i * channels + c] = Math.round(x + (pcm[(a + 1) * channels + c] - x) * f).toInt().toShort()
                }
            }
            return out
        }
    }
}
