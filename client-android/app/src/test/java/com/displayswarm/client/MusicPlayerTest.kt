package com.displayswarm.client

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSession
import android.os.Looper
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The real player and service on a simulated Android, with real sound files. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MusicPlayerTest {
    @get:Rule val dir = TemporaryFolder()

    private lateinit var songs: List<Track>
    private val closing = ArrayList<() -> Unit>()

    @Before fun files() {
        songs = listOf("one", "two", "three", "four").map { Track(it, "band", wav(it).toURI().toString()) }
    }

    @After fun close() = closing.forEach { it() }

    /**
     * [SECONDS] of 8 kHz mono silence. The simulated output plays faster than the
     * clock, so not too short; and past 1 MiB it stalls, with a stock player too.
     */
    private fun wav(name: String): File {
        val n = 8_000 * 2 * SECONDS
        val b = ByteBuffer.allocate(44 + n).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + n).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(8_000).putInt(8_000 * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(n)
        return File(dir.root, "$name.wav").apply { writeBytes(b.array()) }
    }

    /** Lets the simulated phone's clock run until [done]. */
    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000L
        while (!done()) {
            assertTrue("never happened: $what; ${now?.copy(queue = emptyList())}", System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(2)
        }
    }

    private var now: NowPlaying? = null

    private fun player() = MusicPlayer(RuntimeEnvironment.getApplication(), { _, _ -> }, { now = it }).also { p -> closing += { p.close() } }

    private fun titles() = now!!.queue.map { it.title }

    private fun playing(title: String) = until("$title plays") { now.let { it?.track?.title == title && it.playing && !it.loading } }

    @Test fun theQueueIsWhatWillBeHeard() {
        val p = player()
        p.play(songs.take(2), 0)
        playing("one")
        until("length known") { now!!.durationMs == SECONDS * 1_000L }
        assertTrue(now!!.hasNext)
        p.enqueue(listOf(songs[2]), next = true)
        p.enqueue(listOf(songs[3]), next = false)
        until("queued") { titles() == listOf("one", "three", "two", "four") }
        p.remove(0)
        p.remove(2)
        until("only what comes after can be removed") { titles() == listOf("one", "three", "four") }
        p.skip(1)
        playing("three")
        p.jumpTo(2)
        playing("four")
        assertFalse(now!!.hasNext)
        p.seekTo(0)
        p.skip(-1)
        playing("three")
        p.play(songs, 1)
        playing("two")
        p.shuffleRest()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("one", "two"), titles().take(2))
        assertEquals(setOf("three", "four"), titles().drop(2).toSet())
    }

    @Test fun previousStartsASongOverOnceItIsUnderWay() {
        val p = player()
        p.play(songs, 1)
        playing("two")
        p.seekTo(10_000)
        until("moved") { p.positionMs >= 10_000 }
        p.skip(-1)
        assertTrue("back at the start", p.positionMs < 3_000)
        assertEquals("two", now!!.track.title)
        p.skip(-1)
        playing("one")
    }

    @Test fun repeatAndTheEnd() {
        val p = player()
        p.play(songs.take(2), 1)
        playing("two")
        p.setRepeat(Repeat.ALL)
        until("repeat all") { now!!.repeat == Repeat.ALL && now!!.hasNext }
        p.seekTo(SECONDS * 1_000L - 100)
        playing("one")
        p.setRepeat(Repeat.OFF)
        p.jumpTo(1)
        p.seekTo(SECONDS * 1_000L - 100)
        until("ended") { now!!.track.title == "two" && !now!!.playing }
        p.setPlaying(true)
        playing("one")
    }

    @Test fun aMissingSongIsSkippedButNotForever() {
        val gone = Track("gone", "", File(dir.root, "gone.wav").toURI().toString())
        val p = player()
        p.play(listOf(gone, songs[0]), 0)
        playing("one")
        assertNull(now!!.error)
        p.setRepeat(Repeat.ALL)
        p.play(listOf(gone, gone.copy(title = "gone too")), 0)
        until("gives up") { now!!.error != null && !now!!.playing }
    }

    @Test fun theServiceShowsControlsAndObeysThem() {
        val app = RuntimeEnvironment.getApplication()
        SoundShareService.play(app, songs, 0)
        val service = Robolectric.buildService(SoundShareService::class.java, shadowOf(app).nextStartedService).create().startCommand(0, 1)
        closing += { if (SoundShareService.controls != null) service.destroy() }
        fun state() = SoundShareService.state.value as? SoundShareState.Sharing
        until("playing") { state()?.music.let { it?.playing == true && !it.loading && it.durationMs > 0 } }
        assertNull("without a network to share on it still plays", state()!!.code)

        fun shown(): Notification = shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(42)
        assertEquals("one", shown().extras.getString(Notification.EXTRA_TITLE))
        assertEquals(listOf("Previous", "Pause", "Next", "Stop"), shown().actions.map { it.title.toString() })
        @Suppress("DEPRECATION")
        val token = shown().extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
        assertNotNull(token)
        assertNotNull(MediaController(app, token!!))

        fun press(action: String) = service.get().onStartCommand(Intent(app, SoundShareService::class.java).setAction(action), 0, 2)
        press(MusicSession.CMD_NEXT)
        until("next") { state()?.music?.track?.title == "two" }
        press(MusicSession.CMD_PAUSE)
        until("paused") { state()?.music?.playing == false }
        until("notification follows") { shown().actions.map { it.title.toString() } == listOf("Previous", "Play", "Next", "Stop") }
        assertEquals("two", shown().extras.getString(Notification.EXTRA_TITLE))
        SoundShareService.enqueue(app, listOf(songs[0]), next = true)
        until("queued") { state()?.music?.queue?.size == 5 }
        press(MusicSession.CMD_STOP)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        service.destroy()
        assertEquals(SoundShareState.Idle(null), SoundShareService.state.value)
        assertNull(SoundShareService.controls)
    }

    private companion object {
        const val SECONDS = 60
    }
}
