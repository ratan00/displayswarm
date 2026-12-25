package com.displayswarm.client

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Monitor
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/** A PC on the first screen: seen on the network now, paired before, or both. */
data class PcEntry(val host: HostEntry, val saved: KnownHost?, val online: Boolean)

/** One list out of what discovery sees and what was paired: ready ones first, then new ones, then the absent. */
fun pcList(found: List<HostEntry>, known: List<KnownHost>): List<PcEntry> {
    val online = found.map { PcEntry(it, selectKnownHost(known, it.address, it.port, it.idPrefix), true) }
    val seen = online.mapNotNullTo(HashSet()) { it.saved?.fingerprintHex }
    val away = known.filter { it.fingerprintHex !in seen }.sortedByDescending { it.lastSeen }.map {
        // The id makes sure it is this PC that is trusted, whoever has its old address now.
        PcEntry(HostEntry(it.name, it.host, it.port, "saved", it.fingerprintHex.take(16)), it, false)
    }
    return online.sortedBy { it.saved == null } + away
}

private fun isBusy(status: String) = listOf("Connecting", "Securing", "Pairing", "Requesting", "Reconnecting").any { status.startsWith(it) }

/** The first screen: pick a PC, or connect a new one. */
@Composable
fun HomeScreen(state: ClientUiState, actions: ClientActions) {
    var forgetting by remember { mutableStateOf<KnownHost?>(null) }
    var forgettingLast by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    forgetting?.let { k ->
        ForgetDialog("Forget ${k.name}? You will need its code or PIN to pair with it again.", { actions.forgetHost(k) }) { forgetting = null }
    }
    if (forgettingLast) {
        ForgetDialog("Forget the PC this phone has saved for this address? You will need its code or PIN to pair again.", actions::forgetLastPinnedHost) { forgettingLast = false }
    }
    if (typing) AddressDialog(state, actions) { typing = false }

    val pcs = remember(state.hosts, state.knownHosts) { pcList(state.hosts, state.knownHosts) }
    val status: @Composable () -> Unit = { StatusBanner(state.status, actions::disconnect) { forgettingLast = true } }
    val list: @Composable () -> Unit = { PcList(pcs, actions) { forgetting = it } }
    val connect: @Composable () -> Unit = { ConnectNew(state, actions) { typing = true } }

    val sound by SoundShareService.state.collectAsState()
    // So that the last entry can be scrolled clear of the strip.
    val below = if ((sound as? SoundShareState.Sharing)?.music != null) MINI_PLAYER_SPACE else 0.dp

    Surface(Modifier.fillMaxSize(), color = Scheme.background) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            // Each scrolling column holds its own padding, so the content reaches the screen's edge while it moves.
            if (maxWidth >= 600.dp) Column(Modifier.fillMaxSize()) {
                Header(actions, state, Modifier.padding(start = 24.dp, end = 12.dp, top = 12.dp), music = true)
                Row(Modifier.weight(1f)) {
                    Column(
                        Modifier.weight(1.1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 12.dp, top = 8.dp, bottom = 24.dp + below),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) { status(); list() }
                    Column(
                        Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 24.dp, top = 8.dp, bottom = 24.dp + below),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) { connect() }
                }
            } else Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 32.dp + below),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Header(actions, state)
                status()
                list()
                Spacer(Modifier.size(4.dp))
                connect()
                Spacer(Modifier.size(4.dp))
                SectionTitle("Without a PC")
                ActionTile(Icons.Filled.LibraryMusic, "Music and sound", "Play music, here and on other phones", onClick = actions::openSoundShare)
            }
            MiniPlayer(Modifier.align(Alignment.BottomCenter), onOpen = actions::openSoundShare)
        }
    }
}

@Composable
private fun Header(actions: ClientActions, state: ClientUiState, modifier: Modifier = Modifier, music: Boolean = false) =
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Logo()
        Text("DisplaySwarm", Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
        if (music) TextButton(onClick = actions::openSoundShare) {
            Icon(Icons.Filled.LibraryMusic, null)
            Text("Music and sound", Modifier.padding(start = 8.dp))
        }
        IconButton(onClick = { state.settingsOpen = true }) { Icon(Icons.Filled.Settings, "Settings") }
    }

