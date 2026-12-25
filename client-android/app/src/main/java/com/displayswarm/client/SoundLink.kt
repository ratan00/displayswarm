package com.displayswarm.client

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * What the code on the sharing phone carries: where to ask for its sound and the
 * key that encrypts it. The key is made fresh for every share and only travels
 * through the camera, so whoever did not see the code can neither listen nor
 * inject sound.
 */
class SoundLink(val hosts: List<String>, val port: Int, val key: ByteArray, val name: String) {
    fun toUri(): String = PREFIX + "h=" + hosts.joinToString(",") + "&p=$port&k=" + Pairing.toHex(key) +
        "&n=" + URLEncoder.encode(name, "UTF-8")

    companion object {
        private const val PREFIX = "displayswarm://listen?"
        const val KEY_LEN = 32
        private const val MAX_HOSTS = 8
        private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        /** Parses [text], or null if it is not a sound link. Anything can be in a scanned code. */
        fun parse(text: String): SoundLink? {
            val t = text.trim()
            if (!t.startsWith(PREFIX)) return null
            val q = t.removePrefix(PREFIX).split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            // Addresses only: a name would make the scanner's phone look it up.
            val hosts = q["h"].orEmpty().split(',').filter { IPV4.matches(it) && it.split('.').all { n -> n.toInt() <= 255 } }
            if (hosts.isEmpty() || hosts.size > MAX_HOSTS) return null
            val port = q["p"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val key = Pairing.fromHex(q["k"] ?: return null)?.takeIf { it.size == KEY_LEN } ?: return null
            val name = try {
                URLDecoder.decode(q["n"].orEmpty(), "UTF-8")
            } catch (_: IllegalArgumentException) {
                return null
            }
            return SoundLink(hosts, port, key, name.take(60).ifBlank { "the other phone" })
        }
    }
}
