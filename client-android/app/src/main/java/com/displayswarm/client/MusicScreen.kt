package com.displayswarm.client

import android.util.Log
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
private fun Line(text: String) = Text(
    text, maxLines = 1, overflow = TextOverflow.Ellipsis,
    style = MaterialTheme.typography.bodySmall, color = Scheme.onSurfaceVariant
)

/** What can be done with a track, given to every list. */
class TrackActions(
    val library: MusicLibrary,
    val play: (List<Track>, Int) -> Unit,
    val enqueue: (List<Track>, Boolean) -> Unit
) {
    /** What the "add to playlist" dialog is open for. */
    var adding by mutableStateOf<List<Track>?>(null)
}

@Composable
private fun TrackRow(t: Track, current: Boolean, onClick: () -> Unit, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (current) Scheme.primary else Scheme.onSurface)
            if (t.artist.isNotBlank()) Line(t.artist)
        }
        trailing()
    }
}

/** [tracks] with a heart and a menu each; [onRemove] adds an entry to take one out of this list. */
@Composable
private fun TrackList(tracks: List<Track>, current: Track?, actions: TrackActions, onRemove: ((Track) -> Unit)? = null) {
    val library by actions.library.state.collectAsState()
    var limit by remember { mutableIntStateOf(PAGE) }
    tracks.take(limit).forEachIndexed { i, t ->
        TrackRow(t, t.uri == current?.uri, { actions.play(tracks, i) }) {
            val fav = library.isFavourite(t)
            IconButton(onClick = { actions.library.change { it.toggleFavourite(t) } }) {
                Icon(
                    if (fav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    if (fav) "Remove from favourites" else "Add to favourites",
                    tint = if (fav) Scheme.primary else Scheme.onSurfaceVariant
                )
            }
            Box {
                var open by remember { mutableStateOf(false) }
                IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, "More for ${t.title}") }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    @Composable
                    fun entry(text: String, act: () -> Unit) = DropdownMenuItem(text = { Text(text) }, onClick = { open = false; act() })
                    entry("Play next") { actions.enqueue(listOf(t), true) }
                    entry("Add to queue") { actions.enqueue(listOf(t), false) }
                    entry("Add to playlist") { actions.adding = listOf(t) }
                    onRemove?.let { entry("Remove from this playlist") { it(t) } }
                }
            }
        }
    }
    if (tracks.size > limit) TextButton(onClick = { limit += PAGE }) { Text("Show more (${tracks.size - limit})") }
}

/** Lists are not lazy, being part of one scrolling screen; this keeps long ones quick. */
private const val PAGE = 40

@Composable
fun AddToPlaylistDialog(actions: TrackActions) {
    val tracks = actions.adding ?: return
    val library by actions.library.state.collectAsState()
    var name by remember { mutableStateOf("") }
    val close = { actions.adding = null }
    val add = { to: String -> actions.library.change { it.addTo(to, tracks) }; close() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (tracks.size == 1) "Add to playlist" else "Save ${tracks.size} as playlist") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                library.playlists.forEach { p -> TextButton(onClick = { add(p.name) }) { Text("${p.name} (${p.tracks.size})") } }
                OutlinedTextField(name, { name = it }, label = { Text("New playlist") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { add(name) }) { Text("Create") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } }
    )
}

/** The catalogues, files, and what the user kept. */
@Composable
fun MusicBrowser(search: MusicSearch, current: Track?, actions: TrackActions, onFiles: () -> Unit) {
    var mine by rememberSaveable { mutableStateOf(false) }
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionTitle("Find music")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                MusicCatalog.entries.forEach { c ->
                    FilterChip(selected = !mine && c == search.catalog, onClick = { mine = false; search.choose(c) }, label = { Text(c.label) })
                }
                FilterChip(selected = mine, onClick = { mine = true }, label = { Text("My music") })
            }
            if (mine) MyMusic(current, actions, onFiles) else {
                OutlinedTextField(
                    value = search.query, onValueChange = { search.query = it },
                    label = { Text(search.catalog.hint) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { search.run() })
                )
                Button(onClick = { search.run() }) { Text(if (search.query.isBlank()) "Show popular" else "Search") }
                search.status?.let { Text(it, color = Scheme.onSurfaceVariant) }
                key(search.results) { TrackList(search.results, current, actions) }
                if (search.results.isEmpty()) Line("Searches go straight to Audius or Radio Browser.")
            }
        }
    }
}

private fun count(n: Int) = if (n == 1) "1 track" else "$n tracks"