@Composable
private fun StatusBanner(status: String, onCancel: () -> Unit, onForgetLast: () -> Unit) {
    // The resting state needs no words.
    if (status.isBlank() || status == "Disconnected") return
    Surface(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, shape = MaterialTheme.shapes.medium, color = Scheme.secondaryContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (isBusy(status)) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Icon(Icons.Filled.Info, null, Modifier.size(20.dp))
                Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                if (isBusy(status) && !status.startsWith("Requesting")) TextButton(onClick = onCancel) { Text("Cancel") }
            }
            // A reinstalled or different OS on the same PC has a new certificate: offer the way out.
            if (status.contains("certificate changed")) Button(onClick = onForgetLast) { Text("Forget this PC and pair again") }
        }
    }
}

@Composable
private fun PcList(pcs: List<PcEntry>, actions: ClientActions, onForget: (KnownHost) -> Unit) {
    SectionTitle("Your PCs")
    pcs.forEach { pc ->
        ActionTile(
            Icons.Filled.Monitor, pc.host.name,
            when {
                pc.online && pc.saved != null -> "Ready to connect"
                pc.online -> "New. Tap to pair"
                else -> "Not found on this network"
            },
            trailing = {
                if (pc.online) Box(Modifier.size(10.dp).background(if (pc.saved != null) Ready else Scheme.primary, CircleShape))
                pc.saved?.let { k ->
                    var open by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, "More for ${pc.host.name}", tint = Scheme.onSurfaceVariant) }
                        DropdownMenu(open, onDismissRequest = { open = false }) {
                            DropdownMenuItem(text = { Text("${pc.host.address}:${pc.host.port}") }, onClick = {}, enabled = false)
                            DropdownMenuItem(text = { Text("Forget this PC") }, onClick = { open = false; onForget(k) })
                        }
                    }
                }
            }
        ) { actions.connectHost(pc.host) }
    }
    if (pcs.none { it.online }) Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Column {
            Text("Looking for PCs on this Wi-Fi\u2026", style = MaterialTheme.typography.bodyLarge)
            Muted("Start DisplaySwarm on the PC and connect both to the same network.")
        }
    }
}

@Composable
private fun ConnectNew(state: ClientUiState, actions: ClientActions, onType: () -> Unit) {
    SectionTitle("Connect another way")
    ActionTile(Icons.Filled.QrCodeScanner, "Scan pairing code", "The quickest way to add a PC", primary = true, onClick = actions::scanPairingCode)
    ActionTile(
        Icons.Filled.Usb, "USB cable", if (state.usbReady) "Plugged in. Tap to connect" else "Plug this phone into the PC",
        trailing = { if (state.usbReady) Box(Modifier.size(10.dp).background(Ready, CircleShape)) }, onClick = actions::connectUsb
    )
    ActionTile(Icons.Filled.Dns, "Enter an address", "If the PC does not show up", onClick = onType)
}

@Composable
private fun AddressDialog(state: ClientUiState, actions: ClientActions, onClose: () -> Unit) {
    val address = state.manualHost.trim()
    val connect = {
        if (address.isNotEmpty()) {
            onClose()
            actions.connectHost(HostEntry(address, address, 9999, "manual"))
        }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Enter an address") },
        text = {
            OutlinedTextField(
                state.manualHost, { state.manualHost = it }, label = { Text("The PC's IP address") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { connect() })
            )
        },
        confirmButton = { TextButton(onClick = connect, enabled = address.isNotEmpty()) { Text("Connect") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } }
    )
}

@Composable
private fun ForgetDialog(message: String, onForget: () -> Unit, onClose: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text("Forget this PC?") },
    text = { Text(message) },
    confirmButton = { TextButton(onClick = { onClose(); onForget() }) { Text("Forget") } },
    dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } }
)
