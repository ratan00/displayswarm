package com.displayswarm.client

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What phone-to-phone sound is doing, for [SoundShareActivity]. */
sealed interface SoundShareState {
    /** [message] says why the last run ended, if it did not end by the user's hand. */
    data class Idle(val message: String? = null) : SoundShareState
    /** [music] is what the app itself plays, or null when it shares the sound of other apps. */
    /** Without a [code] (no network to share on) music plays on this phone alone. */
    data class Sharing(val code: String?, val listeners: Int = 0, val music: NowPlaying? = null, val sync: SyncStatus = SyncStatus()) : SoundShareState
    data class Listening(val name: String, val connected: Boolean = false, val sync: SyncStatus = SyncStatus()) : SoundShareState
}

/**
 * Phone-to-phone sound: shares music the app plays itself ([MusicPlayer]),
 * shares what other apps play (Android 10's playback capture, which needs the
 * screen-capture consent), or plays another phone's sound. A foreground service,
 * so all of it carries on in the background. It has nothing to do with a PC
 * session and can run beside one.
 */
class SoundShareService : Service() {
    /** One run, sharing or listening. */
    private interface Run {
        fun close()

        /** The user's choice whether the phones keep in step. Main thread. */
        fun setSync(on: Boolean)

        /** Measures everything anew. Main thread. */
        fun resync()
    }

