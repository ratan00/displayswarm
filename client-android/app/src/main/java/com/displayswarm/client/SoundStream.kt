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
 * - the listener sends `PROBE || id || t1 || latency || error` every second, which
 *   subscribes it, keeps it subscribed and reports what it measured of itself
 *   ([SyncReport]), and `BYE || id` when it leaves;
 * - the sharer answers each probe with `SYNC || t1 || t2 || t3 || delay || round`,
 *   from which the listener learns the sharer's clock ([ClockSync]), and sends the
 *   same without times to everyone twice a second, so that a new delay reaches all
 *   at once. A new `round` asks everyone to measure anew;
 * - the sharer sends `AUDIO` to everyone
 *   subscribed, each datagram repeating the previous frame, and `BYE` at the end.
 *
 * All listeners share the key, and an AES-GCM nonce must never repeat under one
 * key: the sharer counts up from 0 for the life of the key, and each listener
 * counts up from a random 62-bit number.
 */
internal object SoundPackets {
    const val KIND_BYE: Byte = 3
    const val KIND_SYNC: Byte = 4
    private const val ID_LEN = 8

    /** Keeps a datagram inside one Wi-Fi frame; the repeated frame is left out rather than exceed it. */
    const val MAX_PLAIN = 1350
    private const val FRAME_HEADER = 15

    fun withId(kind: Byte, id: Long): ByteArray = ByteBuffer.allocate(1 + ID_LEN).put(kind).putLong(id).array()

    private const val PROBE_LEN = 1 + ID_LEN + 8 + 4 + 4
    private const val SYNC_LEN = 1 + 3 * 8 + 4 + 1
    private const val UNKNOWN = Int.MIN_VALUE

    /** The listener id in a probe or bye, or null. */
    fun id(plain: ByteArray): Long? = if (plain.size == 1 + ID_LEN || plain.size == PROBE_LEN) ByteBuffer.wrap(plain, 1, ID_LEN).long else null

    private fun us(v: Long?) = v?.coerceIn(-10_000_000L, 10_000_000L)?.toInt() ?: UNKNOWN
    private fun us(v: Int) = if (v == UNKNOWN) null else v.toLong()

    class Probe(val sentUs: Long, val report: SyncReport)

    fun probe(id: Long, sentUs: Long, r: SyncReport): ByteArray =
        ByteBuffer.allocate(PROBE_LEN).put(AudioUdpClient.KIND_PROBE).putLong(id).putLong(sentUs).putInt(us(r.latencyUs)).putInt(us(r.errorUs)).array()

    fun probe(plain: ByteArray): Probe? {
        if (plain.size != PROBE_LEN || plain[0] != AudioUdpClient.KIND_PROBE) return null
        val b = ByteBuffer.wrap(plain, 1 + ID_LEN, 16)
        return Probe(b.long, SyncReport(us(b.int)?.coerceAtLeast(0), us(b.int)))
    }

    /** [t1] is 0 in the ones that answer no probe. */
    class Sync(val t1: Long, val t2: Long, val t3: Long, val delayUs: Long, val round: Byte)

    fun sync(s: Sync): ByteArray =
        ByteBuffer.allocate(SYNC_LEN).put(KIND_SYNC).putLong(s.t1).putLong(s.t2).putLong(s.t3).putInt(s.delayUs.toInt()).put(s.round).array()

