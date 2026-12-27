package com.displayswarm.client

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsScreenTest {
    private val app: Context = RuntimeEnvironment.getApplication()

    /** Today's answer from GitHub, so that the screen does not ask for it. */
    private fun newest(tag: String) = app.getSharedPreferences("displayswarm_update", Context.MODE_PRIVATE).edit()
        .putString("latest", """{"tag":"$tag","url":"https://example.invalid/$tag","at":${System.currentTimeMillis()}}""").commit()

    @Before fun bridge() {
        SettingsBridge.ui = ClientUiState(AppSettings(MapStore()))
        SettingsBridge.actions = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ClientActions::class.java)) { _, _, _ -> null } as ClientActions
    }

    @After fun clear() {
        SettingsBridge.ui = null
        SettingsBridge.actions = null
    }

    private fun texts(v: View): List<TextView> = when (v) {
        is TextView -> listOf(v)
        is ViewGroup -> (0 until v.childCount).flatMap { texts(v.getChildAt(it)) }
        else -> emptyList()
    }

    private fun open() = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()

    private fun SettingsActivity.find(start: String): TextView? {
        repeat(100) {
            ShadowLooper.idleMainLooper()
            texts(window.decorView).firstOrNull { it.text.startsWith(start) }?.let { return it }
            Thread.sleep(20)
        }
        return null
    }

    private fun SettingsActivity.linkBehind(label: String): String? {
        find(label)!!.performClick()
        return shadowOf(this).nextStartedActivity?.dataString
    }

    @Test fun developerLinksOpen() {
        newest("v0.0.1")
        val screen = open()
        assertEquals("https://github.com/ratan00", screen.linkBehind("GitHub"))
        assertEquals("https://www.instagram.com/dev.aratan/", screen.linkBehind("Instagram"))
    }

    @Test fun updatesComeFirstAndLeadToTheDownload() {
        newest("v999.0.0")
        val screen = open()
        assertEquals("https://example.invalid/v999.0.0", screen.linkBehind("Download v999.0.0"))
        val order = texts(screen.window.decorView).map { it.text.toString() }
        assertTrue(order.indexOf("App updates") in 0 until order.indexOf("Screen"))
    }
}