    private val main = Handler(Looper.getMainLooper())
    private val locks by lazy { StreamLocks(this, "sound") }
    private var run: Run? = null
        set(v) {
            field = v
            current = v
        }
    private val settings by lazy { AppSettings.from(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val music = run as? Music
        if (MusicSession.handle(intent?.action, music?.player) { stopSelf() }) {
            if (run == null) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_PLAY && music != null) {
            // A second quick tap, sent before the player existed: not a reason to start over.
            pending?.let { (tracks, index) -> music.player.play(tracks, index) }
            pending = null
            return START_NOT_STICKY
        }
        end(null)
        when (intent?.action) {
            ACTION_PLAY -> playMusic()
            ACTION_SHARE -> if (Build.VERSION.SDK_INT >= 29) share(intent)
            ACTION_LISTEN -> listen(intent.getStringExtra(EXTRA_LINK)?.let { SoundLink.parse(it) })
        }
        if (run == null) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Without a run the state already says how the last one ended.
        if (run != null) end(null)
        locks.release()
        super.onDestroy()
    }

    /** Closes the current run, if any. Main thread. */
    private fun end(message: String?) {
        run?.close()
        run = null
        mutableState.value = SoundShareState.Idle(message)
    }

    /** [r] ended by itself (or failed); ignored if it is no longer the current run. Any thread. */
    private fun ended(r: Run, message: String) {
        main.post {
            if (run === r) {
                end(message)
                stopSelf()
            }
        }
    }

    /** Changes the state if [r] is still the current run. Any thread. */
    private fun update(r: Run, change: (SoundShareState) -> SoundShareState) {
        main.post { if (run === r) mutableState.value = change(mutableState.value) }
    }

    // -- sharing ------------------------------------------------------------------

    @RequiresApi(29)
    private fun share(intent: Intent) {
        try {
            // Android 14: the service must be in the foreground with this type before the projection is taken.
            startForeground(
                NOTIFICATION_ID, notification("Sharing this phone's sound"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            @Suppress("DEPRECATION")
            val consent = intent.getParcelableExtra<Intent>(EXTRA_CONSENT) ?: error("no consent")
            val projection = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(Activity.RESULT_OK, consent) ?: error("no projection")
            val sharing = try {
                Sharing(projection)
            } catch (e: Exception) {
                projection.stop()
                throw e
            }
            run = sharing
            mutableState.value = SoundShareState.Sharing(sharing.broadcast.link.toUri())
            locks.acquire()
            sharing.start()
        } catch (e: Exception) {
            Log.w(TAG, "cannot share sound", e)
            end((e as? SoundShareException)?.message ?: "This phone did not allow its sound to be captured.")
        }
    }

    @RequiresApi(29)
    private inner class Sharing(private val projection: MediaProjection) : Run {
        val broadcast: SoundBroadcast
        private val record: AudioRecord
        private val thread = Thread({ capture() }, "sound-share")

        @Volatile
        private var running = true

        private val callback = object : MediaProjection.Callback() {
            // From the system's own stop button, another capture, or (Android 15) locking the phone.
            override fun onStop() = ended(this@Sharing, "Android stopped the sharing. On recent versions it does so when the phone is locked.")
        }

        init {
            projection.registerCallback(callback, main)
            record = buildRecord()
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                throw SoundShareException("This phone did not allow its sound to be captured.")
            }
            broadcast = try {
                broadcast(this)
            } catch (e: Exception) {
                record.release()
                throw e
            }
        }

        fun start() {
            broadcast.start()
            thread.start()
        }

        @android.annotation.SuppressLint("MissingPermission") // the activity asks before starting the service
        private fun buildRecord(): AudioRecord {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val min = AudioRecord.getMinBufferSize(AudioPlayer.SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            return AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(AudioPlayer.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
                )
                .setBufferSizeInBytes(maxOf(min, SoundBroadcast.FRAME * SoundBroadcast.CHANNELS * 2 * 4))
                .build()
        }

        private fun capture() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                record.startRecording()
                val pcm = ShortArray(SoundBroadcast.FRAME * SoundBroadcast.CHANNELS)
                while (running) {
                    var got = 0
                    while (got < pcm.size && running) {
                        val n = record.read(pcm, got, pcm.size - got)
                        if (n < 0) throw IllegalStateException("capture failed ($n)")
                        got += n
                    }
                    // Reading goes on with nobody listening, so the first one hears the present, not a backlog.
                    if (running) broadcast.send(pcm)
                }
            } catch (e: Exception) {
                if (running) {
                    Log.w(TAG, "sound capture stopped", e)
                    ended(this, "Capturing this phone's sound stopped.")
                }
            }
        }

        override fun setSync(on: Boolean) = broadcast.setSync(on)

        override fun resync() = broadcast.resync()

        override fun close() {
            running = false
            // Ends a blocked read; released only once the thread cannot be inside one.
            try { record.stop() } catch (_: Exception) {}
            if (thread.isAlive) thread.join(1_000)
            record.release()
            broadcast.close()
            projection.unregisterCallback(callback)
            projection.stop()
        }
    }

    /** Opens the sending half for [r] and keeps the number of listeners in the state. */
    private fun broadcast(
        r: Run, own: () -> SyncReport? = { null }, onSync: (SyncStatus) -> Unit = {}, onListeners: (Int) -> Unit = {}
    ) = SoundBroadcast(own, { s ->
        onSync(s)
        update(r) { if (it is SoundShareState.Sharing) it.copy(sync = s.rounded()) else it }
    }) { n ->
        onListeners(n)
        update(r) { if (it is SoundShareState.Sharing) it.copy(listeners = n) else it }
    }.also { it.setSync(settings.soundSync) }

    /** To what the screen shows, so that it is not drawn again for microseconds. */
    private fun SyncStatus.rounded() = copy(worstErrorUs = worstErrorUs?.let { it / 1000 * 1000 }, latencyUs = latencyUs?.let { it / 10_000 * 10_000 })

    // -- the app's own music --------------------------------------------------------

    private fun playMusic() {
        try {
            foregroundPlayback(notification("Playing music"))
            val (tracks, index) = pending ?: return
            pending = null
            val music = Music()
            run = music
            controls = music.player
            shareAgain = music::share
            mutableState.value = SoundShareState.Sharing(null, music = NowPlaying(tracks[index]))
            locks.acquire()
            music.share()
            music.player.play(tracks, index)
        } catch (e: Exception) {
            Log.w(TAG, "cannot play music", e)
            end((e as? SoundShareException)?.message ?: "The music player could not start.")
        }
    }

    private inner class Music : Run {
        @Volatile
        private var broadcast: SoundBroadcast? = null
        private val session = MusicSession(this@SoundShareService, { controls }, ::stopSelf)
        private var shown: NowPlaying? = null
        val player: MusicPlayer = MusicPlayer(this@SoundShareService, ::send, ::onChange)

        /** Plays the music here in step with the listeners, instead of the player itself. */
        @Volatile
        private var inStep: AudioPlayer? = null
        private var joined = false

        private fun send(pcm: ShortArray, ptsUs: Long) {
            broadcast?.send(pcm, ptsUs)
            inStep?.play(pcm.copyOf(), ptsUs)
        }

        /**
         * From the first listener on, and not back when the last one leaves: each change is a
         * short gap, and a listener on a poor network comes and goes.
         */
        private fun chooseOutput() {
            val want = joined && settings.soundSync
            if (want == (inStep != null)) return
            if (want) {
                val clock = ClockSync().apply { addSample(0, 0, 0, 0) } // the stamps are this phone's own
                val p = AudioPlayer(this@SoundShareService, always = true)
                p.muted = player.muted
                p.onSessionStart(PhoneServiceContext(applicationContext, Wire.FEATURE_AUDIO_OUT, send = {}, clock = clock))
                p.onMessage(Wire.Message.AudioSync(SyncGroup.START_US))
                player.elsewhere = true
                inStep = p
            } else {
                val p = inStep
                inStep = null
                p?.onSessionEnd()
                player.elsewhere = false
            }
        }

        override fun setSync(on: Boolean) {
            broadcast?.setSync(on)
            chooseOutput()
        }

        override fun resync() {
            inStep?.resync()
            broadcast?.resync()
        }

        /** Lets other phones listen, if there is a network to do it on; the music does not depend on it. */
        fun share() {
            if (broadcast != null) return
            try {
                val b = broadcast(this, own = { inStep?.report ?: SyncReport(null, null) }, onSync = { s ->
                    // Alone again, this phone carries on with the delay it has.
                    if (s.delayUs > 0) inStep?.onMessage(Wire.Message.AudioSync(s.delayUs))
                }) { n ->
                    if (n > 0) main.post {
                        if (run === this) {
                            joined = true
                            chooseOutput()
                        }
                    }
                }
                b.start()
                broadcast = b
                update(this) { if (it is SoundShareState.Sharing) it.copy(code = b.link.toUri()) else it }
            } catch (e: SoundShareException) {
                Log.i(TAG, "music stays on this phone: ${e.message}")
            }
        }

        private fun onChange(now: NowPlaying) {
            inStep?.muted = now.muted
            update(this) { if (it is SoundShareState.Sharing) it.copy(music = now) else it }
            session.update(now, player.positionMs)
            // The notification shows less than the state holds; Android drops updates that come too fast.
            val look = now.copy(queue = emptyList(), index = if (now.hasPrevious) 1 else 0, durationMs = 0, loading = false, muted = false, repeat = Repeat.OFF)
            if (look != shown) {
                shown = look
                foregroundPlayback(session.decorate(builder(), now, ::command))
            }
        }

        override fun close() {
            controls = null
            shareAgain = null
            player.close()
            inStep?.onSessionEnd()
            session.close()
            broadcast?.close()
        }
    }

    // -- listening ----------------------------------------------------------------

    private fun listen(link: SoundLink?) {
        try {
            foregroundPlayback(notification("Playing another phone's sound"))
        } catch (e: Exception) {
            Log.w(TAG, "could not go foreground", e)
            return
        }
        if (link == null) return
        val listening = Listening(link)
        run = listening
        mutableState.value = SoundShareState.Listening(link.name)
        locks.acquire()
        listening.start()
    }

    private fun foregroundPlayback(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTIFICATION_ID, n)
    }

