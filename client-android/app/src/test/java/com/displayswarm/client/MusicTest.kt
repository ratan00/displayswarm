package com.displayswarm.client

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicTest {
    /** Trimmed from real answers. */
    private val audius = """{"data":[
        {"id":"YmJWK","title":"kirbytape","is_streamable":true,"is_stream_gated":false,"user":{"name":"omgkirby"}},
        {"id":"paid1","title":"Gated","is_streamable":true,"is_stream_gated":true,"user":{"name":"x"}},
        {"id":"gone1","title":"Gone","is_delete":true,"user":{"name":"x"}},
        {"id":"../../etc","title":"Odd id","user":{"name":"x"}}]}"""

    private fun station(name: String, url: String, hls: Int = 0) =
        """{"name":" $name ","url_resolved":"$url","hls":$hls,"country":"Switzerland","tags":"jazz,srg,swing,extra"}"""

    @Test fun audiusOffersOnlyWhatPlays() {
        val t = MusicCatalog.AUDIUS.parse(audius).single()
        assertEquals("kirbytape", t.title)
        assertEquals("omgkirby", t.artist)
        assertEquals("https://api.audius.co/v1/tracks/YmJWK/stream?app_name=DisplaySwarm", t.uri)
        assertFalse(t.live)
    }

    @Test fun radioLeavesOutPlainHttpAndHls() {
        val list = MusicCatalog.RADIO.parse("[" + station("Swiss Jazz", "https://a.ch/1") + "," + station("Old", "http://b.ch/2") + "," + station("Hls", "https://c.ch/3", 1) + "]")
        assertEquals(listOf(Track("Swiss Jazz", "Switzerland \u00b7 jazz, srg, swing", "https://a.ch/1", live = true)), list)
    }

    @Test fun queriesAreEscapedAndAnEmptyOneAsksForWhatIsPopular() {
        assertTrue(MusicCatalog.AUDIUS.url("a&b c").contains("query=a%26b%20c&"))
        assertTrue(MusicCatalog.AUDIUS.url("").contains("/trending?"))
        assertFalse(MusicCatalog.RADIO.url(" ".trim()).contains("name="))
    }

    @Test fun radioAlsoLooksForStylesAndCountriesWithoutDoubles() {
        val asked = ArrayList<String>()
        val found = MusicCatalog.RADIO.search(" Jazz ") { url ->
            asked += url
            "[" + station("One", "https://a.ch/1") + (if ("tag=jazz" in url) "," + station("Two", "https://a.ch/2") else "") + "]"
        }
        assertEquals(3, asked.size)
        assertEquals(listOf("One", "Two"), found.map { it.title })
    }

    private fun pcm(vararg v: Int): ByteBuffer =
        ByteBuffer.allocate(v.size * 2).order(ByteOrder.nativeOrder()).also { b -> v.forEach { b.putShort(it.toShort()) }; b.flip() }

    @Test fun fifoGivesWholePiecesInOrder() {
        val f = PcmFifo(8)
        val out = ShortArray(4)
        f.put(pcm(1, 2), 2)
        assertFalse(f.take(out))
        val more = pcm(3, 4, 5, 6)
        f.put(more, 2)
        assertEquals("the player's buffer must stay unread", 0, more.position())
        assertTrue(f.take(out))
        assertArrayEquals(shortArrayOf(1, 2, 3, 4), out)
        assertEquals(1, f.frames)
        f.clear()
        assertEquals(0, f.frames)
    }

    @Test fun fifoTurnsMonoAndSurroundIntoStereo() {
        val f = PcmFifo(8)
        f.put(pcm(7), 1)
        f.put(pcm(1, 2, 3, 4, 5, 6), 6)
        val out = ShortArray(4)
        assertTrue(f.take(out))
        assertArrayEquals(shortArrayOf(7, 7, 1, 2), out)
    }

    /** The processors the player is built with, fed the way its output feeds them. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun play(rate: Int, jumped: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(), then: (List<androidx.media3.common.audio.AudioProcessor>) -> Unit = {}): PcmFifo {
        val fifo = PcmFifo(96_000)
        val chain = MusicPlayer.tapInto(fifo, jumped)
        var format = androidx.media3.common.audio.AudioProcessor.AudioFormat(rate, 2, androidx.media3.common.C.ENCODING_PCM_16BIT)
        for (p in chain) {
            val out = p.configure(format)
            if (p.isActive) format = out
        }
        assertEquals(48_000, format.sampleRate)
        val active = chain.filter { it.isActive }
        active.forEach { it.flush(androidx.media3.common.audio.AudioProcessor.StreamMetadata.DEFAULT) }
        repeat(100) { block ->
            val n = rate / 100
            val b = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
            for (i in 0 until n) {
                val v = (8000 * Math.sin(2 * Math.PI * 441 * (block * n + i) / rate)).toInt()
                b.putShort(v.toShort()).putShort((-v).toShort())
            }
            b.flip()
            var data: ByteBuffer = b
            for (p in active) {
                p.queueInput(data)
                data = p.output
            }
        }
        then(active)
        return fifo
    }

    @Test fun songsOfAnyRateReachTheListenersAt48kHz() {
        for (rate in listOf(44_100, 48_000)) {
            val fifo = play(rate)
            assertTrue("$rate Hz gave ${fifo.frames} frames", fifo.frames in 47_000..48_000)
            val pcm = ShortArray(47_000 * 2)
            assertTrue(fifo.take(pcm))
            val left = pcm.filterIndexed { i, _ -> i % 2 == 0 }
            // 441 Hz stays 441 Hz: two sign changes a turn.
            val crossings = left.zipWithNext().count { (a, b) -> (a < 0) != (b < 0) }
            assertTrue("$crossings", crossings in 850..875)
            assertTrue("left and right mixed up", pcm.indices.step(2).all { Math.abs(pcm[it] + pcm[it + 1]) <= 2 })
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun theEndOfASongIsKeptAndAJumpIsNot() {
        val jumped = java.util.concurrent.atomic.AtomicBoolean()
        fun flush(all: List<androidx.media3.common.audio.AudioProcessor>) =
            all.forEach { it.flush(androidx.media3.common.audio.AudioProcessor.StreamMetadata.DEFAULT) }
        val kept = play(48_000, jumped) { all -> all.last().queueEndOfStream(); flush(all) }
        assertEquals(48_000, kept.frames)
        val dropped = play(48_000, jumped) { all -> jumped.set(true); flush(all) }
        assertEquals(0, dropped.frames)
    }

    @Test fun aFullFifoLosesTheOldestAndKeepsLeftAndRightApart() {
        val f = PcmFifo(2)
        f.put(pcm(1, -1, 2, -2, 3, -3), 2)
        val out = ShortArray(4)
        assertTrue(f.take(out))
        assertArrayEquals(shortArrayOf(2, -2, 3, -3), out)
    }
}
