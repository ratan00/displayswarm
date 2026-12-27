package com.displayswarm.client

import android.util.Log
import kotlinx.coroutines.*
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class NetworkClient(
    private val host: String,
    private val port: Int,
    private val hello: Wire.Hello,
    private val onFrameReceived: (frameType: Int, payload: ByteArray, timestampUs: Long) -> Unit,
    private val onStatusChanged: (status: String) -> Unit,
    private val onMetricsUpdated: (SessionMetrics) -> Unit,
    /** Called with the live [ControlSession] when a connection is established, and null when it ends. */
    private val onSessionChanged: (ControlSession?) -> Unit = {},
    /** The effective device role changed (HelloAck or SetRole). */
    private val onRoleChanged: (RoleState) -> Unit = {},
    /** The PC's Identify button: show this name for a moment. */
    private val onIdentify: (name: String) -> Unit = {},
    /**
     * TLS with certificate pinning and pairing (the default for every network
     * connection). Null is plain TCP, for development against a host started
     * with `DISPLAYSWARM_INSECURE_TCP=1`.
     */
    private val security: NetSecurity? = null
) {
    companion object {
        private const val TAG = "DisplaySwarmNetwork"
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val READ_TIMEOUT_MS = 10000
    }

    /** The connection from its first moment, so that [stop] can end a connect or TLS handshake too. */
    @Volatile
    private var tcp: Socket? = null
    /** [tcp], or TLS over it once that is up. */
    @Volatile
    private var socket: Socket? = null
    private val sendQueue = SendQueue()
    private val isRunning = AtomicBoolean(false)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var session: ControlSession? = null

    /** Whether trying again by itself can help: false once the user, the PC or a refusal ended it. */
    @Volatile
    var retryable = true
        private set

    /** Final status text, set by whatever ended the connection first. */
    @Volatile
    private var endStatus: String? = null

    @Volatile
    private var byePacket: ByteArray? = null

    @Volatile
    private var byeSent: CompletableDeferred<Unit>? = null

    fun start() {
        if (isRunning.getAndSet(true)) return

        var sessionJob: Job? = null
        scope.launch {
            try {
                report("Connecting to $host:$port...")
                val sock = Socket()
                tcp = sock
                if (!isRunning.get()) throw IOException("stopped") // stop() may have missed it
                sock.tcpNoDelay = true // Disable Nagle's algorithm for minimal latency
                sock.sendBufferSize = 64 * 1024
                sock.receiveBufferSize = 1024 * 1024 // 1MB buffer for video frames
                sock.soTimeout = READ_TIMEOUT_MS
                LocalNet.addressTowards(host)?.let { local ->
                    // A phone acting as the hotspot routes its own apps out over mobile
                    // data, so a connect to a client on the hotspot subnet fails with
                    // EINVAL. Binding to our address on that subnet picks the right route.
                    Log.i(TAG, "Binding to $local for $host")
                    sock.bind(InetSocketAddress(local, 0))
                }
                sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)

                var stream: Socket = sock
                var hostFingerprint: ByteArray? = null
                if (security != null) {
                    report("Securing the connection...")
                    // The read timeout covers the handshake and each pairing answer.
                    val (ssl, fp) = PinnedTls.wrap(sock, host, port, security.pinnedFingerprint)
                    stream = ssl
                    ssl.soTimeout = READ_TIMEOUT_MS // some TLS sockets keep a timeout of their own
                    hostFingerprint = fp
                }
                socket = stream
                val out = BufferedOutputStream(stream.getOutputStream(), 16 * 1024)
                val reader = Wire.FrameReader(BufferedInputStream(stream.getInputStream(), 1024 * 1024))

                if (security != null && hostFingerprint != null) {
                    report("Pairing...")
                    try {
                        Pairing.perform(reader, { out.write(it); out.flush() }, security, hostFingerprint)
                    } catch (e: SocketTimeoutException) {
                        throw IOException("the PC stopped answering while pairing")
                    }
                }
                // The handshake has its own resend/give-up timing; no read timeout from here.
                sock.soTimeout = 0
                stream.soTimeout = 0
                val ack = Handshake.perform(reader, hello, { out.write(it); out.flush() }, {
                    try { stream.shutdownInput() } catch (_: Exception) {} // not supported on TLS sockets
                    stream.close()
                })
                Log.i(
                    TAG,
                    "HelloAck received: ${ack.width}x${ack.height} @ ${ack.fps} fps host=${ack.hostName}"
                )

                // No read timeout while streaming; the session's liveness
                // watchdog ends the connection if the host goes silent.

                // Session logic (clock sync, latency, liveness, keyframe requests).
                // Its sends share the input worker so nothing interleaves mid-packet.
                val sess = ControlSession(
                    sendPacket = ::queueInput,
                    onStatus = onStatusChanged,
                    onMetrics = onMetricsUpdated,
                    onEnded = { status -> endSession(status) },
                    onRole = onRoleChanged,
                    onIdentify = onIdentify,
                    udpLink = sock.inetAddress?.let { sock.localAddress to it }
                )
                session = sess
                onSessionChanged(sess)
                sess.onHandshakeComplete(Handshake.streamInfo(ack), ack.role, ack.features)

                // Start input sender worker and the session's senders/watchdog
                launch { sendWorker(out) }
                sessionJob = sess.start(this)

                // Receive loop: every message goes to the session; video also to the app.
                while (isActive && isRunning.get()) {
                    val msg = reader.next()
                    sess.onMessage(msg)
                    if (msg is Wire.Message.VideoFrame) {
                        onFrameReceived(msg.frameType, msg.data, msg.captureUs)
                    }
                }
            } catch (e: PairingException) {
                Log.w(TAG, "Pairing failed: ${e.message}")
                retryable = false
                endStatus = endStatus ?: e.message
            } catch (e: javax.net.ssl.SSLException) {
                Log.w(TAG, "TLS failed: ${e.message}")
                if (generateSequence<Throwable>(e) { it.cause }.any { it is java.security.cert.CertificateException }) retryable = false
                endStatus = endStatus ?: "Secure connection failed: ${e.cause?.message ?: e.message}"
            } catch (e: Wire.HandshakeException) {
                Log.w(TAG, "Handshake failed: ${e.message}")
                if (e.message != Handshake.NO_ANSWER) retryable = false
                endStatus = endStatus ?: e.message
            } catch (e: ProtocolException) {
                Log.w(TAG, "Protocol error: ${e.message}")
                endStatus = endStatus ?: "Disconnected (protocol error: ${e.message})"
            } catch (e: java.net.NoRouteToHostException) {
                if (isRunning.get()) {
                    Log.e(TAG, "No route to $host: ${e.message}")
                    // Typical after this device rejoined a phone hotspot: the hotspot
                    // still holds stale state for the host's Wi-Fi session.
                    endStatus = endStatus ?: "Can't reach $host (no route). Reconnect the computer's Wi-Fi, or use USB"
                }
            } catch (e: Exception) {
                if (isRunning.get()) {
                    Log.e(TAG, "Connection error: ${e.message}")
                    endStatus = endStatus ?: "Disconnected (${e.message ?: "connection lost"})"
                }
            } finally {
                sessionJob?.cancel()
                finish()
                cleanupSocket() // finish() did nothing if stop() came first
            }
        }
    }

    /** Progress of a connection still wanted; [finish] reports the end. */
    private fun report(status: String) {
        if (isRunning.get()) onStatusChanged(status)
    }

    fun queueInput(packet: ByteArray) {
        if (!isRunning.get()) return
        sendQueue.offer(packet)
    }

    private suspend fun sendWorker(out: OutputStream) = withContext(Dispatchers.IO) {
        try {
            while (true) {
                val packet = sendQueue.next() ?: break
                if (!isActive || !isRunning.get()) break
                out.write(packet)
                out.flush()
                if (packet === byePacket) byeSent?.complete(Unit)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Input sender stopped: ${e.message}")
        }
    }

    private fun cleanupSocket() {
        try {
            socket?.close()
        } catch (_: Exception) {}
        socket = null
        try {
            tcp?.close()
        } catch (_: Exception) {}
        tcp = null
    }

    /** Ends the session with [status] as the final text (host BYE or a silent link). */
    private fun endSession(status: String) {
        endStatus = endStatus ?: status
        if (session?.dismissed == true) retryable = false
        cleanupSocket() // unblocks the receive loop, whose cleanup reports the status
    }

    /** Tears everything down and reports the final status exactly once. */
    private fun finish() {
        if (!isRunning.getAndSet(false)) return
        session?.close()
        session = null
        onSessionChanged(null)
        cleanupSocket()
        sendQueue.close()
        scope.cancel()
        onStatusChanged(endStatus ?: "Disconnected")
        endStatus = null
    }

    fun stop() {
        retryable = false
        finish()
    }

    /**
     * Stops after telling the host: BYE(NORMAL) goes out through the send worker
     * (so it cannot land mid-packet), then the socket is closed once it has been
     * written, or after a short timeout if the link is already stuck.
     */
    fun stopGracefully() {
        retryable = false
        val sess = session
        if (!isRunning.get() || sess == null) {
            finish()
            return
        }
        val bye = sess.byePacket()
        byePacket = bye
        byeSent = CompletableDeferred()
        endStatus = endStatus ?: "Disconnected (closed by user)"
        val sent = byeSent
        queueInput(bye)
        // `scope` is cancelled by finish(), so wait on a separate scope.
        CoroutineScope(Dispatchers.IO).launch {
            withTimeoutOrNull(500) { sent?.await() }
            finish()
        }
    }
}
