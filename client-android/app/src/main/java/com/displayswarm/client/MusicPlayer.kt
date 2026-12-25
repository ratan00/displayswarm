package com.displayswarm.client

import android.content.Context
import android.os.Process
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** What the player is doing, for the screen. */
data class NowPlaying(
    val track: Track,
    val playing: Boolean = false,
    val loading: Boolean = true,
    /** Silent on this phone; the listeners still hear it. */
    val muted: Boolean = false,
    val error: String? = null
)

/**
 * Plays [Track]s with Media3 and hands a copy of the decoded sound to [send], in
 * even 20 ms pieces of 48 kHz stereo. The sound is the app's own, so unlike
 * capturing other apps this needs no permission. Main thread only, except [send].
 */
@OptIn(UnstableApi::class)
class MusicPlayer(
    context: Context,
    private val send: (ShortArray) -> Unit,
    private val onChange: (NowPlaying) -> Unit
) {
    private val fifo = PcmFifo(AudioPlayer.SAMPLE_RATE * 2)
    /** Set before the player jumps: what is queued then belongs to the old place. */
    private val jumped = AtomicBoolean()
    private var tracks: List<Track> = emptyList()
    private var now: NowPlaying? = null

    @Volatile
    private var running = true

    @Volatile
    private var playing = false

    private val renderers = object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink {
            return DefaultAudioSink.Builder(context).setEnableFloatOutput(false)
                .setAudioProcessors(tapInto(fifo, jumped)).build()
        }
    }

    private val player = ExoPlayer.Builder(context, renderers)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true
        )
        .setHandleAudioBecomingNoisy(true)
        .build()

    private val thread = Thread({ pump() }, "music-share").also { it.start() }

    init {
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) = report()
        })
    }

    fun play(list: List<Track>, index: Int) {
        tracks = list
        jumped.set(true)
        player.setMediaItems(list.map { MediaItem.fromUri(it.uri) }, index, C.TIME_UNSET)
        player.prepare()
        player.play()
        report()
    }

    fun toggle() {
        if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) jumped.set(true)
        // After an error the player is idle and starts over from the same track.
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition(0)
        if (player.playWhenReady && player.playerError == null) player.pause() else player.play()
    }

    fun skip(by: Int) {
        if (if (by > 0) !player.hasNextMediaItem() else !player.hasPreviousMediaItem()) return
        jumped.set(true)
        if (by > 0) player.seekToNextMediaItem() else player.seekToPreviousMediaItem()
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    fun setMuted(on: Boolean) {
        // Applied by the output, after the copy for the listeners was taken.
        player.volume = if (on) 0f else 1f
        report()
    }

    private fun report() {
        playing = player.isPlaying
        val track = tracks.getOrNull(player.currentMediaItemIndex) ?: return
        val error = player.playerError
        val next = NowPlaying(
            track,
            playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED && error == null,
            loading = player.playbackState == Player.STATE_BUFFERING,
            muted = player.volume == 0f,
            error = error?.let { describe(it) }
        )
        if (next != now) {
            now = next
            onChange(next)
        }
    }

    private fun describe(e: PlaybackException): String {
        Log.w(TAG, "playback failed: ${e.errorCodeName}", e)
        return when (e.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "No connection to the music. Check this phone's internet."
            else -> "This one could not be played. Try another."
        }
    }

    /** Moves the sound from the queue to the listeners at the speed it is heard here. */
    private fun pump() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val pcm = ShortArray(SoundBroadcast.FRAME * SoundBroadcast.CHANNELS)
        var due = System.nanoTime()
        try {
            while (running) {
                due += SoundBroadcast.FRAME_NS
                val wait = due - System.nanoTime()
                if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                // Held up for long (the phone was busy): go on from now instead of rushing to catch up.
                else if (wait < -MAX_LAG_NS) due = System.nanoTime()
                if (playing && fifo.take(pcm)) send(pcm)
            }
        } catch (_: InterruptedException) {
            // closed
        } catch (e: Exception) {
            if (running) Log.w(TAG, "sharing the music stopped", e)
        }
    }

    fun close() {
        running = false
        thread.interrupt()
        thread.join(1_000)
        player.release()
    }

    companion object {
        private const val TAG = "MusicPlayer"
        /** Songs are often 44.1 kHz and Opus wants 48. The sink converts to 16 bit before these run. */
        internal fun tapInto(fifo: PcmFifo, jumped: AtomicBoolean): Array<AudioProcessor> = arrayOf(
            SonicAudioProcessor().apply { setOutputSampleRateHz(AudioPlayer.SAMPLE_RATE) },
            TeeAudioProcessor(object : TeeAudioProcessor.AudioBufferSink {
                @Volatile
                private var channels = SoundBroadcast.CHANNELS

                // Also called when a song runs out, where the queue holds the end still to be heard.
                override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
                    channels = channelCount
                    if (jumped.getAndSet(false)) fifo.clear()
                }

                override fun handleBuffer(buffer: ByteBuffer) = fifo.put(buffer, channels)
            })
        )

        private const val MAX_LAG_NS = 200_000_000L
    }
}
