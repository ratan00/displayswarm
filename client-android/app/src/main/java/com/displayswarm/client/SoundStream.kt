package com.displayswarm.client

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Phone-to-phone sound over UDP. The packets are those of the PC's UDP audio
 * ([AudioUdpClient]), sealed with the key from the [SoundLink]:
 * - the listener sends `PROBE || id` every second, which subscribes it and keeps
 *   it subscribed, and `BYE || id` when it leaves;
 * - the sharer answers each probe with a `PROBE` and sends `AUDIO` to everyone
 *   subscribed, each datagram repeating the previous frame, and `BYE` at the end.
 *
 * All listeners share the key, and an AES-GCM nonce must never repeat under one
 * key: the sharer counts up from 0 for the life of the key, and each listener
 * counts up from a random 62-bit number.
 */
internal object SoundPackets {
    const val KIND_BYE: Byte = 3
    private const val ID_LEN = 8

    /** Keeps a datagram inside one Wi-Fi frame; the repeated frame is left out rather than exceed it. */
    const val MAX_PLAIN = 1350
    private const val FRAME_HEADER = 15

    fun withId(kind: Byte, id: Long): ByteArray = ByteBuffer.allocate(1 + ID_LEN).put(kind).putLong(id).array()

    /** The listener id in a probe or bye, or null. */
    fun id(plain: ByteArray): Long? = if (plain.size == 1 + ID_LEN) ByteBuffer.wrap(plain, 1, ID_LEN).long else null

    fun counter(datagram: ByteArray): Long = ByteBuffer.wrap(datagram, 3, 8).long

    /** The inverse of [AudioUdpClient.decodeAudio]; [previous] goes first. */
    fun audio(frame: Wire.Message.Audio, previous: Wire.Message.Audio?): ByteArray {
        val fits = previous != null && 2 + 2 * FRAME_HEADER + previous.data.size + frame.data.size <= MAX_PLAIN
        val frames = if (fits) listOf(previous, frame) else listOf(frame)
        val b = ByteBuffer.allocate(2 + frames.sumOf { FRAME_HEADER + it.data.size })
        b.put(AudioUdpClient.KIND_AUDIO).put(frames.size.toByte())
        for (f in frames) b.putInt(f.seq.toInt()).putLong(f.ptsUs).put(f.channels.toByte()).putShort(f.data.size.toShort()).put(f.data)
        return b.array()
    }
}

/**
 * The sharing phone's end. [sockets] are bound one per local address, so an
 * answer leaves through the network its probe came from.
 */
