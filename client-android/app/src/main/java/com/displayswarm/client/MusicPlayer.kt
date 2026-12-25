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

enum class Repeat { OFF, ALL, ONE }

/** What the player is doing, for the screen. */
data class NowPlaying(
    val track: Track,
    val playing: Boolean = false,
    val loading: Boolean = true,
    /** Silent on this phone; the listeners still hear it. */
    val muted: Boolean = false,
    val error: String? = null,
    /** Everything in playing order, [track] being the one at [index]. */
    val queue: List<Track> = listOf(track),
    val index: Int = 0,
    /** 0 if unknown or endless. */
    val durationMs: Long = 0,
    val hasNext: Boolean = false,
    val repeat: Repeat = Repeat.OFF
) {
    /** For a song the button is always of use: it starts over. */
    val hasPrevious get() = index > 0 || !track.live
}

/**
 * Plays [Track]s with Media3 and hands a copy of the decoded sound to [send], in
 * even 20 ms pieces of 48 kHz stereo with the time they are due. The sound is the app's own, so unlike
 * capturing other apps this needs no permission. Main thread only, except [send].
 */
@OptIn(UnstableApi::class)
class MusicPlayer(
    context: Context,
    private val send: (ShortArray, Long) -> Unit,
    private val onChange: (NowPlaying) -> Unit
) {
    private val fifo = PcmFifo(AudioPlayer.SAMPLE_RATE * 2)
    /** Set before the player jumps: what is queued then belongs to the old place. */
    private val jumped = AtomicBoolean()
    /** Tracks skipped in a row because they would not play. */
    private var failures = 0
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
            override fun onEvents(p: Player, events: Player.Events) = report(
                moved = events.containsAny(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_IS_PLAYING_CHANGED)
            )

            override fun onPlayerError(error: PlaybackException) = skipBroken(error)

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) failures = 0
            }
        })
    }

    /** Replaces the queue. */
    fun play(list: List<Track>, index: Int) {
        failures = 0
        jumped.set(true)
        player.setMediaItems(list.map(::item), index, C.TIME_UNSET)
        player.prepare()
        player.play()
        report()
    }

    /** Puts [list] right after what plays now, or at the end of the queue. */
    fun enqueue(list: List<Track>, next: Boolean) =
        player.addMediaItems(if (next) player.currentMediaItemIndex + 1 else player.mediaItemCount, list.map(::item))

    /** [i] must come after the current one. */
    fun remove(i: Int) {
        if (i > player.currentMediaItemIndex && i < player.mediaItemCount) player.removeMediaItem(i)
    }

    fun jumpTo(i: Int) {
        if (i !in 0 until player.mediaItemCount) return
        jump { player.seekToDefaultPosition(i) }
        player.play()
    }

    /** Mixes what is still to come; the queue on the screen stays what will be heard. */
    fun shuffleRest() {
        val from = player.currentMediaItemIndex + 1
        if (player.mediaItemCount - from < 2) return
        player.replaceMediaItems(from, player.mediaItemCount, (from until player.mediaItemCount).map(player::getMediaItemAt).shuffled())
    }

    fun setRepeat(r: Repeat) {
        player.repeatMode = when (r) {
            Repeat.OFF -> Player.REPEAT_MODE_OFF
            Repeat.ALL -> Player.REPEAT_MODE_ALL
            Repeat.ONE -> Player.REPEAT_MODE_ONE
        }
    }

    fun setPlaying(on: Boolean) {
        if (!on) return player.pause()
        if (player.playbackState == Player.STATE_ENDED) jump { player.seekToDefaultPosition(0) }
        // After an error the player is idle and starts over from the same track.
        else if (player.playbackState == Player.STATE_IDLE) jump {}
        player.play()
    }

    fun skip(by: Int) {
        if (by > 0) {
            if (player.hasNextMediaItem()) jump { player.seekToNextMediaItem() }
        } else if (player.hasPreviousMediaItem() && (player.isCurrentMediaItemLive || player.currentPosition < RESTART_MS)) {
            jump { player.seekToPreviousMediaItem() }
        } else {
            jump { player.seekToDefaultPosition() }
        }
    }

    fun seekTo(ms: Long) = jump { player.seekTo(ms) }

    val positionMs: Long get() = player.currentPosition

    private fun jump(seek: () -> Unit) {
        jumped.set(true)
        seek()
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    private fun item(t: Track) = MediaItem.Builder().setUri(t.uri).setTag(t).build()

    private fun track(i: MediaItem) = i.localConfiguration!!.tag as Track

    fun setMuted(on: Boolean) {
        muted = on
        setVolume()
        report()
    }

    var muted = false
        private set

    /** The sound is heard through [send] on this phone too, in step with the others; the player itself is silent then. */
    var elsewhere = false
        set(v) {
            field = v
            setVolume()
        }

    // Applied by the output, after the copy for the listeners was taken.
    private fun setVolume() {
        player.volume = if (muted || elsewhere) 0f else 1f
    }

    /** [moved]: tell [onChange] even if only the position is new. */
    private fun report(moved: Boolean = false) {
        playing = player.isPlaying
        val current = player.currentMediaItem ?: return
        val error = player.playerError
        val next = NowPlaying(
            track(current),
            playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED && error == null,
            loading = player.playbackState == Player.STATE_BUFFERING,
            muted = muted,
            error = error?.let { describe(it) },
            queue = (0 until player.mediaItemCount).map { track(player.getMediaItemAt(it)) },
            index = player.currentMediaItemIndex,
            durationMs = if (track(current).live || player.duration == C.TIME_UNSET) 0 else player.duration,
            hasNext = player.hasNextMediaItem(),
            repeat = when (player.repeatMode) {
                Player.REPEAT_MODE_ALL -> Repeat.ALL
                Player.REPEAT_MODE_ONE -> Repeat.ONE
                else -> Repeat.OFF
            }
        )
        if (next != now || moved) {
            now = next
            onChange(next)
        }
    }

    /** A track that is gone should not end the evening; without a network the others would fail as well. */
    private fun skipBroken(e: PlaybackException) {
        if (isNetwork(e) || !player.hasNextMediaItem() || ++failures >= player.mediaItemCount) return
        Log.w(TAG, "skipping a track: ${e.errorCodeName}", e)
        skip(1)
    }

    private fun isNetwork(e: PlaybackException) =
        e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED || e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT

    private fun describe(e: PlaybackException): String {
        Log.w(TAG, "playback failed: ${e.errorCodeName}", e)
        return if (isNetwork(e)) "No connection to the music. Check this phone's internet."
        else "This one could not be played. Try another."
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
                if (playing && fifo.take(pcm)) send(pcm, due / 1_000)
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


        /** Later than this into a song, "previous" starts it over. */
        private const val RESTART_MS = 3_000L
        private const val MAX_LAG_NS = 200_000_000L
    }
}