    private inner class Listening(private val link: SoundLink) : Run {
        private val player = AudioPlayer(this@SoundShareService, always = true)
        private val clock = ClockSync()
        @Volatile
        private var syncOn = settings.soundSync
        private var delayUs = 0L
        private val receiver = SoundReceiver(link, player::onMessage, ::onState, clock = clock, measured = { player.report }, onSync = ::onSync)

        fun start() {
            player.onSessionStart(PhoneServiceContext(applicationContext, Wire.FEATURE_AUDIO_OUT, send = {}, clock = clock))
            receiver.start()
        }

        @Synchronized
        private fun onSync(delay: Long, anew: Boolean) {
            val use = if (syncOn) delay else 0
            if (use != delayUs) {
                delayUs = use
                player.onMessage(Wire.Message.AudioSync(use))
            }
            if (anew) player.resync()
            val r = player.report
            val s = SyncStatus(use, r.errorUs?.let { kotlin.math.abs(it) }, r.latencyUs).rounded()
            update(this) { if (it is SoundShareState.Listening) it.copy(sync = s) else it }
        }

        /** Here it is about this phone alone; it hears of the delay again within half a second. */
        override fun setSync(on: Boolean) {
            syncOn = on
        }

        override fun resync() {
            receiver.resync()
            player.resync()
        }

        private fun onState(s: SoundReceiver.State) = when (s) {
            SoundReceiver.State.SEARCHING, SoundReceiver.State.CONNECTED -> update(this) {
                if (it is SoundShareState.Listening) it.copy(connected = s == SoundReceiver.State.CONNECTED) else it
            }
            SoundReceiver.State.ENDED -> ended(this, "${link.name} stopped sharing.")
            SoundReceiver.State.LOST -> ended(this, "Could not reach ${link.name}. Both phones must be on the same Wi-Fi, or one on the other's hotspot.")
        }

        override fun close() {
            receiver.close()
            player.onSessionEnd()
        }
    }