@Composable
private fun ListEntry(icon: ImageVector, title: String, detail: String, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable(onClick = onClick).padding(vertical = 6.dp),
    horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically
) {
    IconTile(icon)
    Column(Modifier.weight(1f)) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Line(detail)
    }
}

@Composable
private fun MyMusic(current: Track?, actions: TrackActions, onFiles: () -> Unit) {
    val library by actions.library.state.collectAsState()
    // Null is the overview, "" the favourites: a playlist's name is never empty.
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val name = open
    val list = if (name == "") library.favourites else library.playlists.find { it.name == name }?.tracks
    if (name == null || list == null) {
        ListEntry(Icons.Filled.Favorite, "Favourites", count(library.favourites.size)) { open = "" }
        library.playlists.forEach { p -> ListEntry(Icons.AutoMirrored.Filled.QueueMusic, p.name, count(p.tracks.size)) { open = p.name } }
        ListEntry(Icons.Filled.FolderOpen, "Files on this phone", "Choose what to play", onFiles)
        return
    }
    var deleting by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { open = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "All of my music") }
        Text(name.ifEmpty { "Favourites" }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (name.isNotEmpty()) IconButton(onClick = { deleting = true }) { Icon(Icons.Filled.Delete, "Delete playlist") }
    }
    if (list.isEmpty()) Line(if (name.isEmpty()) "Tap the heart on a song or station to keep it here." else "This playlist is empty.")
    else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { actions.play(list, 0) }) { Text("Play") }
        TextButton(onClick = { actions.play(list.shuffled(), 0) }) { Text("Shuffle") }
        TextButton(onClick = { actions.enqueue(list, false) }) { Text("Add to queue") }
    }
    TrackList(list, current, actions, if (name.isEmpty()) null else { t -> actions.library.change { it.removeFrom(name, t) } })
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Delete $name?") },
        text = { Text("The playlist is removed from this phone. The songs themselves are not.") },
        confirmButton = { TextButton(onClick = { deleting = false; open = null; actions.library.change { it.delete(name) } }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } }
    )
}

private fun clock(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

@Composable
private fun SeekBar(now: NowPlaying, player: MusicPlayer?) {
    var position by remember(now.track) { mutableLongStateOf(player?.positionMs ?: 0) }
    var dragging by remember(now.track) { mutableStateOf<Float?>(null) }
    LaunchedEffect(player, now.track) {
        while (true) {
            position = player?.positionMs ?: 0
            delay(500)
        }
    }
    val shown = dragging?.toLong() ?: position.coerceIn(0, now.durationMs)
    Slider(
        value = shown.toFloat(), valueRange = 0f..now.durationMs.toFloat(),
        onValueChange = { dragging = it },
        onValueChangeFinished = {
            dragging?.let { position = it.toLong(); player?.seekTo(it.toLong()) }
            dragging = null
        },
        modifier = Modifier.semantics { contentDescription = "Position in the song" }
    )
    Row {
        Line(clock(shown))
        Spacer(Modifier.weight(1f))
        Line(clock(now.durationMs))
    }
}

@Composable
fun NowPlayingBar(now: NowPlaying, player: MusicPlayer?, actions: TrackActions, onStop: () -> Unit) {
    val library by actions.library.state.collectAsState()
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                IconTile(if (now.track.live) Icons.Filled.Radio else Icons.Filled.MusicNote, Scheme.primaryContainer, Scheme.onPrimaryContainer, Modifier.size(64.dp))
                Column(Modifier.weight(1f)) {
                    Text(now.track.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    Line(now.error ?: if (now.loading) "Loading\u2026" else now.track.artist)
                }
                val fav = library.isFavourite(now.track)
                IconButton(onClick = { actions.library.change { it.toggleFavourite(now.track) } }) {
                    Icon(if (fav) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, if (fav) "Remove from favourites" else "Add to favourites")
                }
            }
            if (now.durationMs > 0) SeekBar(now, player)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { player?.shuffleRest() }, enabled = now.queue.size - now.index > 2) { Icon(Icons.Filled.Shuffle, "Shuffle what comes next") }
                IconButton(onClick = { player?.skip(-1) }, enabled = now.hasPrevious) { Icon(Icons.Filled.SkipPrevious, "Previous") }
                FilledIconButton(onClick = { player?.setPlaying(!now.playing) }, modifier = Modifier.size(56.dp)) {
                    if (now.playing) Icon(Icons.Filled.Pause, "Pause") else Icon(Icons.Filled.PlayArrow, "Play")
                }
                IconButton(onClick = { player?.skip(1) }, enabled = now.hasNext) { Icon(Icons.Filled.SkipNext, "Next") }
                IconButton(onClick = { player?.setRepeat(Repeat.entries[(now.repeat.ordinal + 1) % Repeat.entries.size]) }) {
                    Icon(
                        if (now.repeat == Repeat.ONE) Icons.Filled.RepeatOne else Icons.Filled.Repeat,
                        when (now.repeat) { Repeat.OFF -> "Repeat is off"; Repeat.ALL -> "Repeating the queue"; Repeat.ONE -> "Repeating this song" },
                        tint = if (now.repeat == Repeat.OFF) Scheme.onSurfaceVariant else Scheme.primary
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { player?.setMuted(!now.muted) }) {
                    Icon(if (now.muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp, null)
                    Text(if (now.muted) "Silent on this phone" else "Heard on this phone", Modifier.padding(start = 8.dp))
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onStop) { Text("Stop") }
            }
        }
    }
}

