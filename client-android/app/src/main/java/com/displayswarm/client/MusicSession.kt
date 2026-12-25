package com.displayswarm.client

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle

/**
 * The player as Android sees it: the controls on the lock screen and in the
 * notification shade, headset buttons, a watch or a car. Main thread only.
 */
class MusicSession(private val context: Context, private val player: () -> MusicPlayer?, private val onStop: () -> Unit) {
    private val session = MediaSession(context, "displayswarm-music").apply {
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() { player()?.setPlaying(true) }
            override fun onPause() { player()?.setPlaying(false) }
            override fun onSkipToNext() { player()?.skip(1) }
            override fun onSkipToPrevious() { player()?.skip(-1) }
            override fun onSeekTo(pos: Long) { player()?.seekTo(pos) }
            override fun onStop() = this@MusicSession.onStop()
            override fun onCustomAction(action: String, extras: Bundle?) {
                if (action == CUSTOM_STOP) this@MusicSession.onStop()
            }
        })
        isActive = true
    }
    private var described: Pair<Track, Long>? = null

    fun update(now: NowPlaying, positionMs: Long) {
        val what = now.track to now.durationMs
        if (what != described) {
            described = what
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, now.track.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, now.track.artist)
                    // Negative means unknown or endless, and shows no progress bar.
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, if (now.durationMs > 0) now.durationMs else -1)
                    .build()
            )
        }
        var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP
        if (now.hasNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        if (now.hasPrevious) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (now.durationMs > 0) actions = actions or PlaybackState.ACTION_SEEK_TO
        val state = when {
            !now.playing -> PlaybackState.STATE_PAUSED
            now.loading -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PLAYING
        }
        session.setPlaybackState(
            PlaybackState.Builder().setActions(actions)
                .setState(state, positionMs, if (state == PlaybackState.STATE_PLAYING) 1f else 0f)
                // Android 13 builds its buttons from this state and leaves the notification's own out.
                .addCustomAction(CUSTOM_STOP, "Stop", android.R.drawable.ic_menu_close_clear_cancel)
                .build()
        )
    }

    /** Turns [b] into the media notification. [command] gives the intent for one of the CMD_ actions. */
    fun decorate(b: Notification.Builder, now: NowPlaying, command: (String) -> PendingIntent): Notification {
        val compact = ArrayList<Int>()
        var n = 0
        fun add(icon: Int, title: String, cmd: String, small: Boolean = true) {
            b.addAction(Notification.Action.Builder(Icon.createWithResource(context, icon), title, command(cmd)).build())
            if (small) compact += n
            n++
        }
        if (now.hasPrevious) add(android.R.drawable.ic_media_previous, "Previous", CMD_PREVIOUS)
        if (now.playing) add(android.R.drawable.ic_media_pause, "Pause", CMD_PAUSE) else add(android.R.drawable.ic_media_play, "Play", CMD_PLAY)
        if (now.hasNext) add(android.R.drawable.ic_media_next, "Next", CMD_NEXT)
        add(android.R.drawable.ic_menu_close_clear_cancel, "Stop", CMD_STOP, small = false)
        return b.setContentTitle(now.track.title).setContentText(now.error ?: now.track.artist)
            // Song titles are nobody's secret, and the controls are of use only if they show.
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(*compact.toIntArray()))
            .build()
    }

    fun close() {
        session.isActive = false
        session.release()
    }

    companion object {
        private const val CUSTOM_STOP = "stop"
        const val CMD_PLAY = "com.displayswarm.client.MUSIC_PLAY"
        const val CMD_PAUSE = "com.displayswarm.client.MUSIC_PAUSE"
        const val CMD_NEXT = "com.displayswarm.client.MUSIC_NEXT"
        const val CMD_PREVIOUS = "com.displayswarm.client.MUSIC_PREVIOUS"
        const val CMD_STOP = "com.displayswarm.client.MUSIC_STOP"

        /** Whether [action] was one of the notification's buttons; [player] may be gone by now. */
        fun handle(action: String?, player: MusicPlayer?, stop: () -> Unit): Boolean {
            when (action) {
                CMD_PLAY -> player?.setPlaying(true)
                CMD_PAUSE -> player?.setPlaying(false)
                CMD_NEXT -> player?.skip(1)
                CMD_PREVIOUS -> player?.skip(-1)
                CMD_STOP -> stop()
                else -> return false
            }
            return true
        }
    }
}
