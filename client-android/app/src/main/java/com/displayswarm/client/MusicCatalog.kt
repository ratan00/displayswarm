package com.displayswarm.client

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/** Something the app can play itself: a song, a radio station or a file. */
data class Track(val title: String, val artist: String, val uri: String, val live: Boolean = false)

/**
 * Open music catalogues that let any app search and stream, without an account
 * or key. Searches go from the phone straight to the catalogue.
 */
enum class MusicCatalog(val label: String, val hint: String) {
    /** https://audius.co, whose code and API are open source. */
    AUDIUS("Songs", "Songs and artists on Audius") {
        override fun url(query: String) =
            if (query.isBlank()) "$AUDIUS_API/trending?app_name=$APP&limit=$LIMIT"
            else "$AUDIUS_API/search?query=${enc(query)}&app_name=$APP&limit=$LIMIT"

        override fun parse(json: String): List<Track> = JSONObject(json).getJSONArray("data").objects().mapNotNull { t ->
            val id = t.optString("id")
            // Paid and followers-only tracks refuse to stream; do not offer them.
            val open = t.optBoolean("is_streamable", true) && !t.optBoolean("is_stream_gated") && !t.optBoolean("is_delete")
            if (!ID.matches(id) || !open) null
            else Track(t.optString("title").ifBlank { "Untitled" }, t.optJSONObject("user")?.optString("name").orEmpty(), "$AUDIUS_API/$id/stream?app_name=$APP")
        }
    },

    /** https://www.radio-browser.info, a community list of stations. */
    RADIO("Radio", "Station, style or country") {
        // Plain-http stations are left out: Android blocks them, and rightly.
        private val common get() = "hidebroken=true&is_https=true&order=clickcount&reverse=true&limit=$LIMIT"

        override fun url(query: String) =
            if (query.isBlank()) "$RADIO_API/search?$common" else "$RADIO_API/search?name=${enc(query)}&$common"

        /** Styles and countries are not names: ask for them when the name finds little. */
        override fun more(query: String) =
            if (query.isBlank()) emptyList()
            else listOf("$RADIO_API/search?tag=${enc(query.lowercase())}&$common", "$RADIO_API/search?country=${enc(query)}&$common")

        override fun parse(json: String): List<Track> = JSONArray(json).objects().mapNotNull { s ->
            val uri = s.optString("url_resolved")
            // HLS would need another player module.
            if (!uri.startsWith("https://") || s.optInt("hls") != 0) null
            else {
                val about = listOf(s.optString("country"), s.optString("tags").split(',').take(3).joinToString(", ")).filter { it.isNotBlank() }
                Track(s.optString("name").trim().take(80).ifBlank { "Station" }, about.joinToString(" \u00b7 "), uri, live = true)
            }
        }
    };

    abstract fun url(query: String): String
    protected open fun more(query: String): List<String> = emptyList()

    /** Throws [org.json.JSONException] if the answer is not what the catalogue documents. */
    abstract fun parse(json: String): List<Track>

    /** Blocking. An empty [query] lists what is popular. Throws on a network or format error. */
    fun search(query: String, get: (String) -> String = ::httpGet): List<Track> {
        val q = query.trim()
        val out = LinkedHashMap<String, Track>()
        parse(get(url(q))).forEach { out[it.uri] = it }
        for (u in more(q)) {
            if (out.size >= ENOUGH) break
            parse(get(u)).forEach { out.putIfAbsent(it.uri, it) }
        }
        return out.values.toList()
    }

    companion object {
        private const val APP = "DisplaySwarm"
        private const val LIMIT = 40
        private const val ENOUGH = 10
        private const val AUDIUS_API = "https://api.audius.co/v1/tracks"
        private const val RADIO_API = "https://de1.api.radio-browser.info/json/stations"
        private const val MAX_ANSWER = 8 * 1024 * 1024
        private val ID = Regex("[A-Za-z0-9]{1,32}")

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

        private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

        private fun httpGet(url: String): String {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 8_000
                c.readTimeout = 10_000
                c.setRequestProperty("User-Agent", APP)
                c.setRequestProperty("Accept", "application/json")
                if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
                val out = java.io.ByteArrayOutputStream()
                c.inputStream.use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_ANSWER) throw IOException("answer too large")
                    }
                }
                return out.toString("UTF-8")
            } finally {
                c.disconnect()
            }
        }
    }
}