    fun sync(plain: ByteArray): Sync? {
        if (plain.size != SYNC_LEN || plain[0] != KIND_SYNC) return null
        val b = ByteBuffer.wrap(plain, 1, SYNC_LEN - 1)
        return Sync(b.long, b.long, b.long, b.int.toLong().coerceIn(0, SyncGroup.MAX_US), b.get())
    }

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
    /** What this phone measured of its own sound, or null if it plays outside our control (other apps). */
    private val own: () -> SyncReport? = { null },
    private val onSync: (SyncStatus) -> Unit = {},
    private val onListeners: (Int) -> Unit,
) {
    private class Listener(var socket: DatagramSocket, var address: SocketAddress, var counter: Long, var seenMs: Long, var active: Boolean, var report: SyncReport? = null)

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

    private val group = SyncGroup()

    @Volatile
    private var syncOn = true

    @Volatile
    private var delayUs = 0L

    @Volatile
    private var round: Byte = 0
    private val syncThread = Thread({ keepInStep() }, "sound-sync")

    fun start() {
        threads.forEach { it.start() }
        syncThread.start()
    }

    /** Off: every phone plays as soon as it can. They hear of it with the next packet, within half a second. */
    fun setSync(on: Boolean) {
        syncOn = on
    }

    /** Has every phone measure anew, and sets the delay from that. */
    fun resync() {
        synchronized(listeners) {
            group.remeasure()
            listeners.values.forEach { it.report = null }
            round++
        }
    }

    private fun keepInStep() {
        try {
            while (running) {
                tick()
                Thread.sleep(SYNC_MS)
            }
        } catch (_: InterruptedException) {
            // closed
        }
    }

    /** Works out the delay from the newest reports and tells everyone. */
    private fun tick() {
        val to = active()
        val mine = own()
        val status = synchronized(listeners) {
            val reports = listeners.values.filter { it.active }.map { it.report }
            val all = if (mine == null) reports else reports + mine
            // Of other apps' sound this phone's own part cannot be held back, so a lone listener had better hurry.
            delayUs = if (!syncOn || to.isEmpty() || (mine == null && to.size < 2)) 0L
            else group.update(all.mapNotNull { it?.latencyUs }, nowMs(), complete = all.all { it?.latencyUs != null })
            SyncStatus(
                delayUs,
                // One that has sync turned off for itself reports no error, and is not counted.
                if (delayUs == 0L) null else all.mapNotNull { r -> r?.errorUs?.let { kotlin.math.abs(it) } }.maxOrNull(),
                reports.mapNotNull { it?.latencyUs }.maxOrNull()
            )
        }
        if (to.isNotEmpty() && running) {
            val d = seal(SoundPackets.sync(SoundPackets.Sync(0, 0, 0, delayUs, round)))
            to.forEach { (s, a) -> transmit(s, a, d) }
        }
        onSync(status)
    }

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
        syncThread.interrupt()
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
            val arrivedUs = PhoneClock.nowUs()
            val plain = crypto.open(AudioUdpClient.DIR_PHONE, buf, packet.length) ?: continue
            val id = SoundPackets.id(plain) ?: continue
            val probe = SoundPackets.probe(plain)
            if (accept(plain[0], id, SoundPackets.counter(buf), s, packet.socketAddress, probe?.report)) {
                val answer = SoundPackets.Sync(probe?.sentUs ?: 0, arrivedUs, PhoneClock.nowUs(), delayUs, round)
                transmit(s, packet.socketAddress, seal(SoundPackets.sync(answer)))
            }
        }
    }

    /** Handles an authentic packet; true if it should be answered. */
    private fun accept(kind: Byte, id: Long, counter: Long, s: DatagramSocket, from: SocketAddress, report: SyncReport?): Boolean = synchronized(listeners) {
        val known = listeners[id]
        // A recorded packet sent again, perhaps from an address that never asked for sound.
        if (known != null && counter <= known.counter) return false
        when (kind) {
            AudioUdpClient.KIND_PROBE -> {
                if (known?.active != true && listeners.values.count { it.active } >= MAX_LISTENERS) return false
                if (known == null) {
                    if (listeners.size >= MAX_KNOWN) return false
                    listeners[id] = Listener(s, from, counter, nowMs(), true, report)
                } else {
                    known.socket = s
                    known.address = from
                    known.counter = counter
                    known.seenMs = nowMs()
                    known.active = true
                    known.report = report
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
        private const val SYNC_MS = 500L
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
    /** The sharer's clock, kept up to date here. */
    private val clock: ClockSync = ClockSync(),
    /** What this phone measured of itself, for the sharer. */
    private val measured: () -> SyncReport = { SyncReport(null, null) },
    /** Called with the delay to play with, and with true when everything is to be measured anew. */
    private val onSync: (Long, Boolean) -> Unit = { _, _ -> },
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

    /** Probes still to send in quick succession, for a good first look at the clock. */
    @Volatile
    private var hurry = QUICK_PROBES
    private var round: Byte? = null
    private var syncCounter = -1L

    /** Measures the sharer's clock anew. */
    fun resync() {
        clock.restart()
        hurry = QUICK_PROBES
    }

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
            fun tell(plain: ByteArray) {
                val d = crypto.seal(AudioUdpClient.DIR_PHONE, counter++, plain)
                s.send(DatagramPacket(d, d.size, target))
            }
            while (running) {
                val now = nowMs()
                if (now - heardMs > if (heard) silentMs else TRY_MS) return false
                if (now - probedMs >= if (heard && hurry <= 0) PROBE_MS else POLL_MS) {
                    probedMs = now
                    if (heard) hurry--
                    tell(SoundPackets.probe(id, PhoneClock.nowUs(), measured()))
                }
                try {
                    packet.setLength(buf.size)
                    s.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val arrivedUs = PhoneClock.nowUs()
                val plain = crypto.open(AudioUdpClient.DIR_HOST, buf, packet.length) ?: continue
                if (plain.isEmpty()) continue
                if (plain[0] == SoundPackets.KIND_BYE) return true
                heard = true
                heardMs = nowMs()
                lastHeardMs = heardMs
                set(State.CONNECTED)
                SoundPackets.sync(plain)?.let { sync(it, SoundPackets.counter(buf), arrivedUs) }
                AudioUdpClient.decodeAudio(plain)?.forEach(deliver)
            }
            tell(SoundPackets.withId(SoundPackets.KIND_BYE, id))
        }
        return false
    }

    private fun sync(s: SoundPackets.Sync, counter: Long, arrivedUs: Long) {
        // An older one, late or recorded and sent again, would bring back an old delay.
        if (counter <= syncCounter) return
        syncCounter = counter
        if (s.t1 != 0L) clock.addSample(s.t1, s.t2, s.t3, arrivedUs)
        val anew = round != null && round != s.round
        round = s.round
        if (anew) resync()
        onSync(s.delayUs, anew)
    }

    companion object {
        private const val TAG = "SoundReceiver"
        private const val POLL_MS = 250L
        private const val PROBE_MS = 1_000L
        private const val QUICK_PROBES = 6
        /** How long to try one address before the next. */
        private const val TRY_MS = 1_500L
        private const val SILENT_MS = 5_000L
        private const val GIVE_UP_MS = 60_000L
    }
}