    private fun command(action: String): PendingIntent = PendingIntent.getService(
        this, 1, Intent(this, SoundShareService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun notification(text: String): Notification = builder()
        .setContentTitle("DisplaySwarm")
        .setContentText(text)
        .addAction(Notification.Action.Builder(null, "Stop", command(ACTION_STOP)).build())
        .build()

    private fun builder(): Notification.Builder {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Phone-to-phone sound", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while sound is shared between phones"
                    setShowBadge(false)
                }
            )
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, SoundShareActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setOngoing(true)
            .setContentIntent(open)
    }

    companion object {
        private const val TAG = "SoundShare"
        private const val CHANNEL_ID = "displayswarm_sound"
        private const val NOTIFICATION_ID = 42
        private const val ACTION_SHARE = "com.displayswarm.client.SOUND_SHARE"
        private const val ACTION_LISTEN = "com.displayswarm.client.SOUND_LISTEN"
        private const val ACTION_PLAY = "com.displayswarm.client.SOUND_PLAY"
        private const val ACTION_STOP = "com.displayswarm.client.SOUND_STOP"
        private const val EXTRA_CONSENT = "consent"
        private const val EXTRA_LINK = "link"

        @androidx.annotation.VisibleForTesting
        internal val mutableState = MutableStateFlow<SoundShareState>(SoundShareState.Idle())
        val state: StateFlow<SoundShareState> = mutableState

        /** Whatever is running. Main thread. */
        private var current: Run? = null

        /** Whether the phones keep in step: on the sharing phone for all, on a listening one for itself. */
        fun setSync(context: Context, on: Boolean) {
            AppSettings.from(context).soundSync = on
            current?.setSync(on)
        }

        /** Measures everything anew: from the sharing phone on all of them, from a listening one on it alone. */
        fun resync() { current?.resync() }

        /** Capturing other apps' sound came with Android 10; encoding it needs the native library. */
        val canShare get() = Build.VERSION.SDK_INT >= 29 && OpusNative.available

        /** [consent] is the result of the screen-capture request. Call with the app in front. */
        fun share(context: Context, consent: Intent) = context.startForegroundService(
            Intent(context, SoundShareService::class.java).setAction(ACTION_SHARE).putExtra(EXTRA_CONSENT, consent)
        )

        /** The songs for [ACTION_PLAY]: too many for an intent, and it is the same process. Main thread. */
        private var pending: Pair<List<Track>, Int>? = null

        /** The music player while it runs. Main thread. */
        var controls: MusicPlayer? = null
            private set

        /** Plays [tracks] from [index] here and for everyone listening. Call with the app in front. */
        fun play(context: Context, tracks: List<Track>, index: Int) {
            // Another song on the same share: the listeners stay connected.
            controls?.let { return it.play(tracks, index) }
            pending = tracks to index
            context.startForegroundService(Intent(context, SoundShareService::class.java).setAction(ACTION_PLAY))
        }

        /** Puts [tracks] in the queue, or starts them if nothing plays. */
        fun enqueue(context: Context, tracks: List<Track>, next: Boolean) =
            controls?.enqueue(tracks, next) ?: play(context, tracks, 0)

        /** Tries again to let others hear the music that plays; the state gets a code if it works. */
        fun shareMusic() { shareAgain?.invoke() }

        private var shareAgain: (() -> Unit)? = null

        fun listen(context: Context, link: SoundLink) = context.startForegroundService(
            Intent(context, SoundShareService::class.java).setAction(ACTION_LISTEN).putExtra(EXTRA_LINK, link.toUri())
        )

        fun stop(context: Context) {
            context.stopService(Intent(context, SoundShareService::class.java))
        }
    }
}
