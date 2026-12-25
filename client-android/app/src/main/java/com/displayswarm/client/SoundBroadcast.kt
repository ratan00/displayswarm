package com.displayswarm.client

import android.os.Build
import java.security.SecureRandom

/** Why sound cannot be shared, in words for the user. */
class SoundShareException(message: String) : Exception(message)

/** The sending half every kind of sharing has in common: the code, the encoder and the listeners. */
class SoundBroadcast(own: () -> SyncReport? = { null }, onSync: (SyncStatus) -> Unit = {}, onListeners: (Int) -> Unit) {
    val link: SoundLink
    private val sender: SoundSender
    private var encoder = 0L
    private var seq = 0L
    private val packet = ByteArray(1300)

    init {
        if (!OpusNative.available) throw SoundShareException("This phone cannot encode sound for sharing.")
        val sockets = SoundSender.open(LocalNet.reachable())
        if (sockets.isEmpty()) {
            throw SoundShareException("Connect both phones to the same Wi-Fi, or turn on this phone's hotspot and connect the other one to it.")
        }
        val key = ByteArray(SoundLink.KEY_LEN).also { SecureRandom().nextBytes(it) }
        link = SoundLink(sockets.map { it.localAddress.hostAddress!! }, sockets.first().localPort, key, Build.MODEL ?: "Android")
        sender = SoundSender(sockets, key, own = own, onSync = onSync, onListeners = onListeners)
    }

    fun start() = sender.start()

    fun setSync(on: Boolean) = sender.setSync(on)

    fun resync() = sender.resync()

    /** Sends [FRAME] stereo samples stamped [ptsUs] on [PhoneClock]; does nothing while nobody listens. Always from the same thread. */
    fun send(pcm: ShortArray, ptsUs: Long = PhoneClock.nowUs()) {
        if (!sender.hasListeners()) return
        if (encoder == 0L) encoder = OpusNative.encoderCreate(CHANNELS, BITRATE, voice = false)
        check(encoder != 0L) { "no Opus encoder" }
        val n = OpusNative.encode(encoder, pcm, FRAME, packet)
        if (n > 0) sender.send(Wire.Message.Audio(Wire.MSG_AUDIO_FRAME, seq++, ptsUs, CHANNELS, packet.copyOf(n)))
    }

    /** Call once the thread that calls [send] is gone. */
    fun close() {
        sender.close()
        if (encoder != 0L) OpusNative.encoderDestroy(encoder)
        encoder = 0L
    }

    companion object {
        const val CHANNELS = 2
        private const val BITRATE = 128_000

        /** 20 ms: half the packets of the PC stream's 10 ms, kinder to a phone's Wi-Fi. */
        const val FRAME = AudioPlayer.SAMPLE_RATE / 50
        const val FRAME_NS = 20_000_000L
    }
}