/** What comes after the current track. */
@Composable
fun QueueCard(now: NowPlaying, player: MusicPlayer?, actions: TrackActions) {
    val rest = now.queue.drop(now.index + 1)
    if (rest.isEmpty()) return
    var limit by remember { mutableIntStateOf(SHORT) }
    Panel {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Up next (${rest.size})", Modifier.weight(1f))
                TextButton(onClick = { actions.adding = now.queue }) { Text("Save queue") }
            }
            rest.take(limit).forEachIndexed { i, t ->
                val at = now.index + 1 + i
                TrackRow(t, false, { player?.jumpTo(at) }) {
                    IconButton(onClick = { player?.remove(at) }) { Icon(Icons.Filled.Close, "Remove ${t.title} from the queue") }
                }
            }
            if (rest.size > limit) TextButton(onClick = { limit += PAGE }) { Text("Show more (${rest.size - limit})") }
        }
    }
}

private const val SHORT = 5

/** Room to leave below what scrolls under a [MiniPlayer]. */
internal val MINI_PLAYER_SPACE = 84.dp

/**
 * The player as a strip that floats at the bottom of a screen while the full one
 * is out of sight. Shows nothing without music. [onOpen] leads to the full player.
 */
@Composable
fun MiniPlayer(modifier: Modifier = Modifier, visible: Boolean = true, onOpen: () -> Unit) {
    val state by SoundShareService.state.collectAsState()
    val music = (state as? SoundShareState.Sharing)?.music
    // Kept while the strip slides away after "Stop", when there is no music any more.
    var last by remember { mutableStateOf(music) }
    if (music != null) last = music
    AnimatedVisibility(visible && music != null, modifier, enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
        // Not across the whole of a wide screen.
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { last?.let { MiniPlayerStrip(it, SoundShareService.controls, onOpen) } }
    }
}

@Composable
private fun MiniPlayerStrip(now: NowPlaying, player: MusicPlayer?, onOpen: () -> Unit) = Surface(
    Modifier.padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 560.dp).fillMaxWidth(),
    shape = MaterialTheme.shapes.medium, color = Scheme.secondaryContainer, contentColor = Scheme.onSurface, shadowElevation = 8.dp
) {
    Column(Modifier.clickable(onClickLabel = "Open the player", onClick = onOpen)) {
        Row(
            Modifier.padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically
        ) {
            IconTile(if (now.track.live) Icons.Filled.Radio else Icons.Filled.MusicNote, Scheme.primaryContainer, Scheme.onPrimaryContainer)
            Column(Modifier.weight(1f)) {
                Text(now.track.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Line(now.error ?: if (now.loading) "Loading\u2026" else now.track.artist)
            }
            Row {
                IconButton(onClick = { player?.setPlaying(!now.playing) }) {
                    if (now.playing) Icon(Icons.Filled.Pause, "Pause") else Icon(Icons.Filled.PlayArrow, "Play")
                }
                IconButton(onClick = { player?.skip(1) }, enabled = now.hasNext) { Icon(Icons.Filled.SkipNext, "Next") }
            }
        }
        if (now.durationMs > 0) {
            var position by remember(now.track) { mutableLongStateOf(player?.positionMs ?: 0) }
            LaunchedEffect(player, now.track, now.playing) {
                position = player?.positionMs ?: 0
                while (now.playing) {
                    delay(1_000)
                    position = player?.positionMs ?: 0
                }
            }
            LinearProgressIndicator(
                progress = { (position.toFloat() / now.durationMs).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(3.dp), trackColor = Scheme.outlineVariant, drawStopIndicator = {}
            )
        }
    }
}
