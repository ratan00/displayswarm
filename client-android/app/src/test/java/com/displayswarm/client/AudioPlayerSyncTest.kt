package com.displayswarm.client

import android.media.AudioTrack
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioTrack

/**
 * An output that plays 48 kHz stereo in real time from a 40 ms buffer, and notes when each
 * piece starts to sound. Robolectric's own takes no 16-bit samples and no time.
 */
@Implements(AudioTrack::class)
class RealTimeTrack : ShadowAudioTrack() {
    @Implementation
    protected fun native_write_short(data: ShortArray, offset: Int, count: Int, format: Int, blocking: Boolean): Int {
        val now = System.nanoTime() / 1000
        val at = synchronized(lock) {
            if (endsUs < now) endsUs = now // it ran dry
            endsUs.also {
                if (count > 0) heard += Triple(it, count / 2, data[offset].toInt())
                endsUs += count / 2 * 1_000_000L / 48_000
                written += count / 2
            }
        }
        val wait = at - now - 40_000
        if (wait > 0) Thread.sleep(wait / 1000)
        return count
    }

    @Implementation
    override fun getPlaybackHeadPosition(): Int = synchronized(lock) {
        (written - ((endsUs - System.nanoTime() / 1000).coerceAtLeast(0) * 48 / 1000)).toInt()
    }

    companion object {
        val lock = Any()
        val heard = ArrayList<Triple<Long, Int, Int>>()
        private var endsUs = 0L
        private var written = 0L

        fun clear() = synchronized(lock) { heard.clear(); endsUs = 0; written = 0 }

        /** When something louder than nothing began to sound, and how much of it there was, in samples per channel. */
        fun loud() = synchronized(lock) { heard.filter { it.third != 0 } }
    }
}

/** The sharing phone's own way to the speaker while it keeps in step with its listeners. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [RealTimeTrack::class])
class AudioPlayerSyncTest {
    private val app = RuntimeEnvironment.getApplication()
    private val player = AudioPlayer(app, always = true)

    @Before fun start() {
        RealTimeTrack.clear()
        player.onSessionStart(PhoneServiceContext(app, Wire.FEATURE_AUDIO_OUT, {}, ClockSync().apply { addSample(0, 0, 0, 0) }))
    }

    @After fun close() = player.onSessionEnd()

    /** Plays a second of sound; returns how long after its stamp the last of it was heard, in ms, and how much was. */
    private fun second(value: Short): Pair<Long, Int> {
        val start = PhoneClock.nowUs()
        for (i in 0 until 50) {
            val at = start + i * 20_000L
            while (PhoneClock.nowUs() < at) Thread.sleep(1)
            player.play(ShortArray(960 * 2) { value }, at)
        }
        Thread.sleep(700)
        val mine = RealTimeTrack.loud().filter { it.third == value.toInt() }
        assertTrue("nothing was heard", mine.isNotEmpty())
        return (mine.last().first - (start + 49 * 20_000L)) / 1000 to mine.sumOf { it.second }
    }

    @Test fun soundIsHeardWholeAndAtItsTimeAlsoAfterAChangeAndAPause() {
        // Without a time from Android the player counts on 40 ms between the output's buffer and the ear.
        val path = 40L
        for ((i, delay) in listOf(250L, 400L, 200L).withIndex()) {
            player.onMessage(Wire.Message.AudioSync(delay * 1000))
            val (after, samples) = second((1000 + i).toShort())
            assertTrue("heard ${after + path} ms after, not $delay", abs(after + path - delay) <= 15)
            assertTrue("$samples of 48000 samples heard", samples in 46_000..48_300)
        }
    }

    @Test fun aSlowSpeakerIsFedEarlier() {
        AppSettings.from(app).speakerDelayMs = 100f
        player.onMessage(Wire.Message.AudioSync(300_000))
        val (after, _) = second(1000)
        assertTrue("$after", abs(after + 40 - 200) <= 15)
    }
}
