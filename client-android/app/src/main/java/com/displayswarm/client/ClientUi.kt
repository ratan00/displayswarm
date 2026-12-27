package com.displayswarm.client

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AddToQueue
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Monitor
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.ScreenLockRotation
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.WebAsset
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt

/** A host the phone can connect to over the network, for the connect screen. */
/** [idPrefix]: first hex digits of the host certificate fingerprint from discovery, to find an existing pairing when the address changed. */
data class HostEntry(val name: String, val address: String, val port: Int = 9999, val source: String = "Wi-Fi", val idPrefix: String = "")

/**
 * Everything the Compose overlays show. Mutated on the UI thread by
 * [MainActivity]. The wireless agent fills [hosts] (via [updateHosts]) and
 * receives the tap through [ClientActions.connectHost].
 */
class ClientUiState(val settings: AppSettings) {
    var connected by mutableStateOf(false)
    var status by mutableStateOf("Disconnected")
    var metrics by mutableStateOf("")
    /** This device's name on the PC while the PC's Identify button asks for it, else empty. */
    var identify by mutableStateOf("")
    var role by mutableStateOf(RoleState())
    /** A cable to the PC is plugged in. */
    var usbReady by mutableStateOf(false)
    var hosts by mutableStateOf<List<HostEntry>>(emptyList())
    /** PCs this phone is paired with (for the Forget action). */
    var knownHosts by mutableStateOf<List<KnownHost>>(emptyList())
    var manualHost by mutableStateOf(settings.lastHost.takeIf { it.isNotEmpty() && !it.contains(':') } ?: "")

    var toolbarOpen by mutableStateOf(false)
    var toolbarX by mutableStateOf(settings.toolbarX)
    var toolbarY by mutableStateOf(settings.toolbarY)
    var settingsOpen by mutableStateOf(false)
    var shortcutsOpen by mutableStateOf(false)
    var macrosOpen by mutableStateOf(false)
    var chooserOpen by mutableStateOf(false)

    /** True when the chooser is the first-connect prompt, false for the mid-session menu. */
    var chooserFirst by mutableStateOf(false)

    var touchMode by mutableStateOf(settings.touchMode)
    var zoomEnabled by mutableStateOf(false)
    var zoomed by mutableStateOf(false)
    var rotationLock by mutableStateOf(settings.rotationLock)
    var audioOut by mutableStateOf(settings.audioOut)
    var videoQuality by mutableStateOf(settings.videoQuality.coerceAtLeast(0))
    var mic by mutableStateOf(settings.mic)
    var showStats by mutableStateOf(settings.showStats)
    var keepScreenOn by mutableStateOf(settings.keepScreenOn)
    var autoReconnect by mutableStateOf(settings.autoReconnect)
    var palmRejection by mutableStateOf(settings.palmRejection)
    var strokePrediction by mutableStateOf(settings.strokePrediction)
    var autoScale by mutableStateOf(settings.autoScale)
    var hostScale by mutableStateOf(settings.hostScale)
    var naturalScroll by mutableStateOf(settings.naturalScroll)
    var pointerSpeed by mutableStateOf(settings.pointerSpeed)
    var scrollSpeed by mutableStateOf(settings.scrollSpeed)
    var penSensitivity by mutableStateOf(settings.penSensitivity)
    var touchSensitivity by mutableStateOf(settings.touchSensitivity)
    var penButton1 by mutableStateOf(settings.penButton1)
    var penButton2 by mutableStateOf(settings.penButton2)
    var macros by mutableStateOf(settings.macros)

    /** Modifiers latched on the shortcut bar ([Wire.KEY_FLAG_CTRL] etc.). */
    var latchedMeta by mutableStateOf(0)

    /** Replace the list of discovered hosts (call on the UI thread; [MainActivity.setWifiHosts] posts for you). */
    fun updateHosts(list: List<HostEntry>) {
        hosts = list
    }
}

/** What the UI can ask of the app. */
interface ClientActions {
    fun connectHost(host: HostEntry)
    fun connectUsb()
    /** Opens the camera to scan the pairing code the PC shows. */
    fun scanPairingCode()
    /** Opens the phone-to-phone sound screen. */
    fun openSoundShare()
    fun forgetHost(host: KnownHost)
    /** Forgets the PC whose pinned certificate the last connection rejected, so it can be paired again. */
    fun forgetLastPinnedHost()
    fun disconnect()
    fun requestRole(role: Int)
    fun dismissChooser()
    fun toggleKeyboard()
    fun setTouchMode(mode: TouchMode)
    fun setZoomEnabled(on: Boolean)
    fun resetZoom()
    fun setRotationLock(on: Boolean)
    fun setAudio(on: Boolean)
    fun setVideoQuality(quality: Int)
    fun setMic(on: Boolean)
    fun setLatchedMeta(meta: Int)
    fun sendMessages(messages: List<Wire.Message>)
    fun settingsChanged()
}