class SoundSender(
    private val sockets: List<DatagramSocket>,
    key: ByteArray,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onListeners: (Int) -> Unit,
) {
    private class Listener(var socket: DatagramSocket, var address: SocketAddress, var counter: Long, var seenMs: Long, var active: Boolean)

    private val keyBytes = key.copyOf()
    private val sealer = AudioUdpClient.Crypto(keyBytes)
    private var nextCounter = 0L

    /** Everyone who ever subscribed; the last counter of those who left still refuses replays. */
    private val listeners = LinkedHashMap<Long, Listener>()
    private var reported = 0
    private var previous: Wire.Message.Audio? = null

    @Volatile
    private var running = true
    private val threads = sockets.map { s -> Thread({ receive(s) }, "sound-share-rx") }

    fun start() = threads.forEach { it.start() }

    /** Sends one frame to everyone listening; false if nobody is. */
    fun send(frame: Wire.Message.Audio): Boolean {
        val to = active()
        val before = previous
        previous = frame
        if (to.isEmpty()) return false
        val d = seal(SoundPackets.audio(frame, before))
        to.forEach { (s, a) -> transmit(s, a, d) }
        return true
    }

    /** Whether anyone is listening. If not, the last frame is forgotten: whoever comes next must not hear it. */
    fun hasListeners(): Boolean = active().isNotEmpty().also { if (!it) previous = null }

    /** Tells the listeners it is over and closes the sockets. */
    fun close() {
        if (!running) return
        running = false
        val to = active()
        // On its own thread: this is called on the main one, where Android refuses to send.
        Thread({
            repeat(BYE_REPEATS) {
                val d = seal(byteArrayOf(SoundPackets.KIND_BYE))
                to.forEach { (s, a) -> transmit(s, a, d) }
            }
        }, "sound-share-bye").run { start(); join(500) }
        sockets.forEach { it.close() }
        threads.forEach { if (it !== Thread.currentThread()) it.join(500) }
    }

    @Synchronized
    private fun seal(plain: ByteArray) = sealer.seal(AudioUdpClient.DIR_HOST, nextCounter++, plain)

    private fun transmit(s: DatagramSocket, a: SocketAddress, d: ByteArray) = try {
        s.send(DatagramPacket(d, d.size, a))
    } catch (_: Exception) {
        // A network that went away: the listener expires, and probes again when it is back.
    }

    private fun active(): List<Pair<DatagramSocket, SocketAddress>> = synchronized(listeners) {
        val now = nowMs()
        listeners.values.forEach { if (it.active && now - it.seenMs > LISTENER_TIMEOUT_MS) it.active = false }
        report()
        listeners.values.filter { it.active }.map { it.socket to it.address }
    }

    /** Call with [listeners] held. */
    private fun report() {
        val n = listeners.values.count { it.active }
        if (n != reported) {
            reported = n
            onListeners(n)
        }
    }

    private fun receive(s: DatagramSocket) {
        val crypto = AudioUdpClient.Crypto(keyBytes)
        val buf = ByteArray(256)
        val packet = DatagramPacket(buf, buf.size)
        while (running) {
            try {
                packet.setLength(buf.size)
                s.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                if (running) Log.w(TAG, "sound sharing stopped receiving", e)
                return
            }
            val plain = crypto.open(AudioUdpClient.DIR_PHONE, buf, packet.length) ?: continue
            val id = SoundPackets.id(plain) ?: continue
            if (accept(plain[0], id, SoundPackets.counter(buf), s, packet.socketAddress)) {
                transmit(s, packet.socketAddress, seal(byteArrayOf(AudioUdpClient.KIND_PROBE)))
            }
        }
    }

    /** Handles an authentic packet; true if it should be answered. */
    private fun accept(kind: Byte, id: Long, counter: Long, s: DatagramSocket, from: SocketAddress): Boolean = synchronized(listeners) {
        val known = listeners[id]
        // A recorded packet sent again, perhaps from an address that never asked for sound.
        if (known != null && counter <= known.counter) return false
        when (kind) {
            AudioUdpClient.KIND_PROBE -> {
                if (known?.active != true && listeners.values.count { it.active } >= MAX_LISTENERS) return false
                if (known == null) {
                    if (listeners.size >= MAX_KNOWN) return false
                    listeners[id] = Listener(s, from, counter, nowMs(), true)
                } else {
                    known.socket = s
                    known.address = from
                    known.counter = counter
                    known.seenMs = nowMs()
                    known.active = true
                }
                report()
                true
            }
            SoundPackets.KIND_BYE -> {
                known?.counter = counter
                known?.active = false
                report()
                false
            }
            else -> false
        }
    }

    companion object {
        private const val TAG = "SoundSender"
        const val MAX_LISTENERS = 8
        private const val MAX_KNOWN = 256
        const val LISTENER_TIMEOUT_MS = 5_000L
        private const val BYE_REPEATS = 3

        /**
         * One socket per address, all on one port since the code carries a single one;
         * an address where that port is taken is left out. Empty if none could be opened.
         */
        fun open(addresses: List<InetAddress>): List<DatagramSocket> {
            val out = ArrayList<DatagramSocket>()
            for (a in addresses) {
                try {
                    out += DatagramSocket(InetSocketAddress(a, out.firstOrNull()?.localPort ?: 0)).apply {
                        trafficClass = 0xB8 // DSCP EF: ask Wi-Fi for its voice queue
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "cannot share sound on $a", e)
                }
            }
            return out
        }
    }
}

