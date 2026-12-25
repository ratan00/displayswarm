package com.displayswarm.client

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MusicLibraryTest {
    @get:Rule val dir = TemporaryFolder()

    private val a = Track("A \"quoted\" \u00fc", "One", "https://a/1")
    private val b = Track("B", "", "content://files/2")
    private val radio = Track("R", "Chile", "https://r/3", live = true)

    @Test fun favouritesGoByAddressNewestFirst() {
        val l = Library().toggleFavourite(a).toggleFavourite(b)
        assertEquals(listOf(b, a), l.favourites)
        assertTrue(l.isFavourite(a.copy(title = "renamed")))
        assertEquals(listOf(b), l.toggleFavourite(a.copy(title = "renamed")).favourites)
    }

    @Test fun playlistsGrowWithoutDoublesAndNamesAreTrimmed() {
        val l = Library().addTo(" Party ", listOf(a, a)).addTo("Party", listOf(b, a)).addTo("Other", listOf(a))
        assertEquals(listOf(Playlist("Party", listOf(a, b)), Playlist("Other", listOf(a))), l.playlists)
        assertEquals(listOf(b), l.removeFrom("Party", a).playlists[0].tracks)
        assertEquals(listOf(a), l.removeFrom("Party", a).playlists[1].tracks)
        assertEquals(listOf("Other"), l.delete("Party").playlists.map { it.name })
        assertSame(l, l.addTo("  ", listOf(a)))
        assertEquals(setOf(a.uri, b.uri), l.uris())
    }

    @Test fun everythingSurvivesTheFile() {
        val f = File(dir.root, "music.json")
        val m = MusicLibrary(f)
        m.change { it.toggleFavourite(radio).addTo("P", listOf(a, b)) }
        m.change { it.toggleFavourite(a) }
        m.flush()
        assertEquals(m.state.value, MusicLibrary(f).state.value)
        assertEquals(listOf(a, radio), MusicLibrary(f).state.value.favourites)
        assertFalse(File(f.path + ".tmp").exists())
    }

    @Test fun aBrokenFileIsPutAsideNotOverwritten() {
        val f = File(dir.root, "music.json").apply { writeText("{\"favourites\":[{") }
        val m = MusicLibrary(f)
        assertEquals(Library(), m.state.value)
        m.change { it.toggleFavourite(a) }
        m.flush()
        assertEquals("{\"favourites\":[{", File(f.path + ".bad").readText())
        assertEquals(listOf(a), MusicLibrary(f).state.value.favourites)
    }
}