@Composable
fun ClientUi(state: ClientUiState, actions: ClientActions) = AppTheme {
    Box(Modifier.fillMaxSize()) {
        if (!state.connected) HomeScreen(state, actions)
        else {
            if (state.showStats) StatsHud(state.status, state.metrics, Modifier.align(Alignment.TopStart))
            if (state.role.role == Wire.ROLE_INPUT_PAD || state.macrosOpen) {
                MacroGrid(
                    state,
                    actions,
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(if (state.role.hasVideo) 0.4f else 0.45f)
                )
            }
            // One opener strip, on the side the toolbar was last left on.
            val onRight = state.toolbarX > LocalConfiguration.current.screenWidthDp.dp.value * LocalDensity.current.density / 2f
            EdgeHandle(state, Modifier.align(if (onRight) Alignment.CenterEnd else Alignment.CenterStart), rightEdge = onRight)
            if (state.toolbarOpen) Toolbar(state, actions, Modifier.align(Alignment.TopStart))
        }
        if (state.chooserOpen) RoleChooser(state, actions)
        if (state.connected && state.identify.isNotEmpty()) {
            Text(
                state.identify,
                Modifier.align(Alignment.Center).padding(24.dp)
                    .background(Scheme.primary, RoundedCornerShape(28.dp)).padding(horizontal = 40.dp, vertical = 28.dp),
                fontSize = 40.sp, lineHeight = 48.sp, textAlign = TextAlign.Center, color = Scheme.onPrimary
            )
        }
    }
}

// ---- Role chooser -----------------------------------------------------------

private fun roleIcon(role: Int) = when (role) {
    Wire.ROLE_EXTEND -> Icons.Filled.AddToQueue
    Wire.ROLE_MIRROR_WINDOW -> Icons.Filled.WebAsset
    Wire.ROLE_PHONE_PRIMARY -> Icons.Filled.Smartphone
    Wire.ROLE_TABLET -> Icons.Filled.Draw
    Wire.ROLE_INPUT_PAD -> Icons.Filled.Mouse
    Wire.ROLE_SOUND_ONLY -> Icons.Filled.Headphones
    else -> Icons.Filled.Monitor
}

@Composable
fun RoleChooser(state: ClientUiState, actions: ClientActions) {
    val close = { state.chooserOpen = false; actions.dismissChooser() }
    // Wider than a standard dialog: on a phone held sideways the choices would not fit one below the other.
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(16.dp).widthIn(max = 720.dp), shape = MaterialTheme.shapes.large, color = Scheme.surfaceContainerLow) {
            Column(Modifier.padding(20.dp)) {
                Text(if (state.chooserFirst) "Use this device as\u2026" else "Change role", style = MaterialTheme.typography.titleLarge)
                LazyVerticalGrid(
                    GridCells.Adaptive(240.dp), Modifier.weight(1f, fill = false).padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(RoleState.ALL_ROLES.size) { i ->
                        val r = RoleState.ALL_ROLES[i]
                        val current = !state.chooserFirst && r == state.role.role
                        ActionTile(
                            roleIcon(r), RoleState.label(r), RoleState.description(r), primary = current,
                            trailing = { if (current) Icon(Icons.Filled.Check, "Current role") }
                        ) { state.chooserOpen = false; actions.requestRole(r) }
                    }
                }
                TextButton(onClick = close, modifier = Modifier.align(Alignment.End)) {
                    Text(if (state.chooserFirst) "Keep Mirror" else "Cancel")
                }
            }
        }
    }
}

// ---- HUD --------------------------------------------------------------------

@Composable
fun StatsHud(status: String, metrics: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(12.dp).background(Overlay, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(status, fontSize = 12.sp, color = Color.White)
        if (metrics.isNotEmpty()) Text(metrics, fontSize = 11.sp, color = Scheme.onSurfaceVariant)
    }
}

// ---- Toolbar ----------------------------------------------------------------

@Composable
fun EdgeHandle(state: ClientUiState, modifier: Modifier = Modifier, rightEdge: Boolean = false) {
    // A thin strip on the toolbar's side of the screen: swipe it inwards to open the toolbar where it was left.
    Box(
        modifier
            .fillMaxHeight(0.5f)
            .width(22.dp)
            .pointerInput(rightEdge) {
                detectHorizontalDragGestures { _, dx ->
                    if (if (rightEdge) dx < -6f else dx > 6f) state.toolbarOpen = true
                }
            },
        contentAlignment = if (rightEdge) Alignment.CenterEnd else Alignment.CenterStart
    ) {
        Box(Modifier.width(4.dp).height(56.dp).background(Color(0x55FFFFFF), RoundedCornerShape(2.dp)))
    }
}

