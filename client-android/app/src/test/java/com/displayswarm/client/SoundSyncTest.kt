package com.displayswarm.client

import java.net.InetAddress
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Keeping the phones of a share in step: the shared delay, the correction, and the packets that carry both. */
class SoundSyncTest {
    private val cleanup = ArrayList<() -> Unit>()

    @After fun close() = cleanup.asReversed().forEach { it() }

    @Test fun theSlowestPhoneSetsTheDelay() {
        val g = SyncGroup()
        assertEquals("before anything is known", SyncGroup.START_US, g.update(emptyList(), 0))
        assertEquals(SyncGroup.START_US, g.update(listOf(200_000), 0))
        val high = g.update(listOf(90_000, 400_000), 0)
        assertTrue("$high", high in 420_000..450_000)
        assertEquals("a little slower moves nobody", high, g.update(listOf(415_000), 0))
        assertEquals("never without end", SyncGroup.MAX_US, g.update(listOf(9_000_000), 0))
    }

    @Test fun theDelayShrinksOnlyAfterACalmWhileOrWhenAsked() {
        val g = SyncGroup()
        val high = g.update(listOf(500_000), 0)
        assertEquals(high, g.update(listOf(200_000), 1_000))
        assertEquals("a slow moment starts the wait over", high, g.update(listOf(500_000), 20_000))
        assertEquals(high, g.update(listOf(200_000), 21_000))
        assertEquals(high, g.update(listOf(200_000), 50_000))
        assertTrue(g.update(listOf(200_000), 51_000) < high)

        val again = g.update(listOf(500_000), 60_000)
        g.remeasure()
        assertEquals("one is still measuring", again, g.update(listOf(200_000), 60_001, complete = false))
        assertTrue(g.update(listOf(200_000), 60_002) < again)
    }

    /**
     * A phone whose sound output runs [ppm] too fast and is read with [noiseUs] of error;
     * returns how far off its sound really was, chunk by chunk.
     */
    private fun play(servo: SyncServo, chunks: Int, startUs: Double, ppm: Double = 0.0, noiseUs: Int = 0, moved: Pair<Int, Double>? = null): List<Double> {
        val rng = Random(1)
        val n = 960
        var error = startUs
        return (0 until chunks).map { i ->
            if (i == moved?.first) error += moved.second
            val read = error + if (noiseUs > 0) rng.nextInt(2 * noiseUs) - noiseUs else 0
            val s = servo.next(read.toLong(), n)
            assertEquals("what is dropped is not played", n, s.drop + s.length + if (s.drop == 0) n - s.length else 0)
            val heard = error + s.silence / 48e3 * 1e6
            // The next chunk comes later by what was added here, and earlier by what the output runs too fast.
            error = heard + (s.length - n) / 48e3 * 1e6 - n / 48e3 * ppm
            heard
        }
    }

    @Test fun aPhoneJumpsToItsPlaceAndStaysThere() {
        for (start in listOf(-250_000.0, -3_000.0, 7_000.0, 180_000.0)) {
            val off = play(SyncServo(), 3_000, start, ppm = 100.0, noiseUs = 2_000)
            assertTrue("$start: ${off.drop(20).maxOf { abs(it) }}", off.drop(20).all { abs(it) < 5_000 })
        }
    }

    @Test fun aSmallChangeIsMadeUpWithoutAGap() {
        val servo = SyncServo()
        val steps = ArrayList<SyncStep>()
        servo.next(0, 960)
        var error = 30_000.0
        repeat(1_000) {
            val s = servo.next(error.toLong(), 960).also(steps::add)
            error += (s.length - 960) / 48e3 * 1e6
        }
        assertTrue("$error", abs(error) < 2_500)
        assertTrue(steps.all { it.silence == 0 && it.drop == 0 && abs(it.length - 960) <= 4 })
    }

    @Test fun oneOddReadingIsIgnoredButALastingOneIsNot() {
        val servo = SyncServo()
        servo.next(0, 960)
        assertEquals(SyncStep(length = 960), servo.next(300_000, 960))
        assertEquals(SyncStep(length = 960), servo.next(0, 960))
        val off = play(servo, 200, 0.0, moved = 50 to -120_000.0)
        assertTrue(off.drop(60).all { abs(it) < 2_500 })
    }

    @Test fun theErrorIsShownOnlyOnceMeasured() {
        val servo = SyncServo()
        servo.next(-250_000, 960)
        repeat(10) { servo.next(1_000, 960) }
        assertNull(servo.errorUs)
        repeat(100) { servo.next(1_000, 960) }
        assertTrue("${servo.errorUs}", servo.errorUs!! in 800..1_000)
        servo.reset()
        servo.next(-90_000, 960)
        assertNull(servo.errorUs)
    }

