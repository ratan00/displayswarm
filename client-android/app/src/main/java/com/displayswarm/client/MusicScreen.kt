package com.displayswarm.client

import android.util.Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The search on the sound screen: what was asked and what came back. */
class MusicSearch(private val scope: CoroutineScope) {
    var catalog by mutableStateOf(MusicCatalog.AUDIUS)
        private set
    var query by mutableStateOf("")
    var results by mutableStateOf<List<Track>>(emptyList())
        private set
    var status by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null

    fun choose(c: MusicCatalog) {
        if (c == catalog) return
        job?.cancel()
        catalog = c
        results = emptyList()
        status = null
    }

    /** An empty query lists what is popular. */
    fun run() {
        job?.cancel()
        val c = catalog
        val q = query
        status = "Searching\u2026"
        job = scope.launch {
            try {
                results = withContext(Dispatchers.IO) { c.search(q) }
                status = if (results.isEmpty()) "Nothing found." else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MusicSearch", "search failed", e)
                results = emptyList()
                status = if (e is IOException) "${c.label} could not be reached. Check this phone's internet." else "${c.label} sent an answer this version does not understand."
            }
        }
    }
}

@Composable
private fun Line(text: String, bright: Boolean = false) = Text(
    text, maxLines = 1, overflow = TextOverflow.Ellipsis,
    style = if (bright) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodySmall,
    color = if (bright) Scheme.onSurface else Scheme.onSurfaceVariant
)

/** Search field, sources and results; [onPlay] gets the whole list so the next song follows. */
@Composable
fun MusicBrowser(search: MusicSearch, current: Track?, onFiles: () -> Unit, onPlay: (List<Track>, Int) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Play music on both phones", style = MaterialTheme.typography.titleMedium)
            Text(
                "Played by DisplaySwarm itself, so Android asks for nothing. Searches go straight to Audius or Radio Browser.",
                style = MaterialTheme.typography.bodyMedium, color = Scheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                MusicCatalog.entries.forEach { c ->
                    FilterChip(selected = c == search.catalog, onClick = { search.choose(c) }, label = { Text(c.label) })
                }
                TextButton(onClick = onFiles) { Text("Files on this phone") }
            }
            OutlinedTextField(
                value = search.query, onValueChange = { search.query = it },
                label = { Text(search.catalog.hint) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { search.run() })
            )
            Button(onClick = { search.run() }) { Text(if (search.query.isBlank()) "Show popular" else "Search") }
            search.status?.let { Text(it, color = Scheme.onSurfaceVariant) }
            search.results.forEachIndexed { i, t ->
                Column(Modifier.fillMaxWidth().clickable { onPlay(search.results, i) }.padding(vertical = 8.dp)) {
                    Text(
                        t.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = if (t.uri == current?.uri) Scheme.primary else Scheme.onSurface
                    )
                    if (t.artist.isNotBlank()) Line(t.artist)
                }
            }
        }
    }
}

@Composable
fun NowPlayingBar(now: NowPlaying, player: MusicPlayer?) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Line(now.track.title, bright = true)
            Line(now.error ?: if (now.loading) "Loading\u2026" else now.track.artist)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!now.track.live) IconButton(onClick = { player?.skip(-1) }) { Icon(Icons.Filled.SkipPrevious, "Previous") }
                IconButton(onClick = { player?.toggle() }) {
                    if (now.playing) Icon(Icons.Filled.Pause, "Pause") else Icon(Icons.Filled.PlayArrow, "Play")
                }
                if (!now.track.live) IconButton(onClick = { player?.skip(1) }) { Icon(Icons.Filled.SkipNext, "Next") }
                TextButton(onClick = { player?.setMuted(!now.muted) }) {
                    Icon(if (now.muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp, null)
                    Text(if (now.muted) "Silent here" else "Playing here too", Modifier.padding(start = 8.dp))
                }
            }
        }
    }
}
