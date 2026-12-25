package com.displayswarm.client

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class Playlist(val name: String, val tracks: List<Track>)

/** Favourites and playlists. A track is known by its address; every change gives a new value. */
data class Library(val favourites: List<Track> = emptyList(), val playlists: List<Playlist> = emptyList()) {
    fun isFavourite(t: Track) = favourites.any { it.uri == t.uri }

    /** The newest favourite comes first. */
    fun toggleFavourite(t: Track) =
        copy(favourites = if (isFavourite(t)) favourites.filter { it.uri != t.uri } else listOf(t) + favourites)

    /** Adds [tracks] to the playlist called [name], which is made if there is none. What it already holds is not doubled. */
    fun addTo(name: String, tracks: List<Track>): Library {
        val clean = name.trim().take(MAX_NAME)
        if (clean.isEmpty()) return this
        val old = playlists.find { it.name == clean }
        val new = Playlist(clean, (old?.tracks.orEmpty() + tracks).distinctBy { it.uri })
        return copy(playlists = if (old == null) playlists + new else playlists.map { if (it === old) new else it })
    }

    fun removeFrom(name: String, t: Track) =
        copy(playlists = playlists.map { p -> if (p.name == name) p.copy(tracks = p.tracks.filter { it.uri != t.uri }) else p })

    fun delete(name: String) = copy(playlists = playlists.filter { it.name != name })

    fun uris(): Set<String> = (favourites + playlists.flatMap { it.tracks }).mapTo(HashSet()) { it.uri }

    fun toJson(): String = JSONObject().put("version", 1).put("favourites", array(favourites)).put(
        "playlists", JSONArray().also { a -> playlists.forEach { a.put(JSONObject().put("name", it.name).put("tracks", array(it.tracks))) } }
    ).toString()

    companion object {
        private const val MAX_NAME = 60

        private fun array(tracks: List<Track>) = JSONArray().also { a ->
            tracks.forEach { a.put(JSONObject().put("title", it.title).put("artist", it.artist).put("uri", it.uri).put("live", it.live)) }
        }

        private fun tracks(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it) }.map {
            Track(it.getString("title"), it.optString("artist"), it.getString("uri"), it.optBoolean("live"))
        }

        /** Throws [JSONException] on anything [toJson] did not write. */
        fun parse(json: String): Library {
            val o = JSONObject(json)
            val lists = o.getJSONArray("playlists")
            return Library(
                tracks(o.getJSONArray("favourites")),
                (0 until lists.length()).map { lists.getJSONObject(it) }.map { Playlist(it.getString("name"), tracks(it.getJSONArray("tracks"))) }
            )
        }
    }
}

/** Keeps the [Library] in a file. Changes come from the main thread; writing happens on its own. */
class MusicLibrary(private val file: File) {
    private val mutable = MutableStateFlow(load())
    val state: StateFlow<Library> = mutable
    private val writer = Executors.newSingleThreadExecutor()

    fun change(f: (Library) -> Library) {
        val next = f(mutable.value)
        if (next == mutable.value) return
        mutable.value = next
        writer.execute { save(next) }
    }

    private fun load(): Library = try {
        if (file.exists()) Library.parse(file.readText()) else Library()
    } catch (e: Exception) {
        // Put aside, or the next change would overwrite what may still be rescued.
        Log.w(TAG, "the music library is unreadable", e)
        file.renameTo(File(file.path + ".bad"))
        Library()
    }

    private fun save(l: Library) {
        try {
            // Written beside and moved over, so a crash leaves the old one whole.
            val tmp = File(file.path + ".tmp")
            tmp.writeText(l.toJson())
            if (!tmp.renameTo(file)) throw IOException("cannot replace $file")
        } catch (e: Exception) {
            Log.w(TAG, "the music library was not saved", e)
        }
    }

    /** For tests: waits until every change is in the file. */
    internal fun flush() = writer.submit {}.get()

    companion object {
        private const val TAG = "MusicLibrary"
        private var instance: MusicLibrary? = null

        /** Main thread. */
        fun get(context: Context): MusicLibrary =
            instance ?: MusicLibrary(File(context.applicationContext.filesDir, "music.json")).also { instance = it }
    }
}
