package com.displayswarm.client

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun known(name: String, fp: String, address: String, seen: Long = 1) = KnownHost(name, address, 9999, fp.repeat(32), "00", seen)
    private fun found(name: String, fp: String, address: String) = HostEntry(name, address, 9999, "Wi-Fi", fp.repeat(8))

    private val office = known("Office", "ab", "10.0.0.2")
    private val old = known("Old", "cd", "10.0.0.3", seen = 1)
    private val older = known("Older", "ce", "10.0.0.4", seen = 0)

    @Test fun oneListWithTheReadyOnesFirst() {
        // The office PC has a new address: its certificate id still tells it is the paired one.
        val list = pcList(listOf(found("New", "ef", "10.0.0.9"), found("Office", "ab", "10.0.0.7")), listOf(older, old, office))
        assertEquals(listOf("Office", "New", "Old", "Older"), list.map { it.host.name })
        assertEquals(listOf(true, true, false, false), list.map { it.online })
        assertEquals(listOf(office, null, old, older), list.map { it.saved })
        assertEquals("10.0.0.7", list[0].host.address)
    }

    @Test fun anAbsentPcIsTrustedByItsCertificateNotItsAddress() {
        val gone = pcList(emptyList(), listOf(old)).single().host
        val taken = known("Taken", "aa", old.host)
        assertEquals(old, selectKnownHost(listOf(taken, old), gone.address, gone.port, gone.idPrefix))
        assertEquals(null, selectKnownHost(listOf(taken), gone.address, gone.port, gone.idPrefix))
    }

    private val called = ArrayList<Pair<String, Any?>>()
    private lateinit var state: ClientUiState

    /** Notes every call the screen makes. */
    private val actions = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ClientActions::class.java)) { self, m, args ->
        when (m.name) {
            "equals" -> self === args[0]
            "hashCode" -> 1
            "toString" -> "actions"
            else -> { called += m.name to args?.firstOrNull(); null }
        }
    } as ClientActions

    @Before fun state() {
        state = ClientUiState(AppSettings(MapStore()))
        // With a PC in sight there is no search spinner, whose endless turning would keep the tests waiting.
        state.hosts = listOf(found("Office", "ab", "10.0.0.7"))
        state.knownHosts = listOf(office)
    }

    private fun show() = rule.setContent { ClientUi(state, actions) }

    private fun tap(text: String) {
        rule.onNodeWithText(text).performScrollTo().performClick()
    }

    @Test fun tappingAPcConnectsAndTheMenuForgets() {
        show()
        tap("Office")
        assertEquals(listOf<Pair<String, Any?>>("connectHost" to state.hosts[0]), called)
        called.clear()
        rule.onNodeWithContentDescription("More for Office").performClick()
        rule.onNodeWithText("Forget this PC").performClick()
        assertEquals("asks first", emptyList<Any>(), called)
        rule.onNodeWithText("Forget").performClick()
        assertEquals(listOf<Pair<String, Any?>>("forgetHost" to office), called)
    }

    @Test fun identifyIsShownWhileConnected() {
        state.identify = "Desk phone"
        state.connected = true
        show()
        rule.onNodeWithText("Desk phone").assertIsDisplayed()
        rule.runOnIdle { state.connected = false }
        rule.onNodeWithText("Desk phone").assertDoesNotExist()
    }

    @Test fun theOtherWaysIn() {
        show()
        tap("Scan pairing code")
        tap("USB cable")
        tap("Music and sound")
        assertEquals(listOf("scanPairingCode", "connectUsb", "openSoundShare"), called.map { it.first })
        // The address dialog is not opened: any text field in a dialog keeps this simulation busy for ever.
    }

    @Test fun aChangedCertificateOffersTheWayOut() {
        state.status = "The host's certificate changed"
        show()
        tap("Forget this PC and pair again")
        rule.onNodeWithText("Forget").performClick()
        assertEquals(listOf("forgetLastPinnedHost"), called.map { it.first })
    }

    @Test fun reconnectingCanBeCancelled() {
        state.status = "Reconnecting to Office\u2026 (Disconnected)"
        rule.mainClock.autoAdvance = false // the spinner never rests
        show()
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("Cancel").performClick()
        rule.mainClock.advanceTimeBy(500)
        assertEquals(listOf("disconnect"), called.map { it.first })
    }

    @Test fun saysThatItIsSearching() {
        state.hosts = emptyList()
        rule.mainClock.autoAdvance = false
        show()
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("Looking for PCs on this Wi-Fi\u2026").assertIsDisplayed()
        rule.onNodeWithText("Not found on this network").assertIsDisplayed()
    }
}
