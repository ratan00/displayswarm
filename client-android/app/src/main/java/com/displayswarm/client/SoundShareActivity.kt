package com.displayswarm.client

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

/** Phone-to-phone sound: play music or share this phone's sound, or scan another phone's code to hear it here. */
class SoundShareActivity : AppCompatActivity() {
    /** Why the last tap led nowhere; the service reports its own endings through its state. */
    private var problem by mutableStateOf<String?>(null)

    private val askRecord = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) askCapture() else problem = "Android counts this as audio recording. Allow the microphone permission to share sound; the microphone itself is not used."
    }

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val consent = result.data
        if (result.resultCode == RESULT_OK && consent != null) SoundShareService.share(this, consent)
        else problem = "Sharing was not allowed."
    }

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents
        when {
            text != null -> listen(text)
            result.originalIntent?.hasExtra(Intents.Scan.MISSING_CAMERA_PERMISSION) == true ->
                problem = "Allow the camera to scan the other phone's code."
        }
    }

    private val files = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) SoundShareService.play(this, uris.map { Track(fileName(it), "", it.toString()) }, 0)
    }

    private val search = MusicSearch(lifecycleScope)
    private val library by lazy { MusicLibrary.get(this) }
    private val actions by lazy {
        TrackActions(
            library,
            play = { list, i -> problem = null; SoundShareService.play(this, list, i) },
            enqueue = { list, next -> SoundShareService.enqueue(this, list, next) }
        )
    }

    /** The file's name; also keeps the permission to read it, for when the music outlives this screen. */
    private fun fileName(uri: Uri): String {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Not every provider offers it; the file plays while this screen lives.
        }
        val name = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: Exception) {
            null
        }
        return name?.substringBeforeLast('.')?.ifBlank { null } ?: "File"
    }

    private fun chooseFiles() {
        // The system keeps a limited number of these; give back what no list uses any more.
        val playing = (SoundShareService.state.value as? SoundShareState.Sharing)?.music?.queue.orEmpty().map { it.uri }
        val used = library.state.value.uris() + playing
        contentResolver.persistedUriPermissions.filter { it.uri.toString() !in used }.forEach {
            try { contentResolver.releasePersistableUriPermission(it.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) {}
        }
        files.launch(arrayOf("audio/*"))
    }

    @Composable
    private fun Browser(current: Track?) =
        MusicBrowser(search, current, actions, ::chooseFiles)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = Scheme) {
                val state by SoundShareService.state.collectAsState()
                Screen(state)
            }
        }
        // Not again when the activity is recreated: the user may have stopped it since.
        if (savedInstanceState == null) listenTo(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        listenTo(intent)
    }

    private fun listenTo(intent: Intent) {
        intent.getStringExtra(EXTRA_LINK)?.let { listen(it) }
    }

    private fun share() {
        problem = null
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) askCapture()
        else askRecord.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun askCapture() {
        val m = getSystemService(MediaProjectionManager::class.java)
        // Android 14 would otherwise offer "a single app", which shares only that app's sound.
        capture.launch(
            if (Build.VERSION.SDK_INT >= 34) m.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else m.createScreenCaptureIntent()
        )
    }

    private fun scan() {
        problem = null
        scanner.launch(
            ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Point the camera at the code on the other phone").setBeepEnabled(false)
        )
    }

    private fun listen(text: String) {
        val link = SoundLink.parse(text)
        when {
            link != null -> {
                problem = null
                SoundShareService.listen(this, link)
            }
            QrPairing.parse(text) != null -> problem = "That is a PC's pairing code. Scan it from the first screen instead."
            else -> problem = "That is not a sound code from DisplaySwarm."
        }
    }

    @Composable
    private fun Screen(state: SoundShareState) {
        Surface(Modifier.fillMaxSize(), color = Scheme.background) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).safeDrawingPadding().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Phone-to-phone sound", style = MaterialTheme.typography.headlineMedium)
                when (state) {
                    is SoundShareState.Idle -> Idle(state.message)
                    is SoundShareState.Sharing -> Sharing(state)
                    is SoundShareState.Listening -> Listening(state)
                }
                TextButton(onClick = { finish() }) { Text("Back") }
                AddToPlaylistDialog(actions)
            }
        }
    }

    @Composable
    private fun Muted(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = Scheme.onSurfaceVariant)

    @Composable
    private fun Idle(message: String?) {
        (problem ?: message)?.let { Text(it, color = Scheme.primary) }
        Muted("Both phones need DisplaySwarm and the same Wi-Fi, or one connects to the other's hotspot. No PC is involved.")
        Browser(null)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Share the sound of other apps", style = MaterialTheme.typography.titleMedium)
                if (SoundShareService.canShare) {
                    Muted("Music, videos and games playing here are also heard on the other phone. Android asks to record the screen; only the sound is used. Calls are never shared, and some apps do not allow their sound to be captured.")
                    Button(onClick = ::share) { Text("Share sound") }
                } else {
                    Muted("Sharing needs Android 10 or newer. This phone can still listen.")
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Listen to another phone", style = MaterialTheme.typography.titleMedium)
                Muted("Start music or tap Share sound on the other phone, then scan the code it shows.")
                Button(onClick = ::scan) { Text("Scan code") }
            }
        }
    }

    @Composable
    private fun Sharing(state: SoundShareState.Sharing) {
        state.music?.let {
            NowPlayingBar(it, SoundShareService.controls, actions)
            QueueCard(it, SoundShareService.controls, actions)
            Browser(it.track)
        }
        val link = state.code
        if (link == null) {
            Muted("Playing on this phone only. For others to listen, connect both phones to the same Wi-Fi, or turn on this phone's hotspot.")
            Button(onClick = { SoundShareService.shareMusic() }) { Text("Let other phones listen") }
            TextButton(onClick = { SoundShareService.stop(this) }) { Text("Stop music") }
            return
        }
        Text(
            when (state.listeners) {
                0 -> "Waiting for a phone to scan this code"
                1 -> "1 phone is listening"
                else -> "${state.listeners} phones are listening"
            },
            style = MaterialTheme.typography.titleMedium
        )
        val code = remember(link) {
            BarcodeEncoder().encodeBitmap(link, BarcodeFormat.QR_CODE, 512, 512).asImageBitmap()
        }
        Image(code, "Code for the other phone to scan", Modifier.size(280.dp), filterQuality = FilterQuality.None)
        Muted("On the other phone: DisplaySwarm > Phone-to-phone sound > Scan code. Up to ${SoundSender.MAX_LISTENERS} phones can listen. Anyone who scans this code hears this phone until you stop; the next share gets a new code.")
        Button(onClick = { SoundShareService.stop(this) }) { Text(if (state.music != null) "Stop music" else "Stop sharing") }
    }

    @Composable
    private fun Listening(state: SoundShareState.Listening) {
        Text(
            if (state.connected) "Connected to ${state.name}" else "Looking for ${state.name}\u2026",
            style = MaterialTheme.typography.titleMedium
        )
        Muted("What plays there is heard here, also with the screen off. Use the volume keys to set how loud.")
        Button(onClick = { SoundShareService.stop(this) }) { Text("Stop listening") }
    }

    companion object {
        const val EXTRA_LINK = "link"
    }
}
