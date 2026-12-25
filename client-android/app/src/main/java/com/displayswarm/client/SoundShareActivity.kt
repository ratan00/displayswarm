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
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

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
            AppTheme {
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
    private fun Screen(state: SoundShareState) = Surface(Modifier.fillMaxSize(), color = Scheme.background) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            val music = (state as? SoundShareState.Sharing)?.music
            // Held sideways, what plays stays in view beside the search.
            val split = maxWidth >= 720.dp && music != null
            val scroll = rememberScrollState()
            val scope = rememberCoroutineScope()
            var playerHeight by remember { mutableIntStateOf(0) }
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) { BackBar("Music and sound") { finish() } }
                if (split) Row(Modifier.weight(1f)) {
                    Pane(Modifier.weight(1f), scroll) { Playing(state, music) { playerHeight = it } }
                    Pane(Modifier.weight(1f)) { Browser(music.track) }
                } else Pane(Modifier.weight(1f), scroll) {
                    when (state) {
                        is SoundShareState.Idle -> Idle(state.message)
                        is SoundShareState.Sharing -> if (music != null) {
                            Playing(state, music) { playerHeight = it }
                            Browser(music.track)
                        } else Capturing(state)
                        is SoundShareState.Listening -> Listening(state)
                    }
                }
            }
            // The player is the first thing in its column. Scrolled by most of its height, its buttons are out of
            // sight; all of it may never be, as a tall phone has little to scroll.
            MiniPlayer(Modifier.align(Alignment.BottomCenter), visible = playerHeight > 0 && scroll.value >= playerHeight * 3 / 4) {
                scope.launch { scroll.animateScrollTo(0) }
            }
            AddToPlaylistDialog(actions)
        }
    }

    @Composable
    private fun Pane(modifier: Modifier, scroll: ScrollState = rememberScrollState(), content: @Composable ColumnScope.() -> Unit) = Column(
        modifier.fillMaxSize().verticalScroll(scroll).padding(start = 16.dp, end = 16.dp, bottom = MINI_PLAYER_SPACE),
        verticalArrangement = Arrangement.spacedBy(12.dp), content = content
    )

    @Composable
    private fun Idle(message: String?) {
        (problem ?: message)?.let {
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = Scheme.secondaryContainer) { Text(it, Modifier.padding(16.dp)) }
        }
        ActionTile(Icons.Filled.QrCodeScanner, "Listen to another phone", "Scan the code it shows to hear what it plays", primary = true, onClick = ::scan)
        Browser(null)
        SectionTitle("Other apps")
        ActionTile(
            Icons.Filled.Podcasts, "Share another app's sound",
            if (SoundShareService.canShare) "Android asks to record the screen; only the sound is used" else "Needs Android 10 or newer",
            enabled = SoundShareService.canShare, onClick = ::share
        )
        Muted("Both phones need DisplaySwarm and the same Wi-Fi, or one connects to the other's hotspot. Calls are never shared, and some apps do not allow their sound to be captured.")
    }

    private fun stop() = SoundShareService.stop(this)

    private fun listeners(n: Int) = when (n) {
        0 -> "Nobody is listening yet"
        1 -> "1 phone is listening"
        else -> "$n phones are listening"
    }

    /** The app's own music; the code for others is a tap away, so the music has the room. */
    @Composable
    private fun Playing(state: SoundShareState.Sharing, music: NowPlaying, onPlayerHeight: (Int) -> Unit) {
        var showing by remember { mutableStateOf(false) }
        Box(Modifier.onSizeChanged { onPlayerHeight(it.height) }) { NowPlayingBar(music, SoundShareService.controls, actions, ::stop) }
        val link = state.code
        if (link != null) ActionTile(Icons.Filled.QrCode2, "Listen together", listeners(state.listeners) + ". Tap for the code and sync") { showing = true }
        else ActionTile(Icons.Filled.WifiOff, "Only on this phone", "For others to listen, join the same Wi-Fi or turn on the hotspot, then tap here") { SoundShareService.shareMusic() }
        QueueCard(music, SoundShareService.controls, actions)
        if (showing && link != null) AlertDialog(
            onDismissRequest = { showing = false },
            title = { Text("Listen together") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Code(link)
                    Text(listeners(state.listeners))
                    SyncControls(state.sync, active = state.listeners > 0)
                    Muted(HOW, textAlign = TextAlign.Center)
                }
            },
            confirmButton = { TextButton(onClick = { showing = false }) { Text("Done") } }
        )
    }

    /** The sound of other apps: here the code is the point. */
    @Composable
    private fun Capturing(state: SoundShareState.Sharing) {
        val link = state.code ?: return
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(listeners(state.listeners), style = MaterialTheme.typography.titleLarge)
            Code(link)
            if (state.listeners > 0) Panel { SyncControls(state.sync, active = true, ownSound = false) }
            Muted(HOW, textAlign = TextAlign.Center)
            Button(onClick = ::stop) { Text("Stop sharing") }
        }
    }

    @Composable
    private fun Code(link: String) {
        val code = remember(link) { BarcodeEncoder().encodeBitmap(link, BarcodeFormat.QR_CODE, 512, 512).asImageBitmap() }
        Image(code, "Code for the other phone to scan", Modifier.size(240.dp).clip(MaterialTheme.shapes.medium), filterQuality = FilterQuality.None)
    }

    @Composable
    private fun Listening(state: SoundShareState.Listening) = Panel {
        Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            IconTile(Icons.Filled.Headphones, Scheme.primaryContainer, Scheme.onPrimaryContainer, Modifier.size(88.dp))
            Text(if (state.connected) "Listening to ${state.name}" else "Looking for ${state.name}\u2026", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Muted("It keeps playing with the screen off. The volume keys set how loud.", textAlign = TextAlign.Center)
            SyncControls(state.sync, active = state.connected)
            Button(onClick = ::stop) { Text("Stop listening") }
        }
    }

    /** [ownSound]: this phone's own sound can be kept in step, which that of other apps cannot. */
    @Composable
    private fun SyncControls(sync: SyncStatus, active: Boolean, ownSound: Boolean = true) {
        val settings = remember { AppSettings.from(this) }
        var on by remember { mutableStateOf(settings.soundSync) }
        var late by remember { mutableFloatStateOf(settings.speakerDelayMs) }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth().toggleable(on, role = Role.Switch) { on = it; SoundShareService.setSync(this@SoundShareActivity, it) },
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Keep phones in sync", style = MaterialTheme.typography.titleSmall)
                    Muted(syncText(sync, on, active))
                }
                Switch(checked = on, onCheckedChange = null)
            }
            if (on) {
                FilledTonalButton(onClick = { SoundShareService.resync() }, enabled = active) {
                    Icon(Icons.Filled.Sync, null, Modifier.size(18.dp))
                    Text("Sync now", Modifier.padding(start = 8.dp))
                }
                if (ownSound) {
                    Row {
                        Text("Speaker delay", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Muted("${late.toInt()} ms")
                    }
                    Slider(
                        value = late, valueRange = 0f..AppSettings.MAX_SPEAKER_DELAY_MS, onValueChange = { late = (it / 10).roundToInt() * 10f },
                        onValueChangeFinished = { settings.speakerDelayMs = late },
                        modifier = Modifier.semantics { contentDescription = "Speaker delay" }
                    )
                    Muted("If this phone sounds late, as Bluetooth speakers can, raise it until the phones match.")
                } else Muted("The listening phones are kept in sync with each other. This phone plays a little ahead of them.")
            }
        }
    }

    companion object {
        internal fun syncText(s: SyncStatus, on: Boolean, active: Boolean): String {
            val behind = s.latencyUs?.let { "About ${it / 1000} ms behind" }
            return when {
                !on -> if (active && behind != null) "Off. $behind" else "Off. Each phone plays as soon as it can"
                !active -> "Starts when a phone listens"
                s.delayUs == 0L -> behind ?: "Measuring\u2026"
                s.worstErrorUs == null -> "Measuring\u2026"
                s.worstErrorUs < 1_000 -> "In sync, less than 1 ms off"
                s.worstErrorUs <= 20_000 -> "In sync, ${s.worstErrorUs / 1000} ms off"
                else -> "Catching up, ${s.worstErrorUs / 1000} ms off"
            }
        }

        private val HOW = "On the other phone: DisplaySwarm > Music and sound > Listen to another phone. Up to ${SoundSender.MAX_LISTENERS} can listen. " +
            "Anyone who scans this code hears this phone until you stop."

        const val EXTRA_LINK = "link"
    }
}