@Composable
private fun ToolButton(icon: ImageVector, label: String, checked: Boolean = false, tint: Color = Scheme.onSurface, onClick: () -> Unit) {
    // A little lower than the usual 48dp: with that, "Disconnect" fell off a phone held sideways.
    Box(
        Modifier.size(width = 48.dp, height = 44.dp).padding(2.dp).clip(RoundedCornerShape(12.dp))
            .background(if (checked) Scheme.primaryContainer else Color.Transparent)
            .toggleable(checked, role = Role.Switch) { onClick() },
        contentAlignment = Alignment.Center
    ) { Icon(icon, contentDescription = label, tint = if (checked) Scheme.onPrimaryContainer else tint) }
}

/** Something the toolbar does at once, in words. */
@Composable
private fun ToolText(text: String, color: Color, onClick: () -> Unit) = Box(
    Modifier.size(width = 96.dp, height = 36.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick),
    contentAlignment = Alignment.Center
) { Text(text, color = color, style = MaterialTheme.typography.labelLarge, maxLines = 1) }

@Composable
fun Toolbar(state: ClientUiState, actions: ClientActions, modifier: Modifier = Modifier) {
    // Bounds come from the space ClientUi gives us (the whole immersive window), not the
    // Configuration's screen size, which leaves out the system bars and cutout.
    // The box has no pointer input, so touches outside the toolbar still fall through.
    BoxWithConstraints(modifier.fillMaxSize()) {
        var size by remember { mutableStateOf(IntSize.Zero) }
        val maxX = (constraints.maxWidth - size.width).coerceAtLeast(0).toFloat()
        val maxY = (constraints.maxHeight - size.height).coerceAtLeast(0).toFloat()
        // Unmoved: hug the left edge, vertically centred.
        val x = (if (state.toolbarX < 0f) 0f else state.toolbarX).coerceIn(0f, maxX)
        val y = (if (state.toolbarY < 0f) maxY / 2f else state.toolbarY).coerceIn(0f, maxY)
        // The grip's gesture coroutine outlives recompositions: read the live position and
        // bounds through these, not values captured on the first frame (size was still zero).
        val current by rememberUpdatedState(Offset(x, y))
        val bounds by rememberUpdatedState(Offset(maxX, maxY))
        Surface(
            Modifier.offset { IntOffset(x.roundToInt(), y.roundToInt()) }.onSizeChanged { size = it }.padding(8.dp),
            shape = RoundedCornerShape(24.dp),
            color = Scheme.surfaceContainerLow
        ) {
            Column(Modifier.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                // Grip: drag to put the toolbar anywhere on the screen; the spot is remembered.
                // Outside the scrolling list so the two never fight over a vertical drag, and it
                // follows the finger from the first touch instead of waiting out the touch slop.
                Row {
                    Box(
                        Modifier.size(width = 48.dp, height = 40.dp).pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                down.consume()
                                var pos = current
                                drag(down.id) { change ->
                                    val d = change.positionChange()
                                    change.consume()
                                    pos = Offset((pos.x + d.x).coerceIn(0f, bounds.x), (pos.y + d.y).coerceIn(0f, bounds.y))
                                    state.toolbarX = pos.x
                                    state.toolbarY = pos.y
                                }
                                state.settings.toolbarX = state.toolbarX
                                state.settings.toolbarY = state.toolbarY
                            }
                        },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Filled.DragHandle, "Move toolbar", tint = Scheme.onSurfaceVariant)
                    }
                    ToolButton(Icons.Filled.Close, "Close toolbar", tint = Scheme.onSurfaceVariant) { state.toolbarOpen = false }
                }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    ToolbarButtons(state, actions)
                }
            }
        }
    }
}

