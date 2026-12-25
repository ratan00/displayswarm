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
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What phone-to-phone sound is doing, for [SoundShareActivity]. */
sealed interface SoundShareState {
    /** [message] says why the last run ended, if it did not end by the user's hand. */
    data class Idle(val message: String? = null) : SoundShareState
    data class Sharing(val code: String, val listeners: Int = 0) : SoundShareState
    data class Listening(val name: String, val connected: Boolean = false) : SoundShareState
}

/**
 * Phone-to-phone sound: either shares what this phone plays (Android 10's
 * playback capture, which needs the screen-capture consent) or plays another
 * phone's. A foreground service, so both carry on in the background. It has
 * nothing to do with a PC session and can run beside one.
 */
class SoundShareService : Service() {
    /** One run, sharing or listening. */
    private interface Run {
        fun close()
    }

    private val main = Handler(Looper.getMainLooper())
    private val locks by lazy { StreamLocks(this, "sound") }
    private var run: Run? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        end(null)
        when (intent?.action) {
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
            mutableState.value = SoundShareState.Sharing(sharing.link.toUri())
            locks.acquire()
            sharing.start()
        } catch (e: Exception) {
            Log.w(TAG, "cannot share sound", e)
            end((e as? SoundShareException)?.message ?: "This phone did not allow its sound to be captured.")
        }
    }

    private class SoundShareException(message: String) : Exception(message)

    @RequiresApi(29)
    private inner class Sharing(private val projection: MediaProjection) : Run {
        val link: SoundLink
        private val sender: SoundSender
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
            val sockets = SoundSender.open(LocalNet.reachable())
            if (sockets.isEmpty()) {
                record.release()
                throw SoundShareException("Connect both phones to the same Wi-Fi, or turn on this phone's hotspot and connect the other one to it.")
            }
            val key = ByteArray(SoundLink.KEY_LEN).also { SecureRandom().nextBytes(it) }
            link = SoundLink(sockets.map { it.localAddress.hostAddress!! }, sockets.first().localPort, key, Build.MODEL ?: "Android")
            sender = SoundSender(sockets, key) { n ->
                update(this) { if (it is SoundShareState.Sharing) it.copy(listeners = n) else it }
            }
        }

        fun start() {
            sender.start()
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
                .setBufferSizeInBytes(maxOf(min, FRAME * CHANNELS * 2 * 4))
                .build()
        }

        private fun capture() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val encoder = OpusNative.encoderCreate(CHANNELS, BITRATE, voice = false)
            try {
                if (encoder == 0L) throw IllegalStateException("no Opus encoder")
                record.startRecording()
                val pcm = ShortArray(FRAME * CHANNELS)
                val packet = ByteArray(1300)
                var seq = 0L
                while (running) {
                    var got = 0
                    while (got < pcm.size && running) {
                        val n = record.read(pcm, got, pcm.size - got)
                        if (n < 0) throw IllegalStateException("capture failed ($n)")
                        got += n
                    }
                    if (!running) break
                    // Reading goes on with nobody listening, so the first one hears the present, not a backlog.
                    if (!sender.hasListeners()) continue
                    val n = OpusNative.encode(encoder, pcm, FRAME, packet)
                    if (n > 0) sender.send(Wire.Message.Audio(Wire.MSG_AUDIO_FRAME, seq++, PhoneClock.nowUs(), CHANNELS, packet.copyOf(n)))
                }
            } catch (e: Exception) {
                if (running) {
                    Log.w(TAG, "sound capture stopped", e)
                    ended(this, "Capturing this phone's sound stopped.")
                }
            } finally {
                if (encoder != 0L) OpusNative.encoderDestroy(encoder)
            }
        }

        override fun close() {
            running = false
            // Ends a blocked read; released only once the thread cannot be inside one.
            try { record.stop() } catch (_: Exception) {}
            if (thread.isAlive) thread.join(1_000)
            record.release()
            sender.close()
            projection.unregisterCallback(callback)
            projection.stop()
        }
    }

    // -- listening ----------------------------------------------------------------

    private fun listen(link: SoundLink?) {
        try {
            val n = notification("Playing another phone's sound")
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(NOTIFICATION_ID, n)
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

    private inner class Listening(private val link: SoundLink) : Run {
        private val player = AudioPlayer(this@SoundShareService, always = true)
        private val receiver = SoundReceiver(link, player::onMessage, ::onState)

        fun start() {
            player.onSessionStart(PhoneServiceContext(applicationContext, Wire.FEATURE_AUDIO_OUT, send = {}))
            receiver.start()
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

    private fun notification(text: String): Notification {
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
        val stop = PendingIntent.getService(
            this, 1, Intent(this, SoundShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle("DisplaySwarm")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    companion object {
        private const val TAG = "SoundShare"
        private const val CHANNEL_ID = "displayswarm_sound"
        private const val NOTIFICATION_ID = 42
        private const val ACTION_SHARE = "com.displayswarm.client.SOUND_SHARE"
        private const val ACTION_LISTEN = "com.displayswarm.client.SOUND_LISTEN"
        private const val ACTION_STOP = "com.displayswarm.client.SOUND_STOP"
        private const val EXTRA_CONSENT = "consent"
        private const val EXTRA_LINK = "link"

        private const val CHANNELS = 2
        private const val BITRATE = 128_000

        /** 20 ms: half the packets of the PC stream's 10 ms, kinder to a phone's Wi-Fi. */
        private const val FRAME = AudioPlayer.SAMPLE_RATE / 50

        private val mutableState = MutableStateFlow<SoundShareState>(SoundShareState.Idle())
        val state: StateFlow<SoundShareState> = mutableState

        /** Capturing other apps' sound came with Android 10; encoding it needs the native library. */
        val canShare get() = Build.VERSION.SDK_INT >= 29 && OpusNative.available

        /** [consent] is the result of the screen-capture request. Call with the app in front. */
        fun share(context: Context, consent: Intent) = context.startForegroundService(
            Intent(context, SoundShareService::class.java).setAction(ACTION_SHARE).putExtra(EXTRA_CONSENT, consent)
        )

        fun listen(context: Context, link: SoundLink) = context.startForegroundService(
            Intent(context, SoundShareService::class.java).setAction(ACTION_LISTEN).putExtra(EXTRA_LINK, link.toUri())
        )

        fun stop(context: Context) {
            context.stopService(Intent(context, SoundShareService::class.java))
        }
    }
}
