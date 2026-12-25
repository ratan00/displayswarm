package com.displayswarm.client

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The strip shows exactly while the full player does not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MiniPlayerTest {
    @get:Rule val rule = createAndroidComposeRule<SoundShareActivity>()

    private val songs = (1..12).map { Track("Song $it", "Band", "https://x/$it") }

    @Before fun music() {
        SoundShareService.mutableState.value =
            SoundShareState.Sharing(null, music = NowPlaying(songs[0], playing = true, loading = false, queue = songs, hasNext = true))
        rule.waitForIdle()
    }

    @After fun silence() {
        SoundShareService.mutableState.value = SoundShareState.Idle()
    }

    private fun pauseButtons(n: Int) = rule.onAllNodesWithContentDescription("Pause").assertCountEquals(n)

    @Test fun comesWhenThePlayerIsScrolledAwayAndLeadsBackToIt() {
        pauseButtons(1)
        rule.onNodeWithText("Searches go straight to Audius or Radio Browser.").performScrollTo()
        pauseButtons(2)
        val strip = rule.onNode(hasText("Song 1") and hasClickAction())
        strip.assertIsDisplayed()
        strip.performSemanticsAction(SemanticsActions.OnClick)
        pauseButtons(1)
        rule.onNodeWithText("Song 1").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w400dp-h860dp") fun comesOnATallPhoneToo() {
        rule.onNodeWithText("Searches go straight to Audius or Radio Browser.").performScrollTo()
        pauseButtons(2)
    }

    @Test fun goesWithTheMusic() {
        rule.onNodeWithText("Searches go straight to Audius or Radio Browser.").performScrollTo()
        pauseButtons(2)
        SoundShareService.mutableState.value = SoundShareState.Idle()
        pauseButtons(0)
    }
}

/** The settings are platform views, with the strip laid over them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MiniPlayerInSettingsTest {
    @get:Rule(order = 0) val bridge = object : ExternalResource() {
        override fun before() {
            SettingsBridge.ui = ClientUiState(AppSettings(MapStore()))
            SettingsBridge.actions = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ClientActions::class.java)) { _, _, _ -> null } as ClientActions
        }

        override fun after() {
            SettingsBridge.ui = null
            SettingsBridge.actions = null
            SoundShareService.mutableState.value = SoundShareState.Idle()
        }
    }
    @get:Rule(order = 1) val rule = createAndroidComposeRule<SettingsActivity>()

    @Test fun showsOverTheSettings() {
        SoundShareService.mutableState.value =
            SoundShareState.Sharing(null, music = NowPlaying(Track("Song", "Band", "https://x"), playing = true, loading = false))
        rule.onNodeWithText("Song").assertIsDisplayed()
    }
}