/** Two columns, so all of it fits the height of a phone held sideways: input, then picture and sound, then the session. */
@Composable
private fun ToolbarButtons(state: ClientUiState, actions: ClientActions) {
    Row {
        ToolButton(Icons.Filled.Keyboard, "Keyboard") { actions.toggleKeyboard() }
        ToolButton(Icons.Filled.Apps, "Shortcuts", state.shortcutsOpen) { state.shortcutsOpen = !state.shortcutsOpen }
    }
    Row {
        ToolButton(Icons.Filled.Dashboard, "Macro pad", state.macrosOpen) { state.macrosOpen = !state.macrosOpen }
        if (state.touchMode == TouchMode.TOUCHPAD) {
            ToolButton(Icons.Filled.Mouse, "Touchpad mode (tap for direct)", true) { actions.setTouchMode(TouchMode.DIRECT) }
        } else {
            ToolButton(Icons.Filled.TouchApp, "Direct mode (tap for touchpad)") { actions.setTouchMode(TouchMode.TOUCHPAD) }
        }
    }
    ToolDivider()
    Row {
        ToolButton(Icons.Filled.OpenInFull, "Two-finger zoom", state.zoomEnabled) { actions.setZoomEnabled(!state.zoomEnabled) }
        ToolButton(
            if (state.rotationLock) Icons.Filled.ScreenLockRotation else Icons.Filled.ScreenRotation,
            "Rotation lock", state.rotationLock
        ) { actions.setRotationLock(!state.rotationLock) }
    }
    Row {
        ToolButton(if (state.audioOut) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff, "Audio", state.audioOut) {
            actions.setAudio(!state.audioOut)
        }
        ToolButton(if (state.mic) Icons.Filled.Mic else Icons.Filled.MicOff, "Microphone", state.mic) { actions.setMic(!state.mic) }
    }
    if (state.zoomed) ToolText("Reset zoom", Scheme.primary) { actions.resetZoom() }
    ToolDivider()
    Row {
        ToolButton(Icons.Filled.SwapHoriz, "Role") { state.chooserFirst = false; state.chooserOpen = true }
        ToolButton(Icons.Filled.Settings, "Settings") { state.settingsOpen = true }
    }
    ToolText("Disconnect", Scheme.error) { actions.disconnect() }
}

@Composable
private fun ToolDivider() = Box(Modifier.padding(vertical = 2.dp).size(width = 72.dp, height = 1.dp).background(Scheme.outlineVariant))

// ---- Shortcut bar -----------------------------------------------------------

// Copy/Paste/Undo/Alt+Tab/Super live in the macro pad and the modifier chips; only keys they lack are here.
internal val SHORTCUT_KEYS = listOf(
    "Esc" to "esc", "Enter" to "enter", "Tab" to "tab", "Del" to "delete",
    "←" to "left", "↑" to "up", "↓" to "down", "→" to "right"
)

// ---- Macro pad --------------------------------------------------------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MacroGrid(state: ClientUiState, actions: ClientActions, modifier: Modifier = Modifier) {
    var editing by remember { mutableStateOf<Int?>(null) }
    Surface(modifier, color = Overlay, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(96.dp),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(state.macros.size) { i ->
                val m = state.macros[i]
                Box(
                    Modifier
                        .height(64.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Scheme.secondaryContainer)
                        .combinedClickable(
                            onClick = { actions.sendMessages(m.messages()) },
                            onLongClick = { editing = i }
                        ),
                    contentAlignment = Alignment.Center
                ) { Text(m.label, textAlign = TextAlign.Center, fontSize = 14.sp) }
            }
            item {
                Box(
                    Modifier.height(64.dp).clip(RoundedCornerShape(14.dp)).border(1.dp, Scheme.outlineVariant, RoundedCornerShape(14.dp))
                        .clickable { editing = state.macros.size },
                    contentAlignment = Alignment.Center
                ) { Text("+ Add", color = Scheme.primary) }
            }
        }
    }
    editing?.let { idx ->
        val existing = state.macros.getOrNull(idx)
        MacroEditor(
            initial = existing,
            onSave = { m ->
                val list = state.macros.toMutableList()
                if (existing == null) list.add(m) else list[idx] = m
                state.macros = list
                state.settings.macros = list
                editing = null
            },
            onDelete = existing?.let {
                {
                    val list = state.macros.toMutableList().also { l -> l.removeAt(idx) }
                    state.macros = list
                    state.settings.macros = list
                    editing = null
                }
            },
            onCancel = { editing = null }
        )
    }
}

@Composable
private fun MacroEditor(initial: Macro?, onSave: (Macro) -> Unit, onDelete: (() -> Unit)?, onCancel: () -> Unit) {
    var label by remember { mutableStateOf(initial?.label ?: "") }
    var spec by remember { mutableStateOf(initial?.spec ?: "") }
    val macro = Macro(label.trim(), spec.trim())
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(if (initial == null) "New button" else "Edit button") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(label, { label = it }, label = { Text("Label") }, singleLine = true)
                OutlinedTextField(
                    spec, { spec = it }, label = { Text("Keys, e.g. ctrl+shift+t, or text:hello") },
                    singleLine = true, isError = spec.isNotBlank() && macro.messages().isEmpty()
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(macro) }, enabled = macro.isValid) { Text("Save") } },
        dismissButton = {
            Row {
                if (onDelete != null) TextButton(onClick = onDelete) { Text("Delete") }
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
        }
    )
}