    @Test fun stretchingKeepsTheTone() {
        val tone = ShortArray(960 * 2) { (10_000 * sin(it / 2 * 2 * Math.PI * 440 / 48_000)).toInt().let { v -> if (it % 2 == 0) v else -v }.toShort() }
        assertArrayEquals(tone, SyncServo.stretch(tone, 2, 960))
        for (n in listOf(956, 964)) {
            val out = SyncServo.stretch(tone, 2, n)
            assertEquals(n * 2, out.size)
            assertEquals("joins what came before", tone[0], out[0])
            assertEquals("joins what comes after", tone.last(), out.last())
            for (i in 1 until n) assertTrue("no click", abs(out[i * 2] - out[i * 2 - 2]) < 700)
            for (i in 0 until n) assertTrue("the sides stay apart", abs(out[i * 2] + out[i * 2 + 1]) <= 1)
        }
    }

    @Test fun packetsRoundTrip() {
        val p = SoundPackets.probe(7, 123_456_789, SyncReport(140_000, -2_500))
        assertEquals(7L, SoundPackets.id(p))
        assertEquals(SyncReport(140_000, -2_500), SoundPackets.probe(p)!!.report)
        assertEquals(123_456_789L, SoundPackets.probe(p)!!.sentUs)
        assertEquals(SyncReport(null, null), SoundPackets.probe(SoundPackets.probe(7, 1, SyncReport(null, null)))!!.report)
        assertNull("one from before there was sync", SoundPackets.probe(SoundPackets.withId(AudioUdpClient.KIND_PROBE, 7)))
        val s = SoundPackets.sync(SoundPackets.sync(SoundPackets.Sync(1, 2, 3, 250_000, 9)))!!
        assertEquals(listOf(1L, 2L, 3L, 250_000L, 9L), listOf(s.t1, s.t2, s.t3, s.delayUs, s.round.toLong()))
        assertNull(SoundPackets.sync(p))
    }

    private val key = ByteArray(32) { it.toByte() }
    private val status = CopyOnWriteArrayList<SyncStatus>()

    private fun sender(own: () -> SyncReport?): Pair<SoundSender, Int> {
        val sockets = SoundSender.open(listOf(InetAddress.getByName("127.0.0.1")))
        val s = SoundSender(sockets, key, own = own, onSync = { status += it }) {}
        s.start()
        cleanup += s::close
        return s to sockets.single().localPort
    }

    private inner class Phone(port: Int, @Volatile var report: SyncReport) {
        val clock = ClockSync()
        val delays = CopyOnWriteArrayList<Long>()
        val anew = CopyOnWriteArrayList<Boolean>()
        val rx = SoundReceiver(
            SoundLink(listOf("127.0.0.1"), port, key, "x"), {}, {}, clock = clock, measured = { report },
            onSync = { d, a -> delays += d; if (a) anew += true }
        ).also { it.start(); cleanup += it::close }
    }

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!ok()) {
            assertTrue("timed out: $what", System.nanoTime() < end)
            Thread.sleep(10)
        }
    }

    @Test fun everyPhoneLearnsTheClockAndTheSharedDelay() {
        val (s, port) = sender { SyncReport(60_000, 500) }
        val a = Phone(port, SyncReport(120_000, 1_000))
        val b = Phone(port, SyncReport(300_000, -4_000))
        until("the slower one sets the delay") { listOf(a, b).all { (it.delays.lastOrNull() ?: 0) in 320_000..350_000 } }
        assertTrue("the same clock: ${a.clock.offsetUs}", a.clock.hasSync && abs(a.clock.offsetUs) < 5_000)
        until("the sharer knows how all stand") { status.last().worstErrorUs == 4_000L && status.last().latencyUs == 300_000L }

        b.report = SyncReport(100_000, 0)
        s.resync()
        until("all measure anew") { a.anew.size == 1 && b.anew.size == 1 }
        until("and the delay follows at once") { listOf(a, b).all { it.delays.last() < 200_000 } }

        s.setSync(false)
        until("off reaches everyone") { listOf(a, b).all { it.delays.last() == 0L } }
        s.setSync(true)
        until("and on again") { listOf(a, b).all { it.delays.last() > 0 } }
    }

    /** What other apps play cannot be held back here, so waiting makes sense only for the sake of another listener. */
    @Test fun aLoneListenerToOtherAppsDoesNotWait() {
        val (_, port) = sender { null }
        val a = Phone(port, SyncReport(120_000, null))
        until("a few packets") { a.delays.size > 4 }
        assertTrue(a.delays.all { it == 0L })
        Phone(port, SyncReport(200_000, null))
        until("now there are two") { a.delays.last() > 0 }
    }

    @Test fun theScreenSaysWhatIsMeasured() {
        fun text(s: SyncStatus, on: Boolean = true, active: Boolean = true) = SoundShareActivity.syncText(s, on, active)
        assertEquals("In sync, 3 ms off", text(SyncStatus(250_000, 3_000, 120_000)))
        assertEquals("Catching up, 40 ms off", text(SyncStatus(250_000, 40_000, 120_000)))
        assertEquals("Measuring\u2026", text(SyncStatus(250_000)))
        assertEquals("About 120 ms behind", text(SyncStatus(0, null, 120_000)))
        assertEquals("Off. About 120 ms behind", text(SyncStatus(0, null, 120_000), on = false))
        assertEquals("Starts when a phone listens", text(SyncStatus(), active = false))
    }
}
