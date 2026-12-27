package com.displayswarm.client

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phone-to-phone sound: the link, the packets, and both ends talking over loopback. */
class SoundShareTest {
    private val key = ByteArray(32) { it.toByte() }
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val cleanup = ArrayList<() -> Unit>()

    @After fun close() = cleanup.asReversed().forEach { it() }

    private fun frame(seq: Long, size: Int = 3) = Wire.Message.Audio(Wire.MSG_AUDIO_FRAME, seq, seq * 20_000, 2, ByteArray(size) { seq.toByte() })

    private fun until(what: String, timeoutMs: Long = 4_000, ok: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!ok()) {
            assertTrue("timed out: $what", System.nanoTime() < end)
            Thread.sleep(10)
        }
    }

    private class Ear(link: SoundLink, giveUpMs: Long = 60_000, silentMs: Long = 5_000) {
        val got = CopyOnWriteArrayList<Wire.Message.Audio>()
        val states = CopyOnWriteArrayList<SoundReceiver.State>()
        val rx = SoundReceiver(link, { got += it }, { states += it }, giveUpMs, silentMs)
    }

    private fun sender(counts: MutableList<Int> = CopyOnWriteArrayList(), nowMs: () -> Long = { System.nanoTime() / 1_000_000 }): Pair<SoundSender, Int> {
        val sockets = SoundSender.open(listOf(loopback))
        val port = sockets.single().localPort
        val s = SoundSender(sockets, key, nowMs) { counts += it }
        s.start()
        cleanup += s::close
        return s to port
    }

    private fun ear(port: Int, k: ByteArray = key, hosts: List<String> = listOf("127.0.0.1"), giveUpMs: Long = 60_000) =
        Ear(SoundLink(hosts, port, k, "x"), giveUpMs).also { it.rx.start(); cleanup += it.rx::close }

    @Test fun linkRoundTrips() {
        val l = SoundLink.parse(SoundLink(listOf("192.168.1.5", "192.168.43.1"), 4567, key, "Ana's phone & co").toUri())!!
        assertEquals(listOf("192.168.1.5", "192.168.43.1"), l.hosts)
        assertEquals(4567, l.port)
        assertArrayEquals(key, l.key)
        assertEquals("Ana's phone & co", l.name)
    }

    @Test fun badLinksAreRefused() {
        val hex = Pairing.toHex(key)
        assertNotNull(SoundLink.parse("displayswarm://listen?h=10.0.0.2&p=1&k=$hex"))
        for (bad in listOf(
            "", "https://example.com", "displayswarm://pair?h=10.0.0.2&p=1&fp=$hex&s=00",
            "displayswarm://listen?h=evil.example&p=1&k=$hex",
            "displayswarm://listen?h=10.0.0.999&p=1&k=$hex",
            "displayswarm://listen?h=10.0.0.2&p=0&k=$hex",
            "displayswarm://listen?h=10.0.0.2&p=1&k=abcd",
            "displayswarm://listen?h=10.0.0.2&p=1&k=$hex&n=%zz",
            "displayswarm://listen?p=1&k=$hex",
        )) assertNull(bad, SoundLink.parse(bad))
        assertNull("a PC must not be paired from a sound code", QrPairing.parse(SoundLink(listOf("10.0.0.2"), 1, key, "x").toUri()))
    }

    @Test fun audioPacketsRepeatThePreviousFrameWhileTheyFit() {
        val both = AudioUdpClient.decodeAudio(SoundPackets.audio(frame(8), frame(7)))!!
        assertEquals(listOf(7L, 8L), both.map { it.seq })
        assertEquals(160_000L, both[1].ptsUs)
        assertArrayEquals(frame(8).data, both[1].data)
        val big = SoundPackets.audio(frame(8, 900), frame(7, 900))
        assertEquals(listOf(8L), AudioUdpClient.decodeAudio(big)!!.map { it.seq })
        assertTrue(big.size <= SoundPackets.MAX_PLAIN)
    }

    @Test fun soundReachesEveryListenerAndLeavingIsNoticed() {
        val counts = CopyOnWriteArrayList<Int>()
        val (s, port) = sender(counts)
        assertFalse("nobody listens yet", s.send(frame(0)))
        val a = ear(port)
        val b = ear(port)
        until("both subscribe") { counts.lastOrNull() == 2 }
        for (i in 1L..20L) { assertTrue(s.send(frame(i))); Thread.sleep(2) }
        for (e in listOf(a, b)) {
            until("all frames") { e.got.map { it.seq }.toSet().containsAll((1L..20L).toList()) }
            assertEquals(SoundReceiver.State.CONNECTED, e.states.last())
        }
        a.rx.close()
        until("one left") { counts.lastOrNull() == 1 }
        s.close()
        until("told it is over") { b.states.lastOrNull() == SoundReceiver.State.ENDED }
    }

    @Test fun theNextAddressIsTriedWhenOneDoesNotAnswer() {
        val (_, port) = sender()
        val e = ear(port, hosts = listOf("127.0.0.2", "127.0.0.1"))
        until("connected") { e.states.lastOrNull() == SoundReceiver.State.CONNECTED }
    }

    @Test fun aWrongKeyGetsNothing() {
        val counts = CopyOnWriteArrayList<Int>()
        val (s, port) = sender(counts)
        val e = ear(port, k = ByteArray(32) { 9 }, giveUpMs = 500)
        until("gives up") { e.states.lastOrNull() == SoundReceiver.State.LOST }
        assertFalse(s.hasListeners())
        assertTrue(counts.isEmpty() && e.got.isEmpty())
    }

    /** A recorded probe must not subscribe whoever sends it again, nor bring back a listener that left. */
    @Test fun replayedProbesAreIgnored() {
        val now = java.util.concurrent.atomic.AtomicLong()
        val (s, port) = sender(nowMs = now::get)
        val crypto = AudioUdpClient.Crypto(key)
        val probe = crypto.seal(AudioUdpClient.DIR_PHONE, 5, SoundPackets.withId(AudioUdpClient.KIND_PROBE, 77))
        fun DatagramSocket.askAndListen(d: ByteArray): Boolean {
            soTimeout = 300
            send(DatagramPacket(d, d.size, InetSocketAddress(loopback, port)))
            return try { receive(DatagramPacket(ByteArray(256), 256)); true } catch (_: java.net.SocketTimeoutException) { false }
        }
        DatagramSocket(0, loopback).use { real ->
            DatagramSocket(0, loopback).use { thief ->
                assertTrue(real.askAndListen(probe))
                assertFalse(thief.askAndListen(probe))
                now.set(SoundSender.LISTENER_TIMEOUT_MS + 1)
                assertFalse("expired", s.hasListeners())
                assertFalse(thief.askAndListen(probe))
                assertFalse(s.hasListeners())
                val next = crypto.seal(AudioUdpClient.DIR_PHONE, 6, SoundPackets.withId(AudioUdpClient.KIND_PROBE, 77))
                assertTrue("the real one may come back", real.askAndListen(next))
                until("listening again") { s.hasListeners() }
            }
        }
    }

    @Test fun subnetsAndInterfaces() {
        fun ip(s: String) = InetAddress.getByName(s).address
        assertTrue(LocalNet.sameSubnet(ip("192.168.43.1"), ip("192.168.43.77"), 24))
        assertFalse(LocalNet.sameSubnet(ip("192.168.43.1"), ip("192.168.44.1"), 24))
        assertTrue(LocalNet.sameSubnet(ip("10.1.2.3"), ip("10.1.3.3"), 23))
        assertTrue(LocalNet.isLocalInterface("wlan0") && LocalNet.isLocalInterface("ap0"))
        assertFalse(LocalNet.isLocalInterface("rmnet_data0") || LocalNet.isLocalInterface("tun0"))
    }
}