/** The listening phone's end: finds the sharer at one of the link's addresses and keeps asking for its sound. */
class SoundReceiver(
    private val link: SoundLink,
    private val deliver: (Wire.Message.Audio) -> Unit,
    private val onState: (State) -> Unit,
    private val giveUpMs: Long = GIVE_UP_MS,
    private val silentMs: Long = SILENT_MS,
) {
    enum class State { SEARCHING, CONNECTED, ENDED, LOST }

    private val crypto = AudioUdpClient.Crypto(link.key)
    private val id: Long
    private var counter: Long

    init {
        val rng = SecureRandom()
        id = rng.nextLong()
        counter = rng.nextLong() ushr 2
    }

    @Volatile
    private var running = true

    @Volatile
    private var socket: DatagramSocket? = null
    private var state: State? = null
    private var lastHeardMs = nowMs()
    private val thread = Thread({ loop() }, "sound-listen-rx")

    fun start() = thread.start()

    fun close() {
        running = false
        // The loop says goodbye itself when its short receive timeout ends.
        thread.join(2 * POLL_MS + 200)
        socket?.close()
    }

    private fun nowMs() = System.nanoTime() / 1_000_000

    private fun set(s: State) {
        if (s == state) return
        state = s
        onState(s)
    }

    private fun loop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        // Addresses on a network this phone is on come first.
        val hosts = link.hosts.sortedBy { if (LocalNet.addressTowards(it) != null) 0 else 1 }
        var i = 0
        set(State.SEARCHING)
        while (running) {
            if (nowMs() - lastHeardMs > giveUpMs) return set(State.LOST)
            val ended = try {
                talk(hosts[i % hosts.size])
            } catch (e: Exception) {
                Log.w(TAG, "listening to ${hosts[i % hosts.size]}: $e")
                Thread.sleep(POLL_MS)
                false
            }
            if (ended) return set(State.ENDED)
            if (running) set(State.SEARCHING)
            i++
        }
    }

    /** Listens to one address until it goes silent (false) or the sharer stops (true). */
    private fun talk(host: String): Boolean {
        val target = InetSocketAddress(InetAddress.getByName(host), link.port)
        DatagramSocket(InetSocketAddress(LocalNet.addressTowards(host), 0)).use { s ->
            socket = s
            s.soTimeout = POLL_MS.toInt()
            s.receiveBufferSize = 256 * 1024
            s.trafficClass = 0xB8
            val buf = ByteArray(2048)
            val packet = DatagramPacket(buf, buf.size)
            var heardMs = nowMs()
            var heard = false
            var probedMs = Long.MIN_VALUE / 2
            fun tell(kind: Byte) {
                val d = crypto.seal(AudioUdpClient.DIR_PHONE, counter++, SoundPackets.withId(kind, id))
                s.send(DatagramPacket(d, d.size, target))
            }
            while (running) {
                val now = nowMs()
                if (now - heardMs > if (heard) silentMs else TRY_MS) return false
                if (now - probedMs >= if (heard) PROBE_MS else POLL_MS) {
                    probedMs = now
                    tell(AudioUdpClient.KIND_PROBE)
                }
                try {
                    packet.setLength(buf.size)
                    s.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val plain = crypto.open(AudioUdpClient.DIR_HOST, buf, packet.length) ?: continue
                if (plain.isEmpty()) continue
                if (plain[0] == SoundPackets.KIND_BYE) return true
                heard = true
                heardMs = nowMs()
                lastHeardMs = heardMs
                set(State.CONNECTED)
                AudioUdpClient.decodeAudio(plain)?.forEach(deliver)
            }
            tell(SoundPackets.KIND_BYE)
        }
        return false
    }

    companion object {
        private const val TAG = "SoundReceiver"
        private const val POLL_MS = 250L
        private const val PROBE_MS = 1_000L
        /** How long to try one address before the next. */
        private const val TRY_MS = 1_500L
        private const val SILENT_MS = 5_000L
        private const val GIVE_UP_MS = 60_000L
    }
}
