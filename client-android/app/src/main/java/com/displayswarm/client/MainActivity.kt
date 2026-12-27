package com.displayswarm.client

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.ComposeView
import androidx.compose.runtime.LaunchedEffect

/**
 * The single screen: the video SurfaceView, the input overlay above it, and a
 * ComposeView on top that holds every piece of UI (see [ClientUi]). Touches the
 * Compose layer does not use fall through to the overlay.
 */
class MainActivity : AppCompatActivity(), SurfaceHolder.Callback, ClientActions {

    private companion object {
        const val TAG = "DisplaySwarmActivity"
        /** A session that lasted this long starts the retries afresh; one that keeps dying does not. */
        const val STABLE_SESSION_MS = 10_000L
        /** Longer than Android takes for a rotation of its own. */
        const val ORIENTATION_NUDGE_AFTER_MS = 1_500L
        const val ORIENTATION_NUDGE_SPACING_MS = 5_000L
    }

    private lateinit var videoSurface: SurfaceView
    private lateinit var touchOverlay: InputOverlayView
    private lateinit var txtNoVideoHint: TextView

    private lateinit var settings: AppSettings
    private lateinit var ui: ClientUiState

    private var videoDecoder: VideoDecoder? = null
    private var networkClient: NetworkClient? = null
    private var aoaManager: AoaManager? = null
    private var inputManager: InputManager? = null
    private var isSurfaceReady = false

    /** Live TCP session, so a recreated decoder can be re-attached to it. */
    private var tcpSession: ControlSession? = null

    /** Live USB session, for role requests. */
    private var aoaSession: ControlSession? = null

    private fun activeSession(): ControlSession? = aoaSession ?: tcpSession

    // Cache display metrics for consistent use
    private var displayWidth = 0
    private var displayHeight = 0
    private var displayRefreshMhz = 60_000L

    private val main = Handler(Looper.getMainLooper())

    /** The last network target, for auto-reconnect. Null after a USB connection or a user disconnect. */
    private var lastTarget: HostEntry? = null
    private var userDisconnected = true
    private var reconnectPending: Runnable? = null
    /** What the user chose to connect to; [lastTarget] may be the same PC at a newer address. */
    private var chosenTarget: HostEntry? = null
    /** An established session is what automatic retries bring back; a first attempt that fails is not retried. */
    private var hadSession = false
    /** Retries since the last session that held. */
    private var reconnectTries = 0
    private var connectedAtMs = 0L

    /**
     * The wireless feature installs this to take over connecting to a discovered
     * host (pairing, TLS, ...). Return true when it handled the request; the
     * default plain-TCP path is used otherwise.
     */
    var hostConnector: ((HostEntry) -> Boolean)? = null

    /** Replaces the PCs found on the network, for the first screen. Safe from any thread. */
    fun setWifiHosts(hosts: List<HostEntry>) {
        runOnUiThread { ui.updateHosts(hosts) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Session services (audio, clipboard, files, ...): see PhoneServices.
        PhoneServices.install(this, listOf(AudioPlayer(this), MicCapture(this), ClipboardSync(), BatteryReporter(), FileTransfer(this)))
        settings = AppSettings.from(this)
        ui = ClientUiState(settings)
        ControlSession.preferredQuality = settings.videoQuality
        // The foreground-service notification is what keeps audio alive in the background; ask once.
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 6)
        }
        applyKeepScreenOn()
        lifecycleScope.launch {
            wifiHosts.hosts.collect { found ->
                setWifiHosts(found.map { HostEntry(it.name, it.host, it.port, idPrefix = it.idPrefix) })
            }
        }
        lifecycleScope.launch {
            wifiHosts.known.collect { k -> ui.knownHosts = k }
        }
        // A display should light up when it is plugged in, like a real monitor,
        // even if the phone is locked. The activity is shown above the keyguard
        // WITHOUT dismissing it: the phone itself stays locked, only the host's
        // desktop is visible, and leaving the app returns to the lock screen.
        // Without this, an accessory attach on a locked phone starts the activity
        // behind the keyguard, its surface is never created, and the OS freezes
        // the process a minute later.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        hideSystemUI()
        applyOrientationPolicy()

        setContentView(R.layout.activity_main)

        videoSurface = findViewById(R.id.videoSurface)
        touchOverlay = findViewById(R.id.touchOverlay)
        txtNoVideoHint = findViewById(R.id.txtNoVideoHint)
        val shortcutBar = ShortcutBarView.attach(findViewById(R.id.rootContainer), ui, this)
        SettingsBridge.ui = ui
        SettingsBridge.actions = this
        findViewById<ComposeView>(R.id.composeView).setContent {
            LaunchedEffect(ui.settingsOpen, ui.chooserOpen) { overlayClosed() }
            LaunchedEffect(ui.shortcutsOpen, ui.connected) { shortcutBar.visibility = if (ui.shortcutsOpen && ui.connected) View.VISIBLE else View.GONE }
            LaunchedEffect(ui.latchedMeta) { shortcutBar.refresh() }
            LaunchedEffect(ui.settingsOpen) {
                if (ui.settingsOpen) {
                    ui.settingsOpen = false
                    startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                }
            }
            ClientUi(ui, this@MainActivity)
        }
        showRole(RoleState(lastRole()))

        readPanel()
        displayRefreshMhz = requestHighestRefreshRate()

        videoSurface.holder.addCallback(this)

        inputManager = InputManager(
            view = touchOverlay,
            onThreeFingerTap = { runOnUiThread { ui.toolbarOpen = !ui.toolbarOpen } },
            // ONE transport path for every input packet: pointer, stylus, mouse,
            // wheel and key all arrive here. Keyboard support deliberately does
            // not add a second callback, because two paths is how a keystroke
            // ends up being sent twice.
            onPacketReady = { packet ->
                // Send to exactly ONE transport (see the history in git: feeding
                // both doubled the pointer speed on the host).
                // Nothing goes out unless a session is really up: after a drop the
                // last frame stays on screen, and touches on it must not reach
                // a host that is gone (or come back as a burst on reconnect).
                if (activeSession() != null && ui.connected) {
                    when {
                        aoaManager?.isConnected() == true -> aoaManager?.queueInput(packet)
                        else -> networkClient?.queueInput(packet)
                    }
                }
            }
        ).also {
            it.onViewportChanged = { runOnUiThread { applyViewport() } }
            it.onStickyConsumed = { runOnUiThread { ui.latchedMeta = 0 } }
        }
        inputManager?.attach()
        applyInputSettings()

        initAoaManager()
        refreshUsbStatus()

        handleUsbIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (orientationWatch.canDetectOrientation()) orientationWatch.enable()
        refreshUsbStatus()
        wifiHosts.startDiscovery()
        // The user is looking: do not sit out the rest of a wait.
        reconnectPending?.let { main.removeCallbacks(it); main.post(it) }
        // Re-asserting the overlay's focus on resume is what makes a hardware or
        // Bluetooth keyboard work straight after unlocking the phone.
        if (!touchOverlay.hasFocus()) touchOverlay.requestFocus()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val oldW = displayWidth
        val oldH = displayHeight
        readPanel()
        if ((oldW != displayWidth || oldH != displayHeight) && activeSession() != null) sendPanelSize()
    }

    /** The panel size the host was last told about (in the Hello or a Resize). */
    private var panelSentW = 0
    private var panelSentH = 0

    private fun sendPanelSize() {
        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display?.rotation ?: 0 else 0
        panelSentW = displayWidth
        panelSentH = displayHeight
        val (w, h) = VideoDecoder.decodableSize(displayWidth, displayHeight)
        inputManager?.send(
            Wire.Message.Resize(w, h, reportedDensityDpi(), rotation)
        )
    }

    // ---- Panel size, orientation ------------------------------------------

    /**
     * The FULL physical panel. With rotation locked it is normalised to
     * landscape (the activity starts over a portrait keyguard, where the raw
     * metrics would say portrait and the host would encode a sideways stream);
     * unlocked, it follows the current rotation and a change is sent as Resize.
     */
    private fun readPanel() {
        val (panelW, panelH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val real = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(real)
            real.widthPixels to real.heightPixels
        }
        if (settings.rotationLock) {
            displayWidth = maxOf(panelW, panelH)
            displayHeight = minOf(panelW, panelH)
        } else {
            displayWidth = panelW
            displayHeight = panelH
        }
    }

    /**
     * Asks for the panel's fastest mode at its current resolution (a 90 Hz panel often runs at
     * 60 Hz by default) and returns the refresh rate in mHz to report to the host, which can then
     * stream above 60 fps. Android may still pick a lower rate; the app keeps working either way.
     */
    private fun requestHighestRefreshRate(): Long {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 60_000L
        val d = display ?: return 60_000L
        val current = d.mode
        val best = d.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: current
        if (best.modeId != current.modeId) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
        }
        return (best.refreshRate * 1000f).toLong().takeIf { it > 0 } ?: 60_000L
    }

    private fun applyOrientationPolicy() {
        nudgedRotation = null
        requestedOrientation = if (settings.rotationLock) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        }
    }

    // ---- Orientation nudge ------------------------------------------------
    //
    // Android keeps the rotation it started the activity in until the sensor
    // reports a *change*. The USB intent often starts the app over a portrait
    // lock screen or launcher, so a phone already standing in landscape shows
    // a portrait screen sideways (and the host gets a portrait panel) until it
    // is moved. The accelerometer is read here as well: when it has disagreed
    // with the display for longer than a normal rotation takes, that rotation
    // is asked for, and held until the phone is turned again; then the sensor
    // policy is back (Android has a fresh change to act on by then).

    /** Display rotation the accelerometer reading stands for, or null near a boundary. */
    private fun rotationForDegrees(deg: Int): Int? = when (deg) {
        in 0..30, in 330..359 -> Surface.ROTATION_0
        in 60..120 -> Surface.ROTATION_270 // left side up
        in 150..210 -> Surface.ROTATION_180
        in 240..300 -> Surface.ROTATION_90 // right side up
        else -> null
    }

    private fun orientationForRotation(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_90 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        Surface.ROTATION_180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
        Surface.ROTATION_270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    private fun currentRotation(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display?.rotation ?: Surface.ROTATION_0
        else @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation

    /** Since when the sensor has disagreed with the display (0 = it agrees). */
    private var orientationMismatchSinceMs = 0L
    private var lastOrientationNudgeMs = 0L
    /** The rotation a nudge holds, until the phone is turned away from it. */
    private var nudgedRotation: Int? = null

    private val orientationWatch: OrientationEventListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN || settings.rotationLock) {
                    orientationMismatchSinceMs = 0L // flat on a table: nothing to go by
                    return
                }
                val want = rotationForDegrees(deg) ?: return
                val now = SystemClock.elapsedRealtime()
                if (nudgedRotation != null && want != nudgedRotation) {
                    applyOrientationPolicy() // turned again: the sensor policy takes over
                    orientationMismatchSinceMs = 0L
                    return
                }
                if (want == currentRotation()) {
                    orientationMismatchSinceMs = 0L
                    return
                }
                if (orientationMismatchSinceMs == 0L) orientationMismatchSinceMs = now
                if (now - orientationMismatchSinceMs < ORIENTATION_NUDGE_AFTER_MS ||
                    now - lastOrientationNudgeMs < ORIENTATION_NUDGE_SPACING_MS
                ) return
                lastOrientationNudgeMs = now
                orientationMismatchSinceMs = 0L
                Log.i(TAG, "Display stuck at rotation ${currentRotation()} while the phone is at $want; rotating")
                nudgedRotation = want
                requestedOrientation = orientationForRotation(want)
            }
        }
    }

    private fun applyKeepScreenOn() {
        if (settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun applyViewport() {
        val vp = inputManager?.viewport ?: return
        for (v in listOf<View>(videoSurface)) {
            v.pivotX = 0f
            v.pivotY = 0f
            v.scaleX = vp.scale
            v.scaleY = vp.scale
            v.translationX = vp.panX
            v.translationY = vp.panY
        }
        ui.zoomed = !vp.isIdentity
    }

    /** Pushes the settings that the input layer and window depend on. */
    private fun applyInputSettings() {
        val im = inputManager ?: return
        im.palmFilter.enabled = settings.palmRejection
        im.strokePrediction = settings.strokePrediction
        im.penMapping = settings.penMapping
        im.setTouchpadConfig(settings.pointerSpeed, settings.naturalScroll, resources.displayMetrics.density, settings.scrollSpeed)
        im.penSensitivity = settings.penSensitivity
        im.touchSensitivity = settings.touchSensitivity
        // The input pad is a touchpad by definition; the pen role is always direct.
        val role = ui.role.role
        im.touchMode = if (role == Wire.ROLE_INPUT_PAD) TouchMode.TOUCHPAD else ui.touchMode
        im.inputEnabled = role != Wire.ROLE_SOUND_ONLY
        im.localZoom = ui.zoomEnabled && im.touchMode == TouchMode.DIRECT
        im.gestures.viewWidth = touchOverlay.width.toFloat().coerceAtLeast(1f)
        im.gestures.viewHeight = touchOverlay.height.toFloat().coerceAtLeast(1f)
    }

    private fun overlayClosed() {
        if (!ui.settingsOpen && !ui.chooserOpen && ui.connected) touchOverlay.requestFocus()
        hideSystemUI()
    }

    // ---- ClientActions ------------------------------------------------------

    override fun connectHost(host: HostEntry) {
        if (hostConnector?.invoke(host) == true) return
        settings.lastHost = host.address
        connectTcp(host)
    }

    override fun forgetHost(host: KnownHost) {
        wifiHosts.forget(host)
    }

    override fun forgetLastPinnedHost() {
        if (wifiHosts.forgetLastPinned()) ui.status = "Forgot the saved PC. Connect again and enter the PIN to pair."
    }

    override fun connectUsb() {
        if (aoaManager?.findConnectedAccessory() != null) {
            userDisconnected = false
            lastTarget = null
            connectUsbAoa(null)
        } else {
            ui.status = "No USB cable to the PC found. Plug it in and try again."
        }
    }

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text == null) {
            // Back, or no camera permission.
            ui.status = if (result.originalIntent?.hasExtra(Intents.Scan.MISSING_CAMERA_PERMISSION) == true) {
                "Allow the camera to scan the pairing code, or pair with a PIN"
            } else {
                "No pairing code scanned"
            }
            return@registerForActivityResult
        }
        if (SoundLink.parse(text) != null) {
            // Another phone's sound code: this is the wrong scanner for it, but there is no doubt what it is for.
            startActivity(Intent(this, SoundShareActivity::class.java).putExtra(SoundShareActivity.EXTRA_LINK, text))
            return@registerForActivityResult
        }
        val qr = QrPairing.parse(text)
        if (qr == null) {
            ui.status = "That is not a DisplaySwarm pairing code"
            return@registerForActivityResult
        }
        // The scanner covered this activity, so the video surface is gone and is
        // recreated a moment after this result: surfaceCreated() connects then.
        if (isSurfaceReady) connectScanned(qr) else pendingQr = qr
    }

    /** A scanned host waiting for the video surface. */
    private var pendingQr: QrPairing? = null

    /** What discovery saw when the scanner opened; it stops, and forgets, while this activity is covered. */
    private var hostsBeforeScan: List<HostInfo> = emptyList()

    override fun scanPairingCode() {
        hostsBeforeScan = wifiHosts.hosts.value
        scanner.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Point the camera at the pairing code on the PC")
                .setBeepEnabled(false)
        )
    }

    override fun openSoundShare() {
        startActivity(Intent(this, SoundShareActivity::class.java))
    }

    private fun connectScanned(scanned: QrPairing) {
        val qr = withDiscoveredAddress(scanned, hostsBeforeScan)
        // A connection still waiting for a PIN from the same PC must not swallow this one.
        dropNetworkClient()
        connectTcp(HostEntry(qr.hostName, qr.host, qr.port, "QR code"), wifiHosts.securityForQr(qr))
    }

    override fun disconnect() {
        userDisconnected = true
        val waiting = reconnectPending != null
        cancelReconnect()
        disconnect(graceful = true)
        if (waiting) showStatus("Disconnected") // no connection is left to say so
    }

    override fun requestRole(role: Int) {
        activeSession()?.requestRole(role)
    }

    override fun dismissChooser() {
        activeSession()?.dismissRoleChooser()
    }

    override fun toggleKeyboard() {
        keyboardVisible = !keyboardVisible
        inputManager?.setSoftKeyboardEnabled(keyboardVisible)
    }

    /** 160 dpi is 1x, which the host reads as "leave the monitor at 100%". */
    private fun reportedDensityDpi(): Int = if (settings.autoScale) resources.displayMetrics.densityDpi else 160 * settings.hostScale / 100

    private var keyboardVisible = false
    private var sessionServiceOn = false
    /** It says that the app is reconnecting. */
    private var sessionServiceWaiting = false

    override fun setTouchMode(mode: TouchMode) {
        ui.touchMode = mode
        settings.touchMode = mode
        applyInputSettings()
    }

    override fun setZoomEnabled(on: Boolean) {
        ui.zoomEnabled = on
        if (!on) resetZoom()
        applyInputSettings()
    }

    override fun resetZoom() {
        inputManager?.viewport?.reset()
        applyViewport()
    }

    override fun setRotationLock(on: Boolean) {
        ui.rotationLock = on
        settings.rotationLock = on
        applyOrientationPolicy()
    }

    override fun setVideoQuality(quality: Int) {
        ui.videoQuality = quality
        settings.videoQuality = quality
        activeSession()?.setQuality(quality) ?: run { ControlSession.preferredQuality = quality }
    }

    override fun setAudio(on: Boolean) {
        ui.audioOut = on
        settings.audioOut = on
        PhoneServices.announce()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        PhoneServices.announce() // the mic may now be usable
    }

    override fun setMic(on: Boolean) {
        ui.mic = on
        // Also asks for RECORD_AUDIO: without it the mic is never offered.
        AudioSettings.setMicEnabled(this, on, this)
        PhoneServices.announce()
    }

    override fun setLatchedMeta(meta: Int) {
        ui.latchedMeta = meta
        inputManager?.stickyMeta = meta
    }

    override fun sendMessages(messages: List<Wire.Message>) {
        messages.forEach { inputManager?.send(it) }
    }

    override fun settingsChanged() {
        applyKeepScreenOn()
        applyInputSettings()
    }

    // ---- USB --------------------------------------------------------------

    private fun handleUsbIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == SessionService.ACTION_DISCONNECT) {
            disconnect()
            return
        }
        if (UsbManager.ACTION_USB_ACCESSORY_ATTACHED == intent.action) {
            val accessory: UsbAccessory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
            }
            if (accessory != null) {
                userDisconnected = false
                lastTarget = null
                connectUsbAoa(accessory)
            }
        }
    }

    private fun refreshUsbStatus() {
        ui.usbReady = aoaManager?.findConnectedAccessory() != null
    }

    private fun initAoaManager() {
        aoaManager = AoaManager(
            context = this,
            hello = buildHello(),
            videoDecoder = videoDecoder,
            onFrameReceived = { frameType, payload, timestampUs ->
                feedDecoder(frameType, payload, timestampUs)
            },
            onStatusChanged = { status -> runOnUiThread { showStatus(status) } },
            onMetricsUpdated = { metrics -> runOnUiThread { ui.metrics = metrics.toHudString() } },
            onRoleChanged = { state -> runOnUiThread { showRole(state) } },
            onIdentify = { name -> runOnUiThread { showIdentify(name) } },
            onSessionChanged = { session ->
                aoaSession = session
                if (session == null) runOnUiThread { ui.chooserOpen = false }
            }
        )
    }

    // ---- Roles ------------------------------------------------------------

    private fun lastRole(): Int {
        val saved = getSharedPreferences("displayswarm", MODE_PRIVATE).getInt("last_role", Wire.ROLE_MIRROR)
        return if (RoleState.isValid(saved)) saved else Wire.ROLE_MIRROR
    }

    /** Updates the UI, the no-video surface and the remembered role; opens the chooser if the host asks. */
    private fun showRole(state: RoleState) {
        ui.role = state
        txtNoVideoHint.text = RoleState.hint(state.role)
        txtNoVideoHint.visibility = if (state.hasVideo) View.GONE else View.VISIBLE
        // Local zoom is for looking at a mirrored screen; on the other roles the
        // fingers are real multitouch unless the user turns zoom on.
        ui.zoomEnabled = state.role == Wire.ROLE_MIRROR || state.role == Wire.ROLE_MIRROR_WINDOW
        if (!state.hasVideo) resetZoom()
        applyInputSettings()
        if (activeSession() != null) {
            // Remembered for display before the next connect only.
            getSharedPreferences("displayswarm", MODE_PRIVATE).edit().putInt("last_role", state.role).apply()
        }
        if (state.chooserPending) {
            ui.chooserFirst = true
            ui.chooserOpen = true
        } else if (ui.chooserOpen && ui.chooserFirst) {
            ui.chooserOpen = false // the host (or another path) settled the role
        }
    }

    // ---- Connecting -----------------------------------------------------------

    private fun connectUsbAoa(accessory: UsbAccessory?) {
        // NOTE: deliberately does NOT refuse to connect when the decoder is not
        // ready. A SurfaceView's surface is created asynchronously, so the AOA
        // attach broadcast can arrive before `surfaceCreated` runs. Refusing here
        // would drop the only chance to connect (the attach event does not
        // repeat). The decoder self-heals in VideoDecoder once the surface exists.
        if (!ensureDecoderReady()) {
            Log.i(TAG, "Connecting to USB before the video surface exists; decoder will attach later")
        }
        // USB takes over from Wi-Fi: a network session left running alongside
        // made the host replace one with the other every few seconds.
        cancelReconnect()
        lastTarget = null
        dropNetworkClient()
        tcpSession = null
        aoaManager?.setVideoDecoder(videoDecoder)
        aoaManager?.connect(accessory)
    }

    /** Wi-Fi discovery, remembered hosts and pairing (see WifiDiscovery.kt). */
    private val wifiHosts by lazy { WifiHosts(this) }

    /** [scanned]: the one-time security of a scanned pairing code, instead of what is remembered for [host]. */
    private fun connectTcp(host: HostEntry, scanned: NetSecurity? = null, retry: Boolean = false) {
        // Ensure video decoder is ready before connecting, otherwise every frame
        // arrives with nowhere to go and the screen stays black with no error.
        // A retry can run with the app in the background; its surface comes back with the app.
        if (!ensureDecoderReady() && !retry) {
            ui.status = "Video surface not ready yet, try again"
            return
        }
        // A repeat tap while this host's connection is still being set up would
        // drop it and start over, and the host then juggles both.
        val current = lastTarget
        if (networkClient != null && current != null && current.address.trim() == host.address.trim() && current.port == host.port) {
            Log.i(TAG, "Already connecting to ${host.address}; ignoring the repeat")
            return
        }
        cancelReconnect()
        userDisconnected = false
        if (!retry) {
            chosenTarget = host
            hadSession = false
            reconnectTries = 0
        }
        lastTarget = host
        dropNetworkClient()
        networkClient = NetworkClient(
            host = host.address.trim(),
            port = host.port,
            hello = buildHello(),
            onFrameReceived = { frameType, payload, timestampUs ->
                feedDecoder(frameType, payload, timestampUs)
            },
            onStatusChanged = { status -> runOnUiThread { showStatus(status) } },
            onMetricsUpdated = { metrics -> runOnUiThread { ui.metrics = metrics.toHudString() } },
            onSessionChanged = { session ->
                tcpSession = session
                videoDecoder?.listener = session
                if (session == null) runOnUiThread { ui.chooserOpen = false }
            },
            onRoleChanged = { state -> runOnUiThread { showRole(state) } },
            onIdentify = { name -> runOnUiThread { showIdentify(name) } },
            // TLS + pairing, unless the dev switch asks for plain TCP.
            security = if (scanned != null) scanned
            else if (wifiHosts.plainTcpForDev) null
            else wifiHosts.securityFor(
                host.address.trim(), host.port, host.name, host.idPrefix, mayPair = !retry,
                confirmUnprotected = { PairingDialog.confirmUnprotected(this, host.name) }
            ) { hint -> PairingDialog.askPin(this, hint) }
        ).also { it.start() }
    }

    /** Ends the network connection without its last status counting as a drop. */
    private fun dropNetworkClient() {
        val old = networkClient
        networkClient = null
        old?.stop()
    }

    private fun cancelReconnect() {
        reconnectPending?.let { main.removeCallbacks(it) }
        reconnectPending = null
    }

    /**
     * After a session dropped, tries again for about a quarter of an hour, waiting longer each
     * time: a router restart takes minutes. Every other try goes to where discovery last saw the
     * PC, which may have a new address. False if there is nothing (more) to retry.
     */
    private fun scheduleReconnect(): Boolean {
        val chosen = chosenTarget ?: return false
        if (userDisconnected || !hadSession || !settings.autoReconnect || reconnectPending != null) return false
        val delayMs = reconnectDelayMs(reconnectTries) ?: return false
        reconnectTries++
        val r = Runnable {
            reconnectPending = null
            // Never reconnect over Wi-Fi while the cable carries a session.
            if (!userDisconnected && networkClient == null && lastTarget != null && aoaManager?.isConnected() != true) {
                connectTcp(if (reconnectTries % 2 == 1) wifiHosts.latest(chosen) else chosen, retry = true)
            }
        }
        reconnectPending = r
        main.postDelayed(r, delayMs)
        return true
    }

    /** What this phone tells the host about itself in the protocol v2 Hello. */
    private fun buildHello(): Wire.Hello {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            null
        }
        panelSentW = displayWidth
        panelSentH = displayHeight
        val (helloW, helloH) = VideoDecoder.decodableSize(displayWidth, displayHeight)
        return Wire.Hello(
            width = helloW,
            height = helloH,
            refreshMhz = displayRefreshMhz,
            densityDpi = reportedDensityDpi(),
            codecs = Wire.CODEC_H264 or (if (HevcSupport.available(helloW, helloH, displayRefreshMhz)) Wire.CODEC_HEVC else 0),
            // FEATURE_AUDIO_UDP: the host only offers it on network sessions.
            features = Wire.FEATURE_TOUCH or Wire.FEATURE_STYLUS or Wire.FEATURE_KEYBOARD or Wire.FEATURE_AUDIO_UDP or
                PhoneServices.features(),
            maxTouchPoints = 10,
            deviceId = DeviceIdentity.id(this),
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
            appVersion = version ?: "dev"
        )
    }

    private fun feedDecoder(frameType: Int, payload: ByteArray, timestampUs: Long) {
        videoDecoder?.feedNalUnit(
            payload, timestampUs,
            isConfig = (frameType == Wire.FRAME_TYPE_CONFIG),
            isKey = (frameType == Wire.FRAME_TYPE_KEY)
        )
    }

    /** A status that means a network attempt is still under way (not finished, not failed). */
    private fun isTransportBusy(status: String) =
        status.startsWith("Connecting") || status.startsWith("Securing") || status.startsWith("Pairing")

    /** Shows a transport status; the connect screen is up until a session is really established. */
    private val hideIdentify = Runnable { ui.identify = "" }

    /** The PC's Identify button: says which device this is, for a few seconds. */
    private fun showIdentify(name: String) {
        ui.identify = name.ifEmpty { "This device" }
        main.removeCallbacks(hideIdentify)
        main.postDelayed(hideIdentify, 5_000)
    }

    private fun showStatus(status: String) {
        ui.status = status
        val connected = status.startsWith("Connected") || status.startsWith("Waiting") ||
            status.startsWith("Streaming") || status.startsWith("Host capture failed") ||
            status.startsWith("Requesting")
        ui.connected = connected
        if (connected) {
            cancelReconnect()
            hadSession = true
            if (connectedAtMs == 0L) connectedAtMs = SystemClock.elapsedRealtime()
            // The phone may have rotated between the Hello and now (USB starts while the app is launching).
            if ((panelSentW != displayWidth || panelSentH != displayHeight) && activeSession() != null) sendPanelSize()
            // Keep the process (and the host's audio) alive with the app minimised.
            if (!sessionServiceOn || sessionServiceWaiting) {
                sessionServiceOn = true
                sessionServiceWaiting = false
                SessionService.start(this, "Connected to the host \u2013 audio keeps playing in the background")
            }
        } else if (!isTransportBusy(status)) {
            if (connectedAtMs != 0L && SystemClock.elapsedRealtime() - connectedAtMs >= STABLE_SESSION_MS) reconnectTries = 0
            connectedAtMs = 0L
            ui.metrics = ""
            txtNoVideoHint.visibility = View.GONE // nothing to be an input surface for
            ui.toolbarOpen = false
            ui.chooserOpen = false
            val ended = networkClient
            var retrying = false
            if (ended != null && lastTarget != null) {
                networkClient = null // the transport already finished; allow a fresh connect
                retrying = ended.retryable && scheduleReconnect()
            }
            if (retrying) {
                ui.status = "Reconnecting to ${chosenTarget?.name}… ($status)"
                // The service stays, so that Android does not freeze the app between tries.
                if (sessionServiceOn && !sessionServiceWaiting) {
                    sessionServiceWaiting = true
                    SessionService.start(this, "Reconnecting to the PC")
                }
            } else if (sessionServiceOn) {
                sessionServiceOn = false
                sessionServiceWaiting = false
                SessionService.stop(this)
            }
            refreshUsbStatus()
        }
    }

    /**
     * Ensures the VideoDecoder is created and configured with the current display dimensions.
     * Returns false when the SurfaceView has not produced a surface yet.
     */
    private fun ensureDecoderReady(): Boolean {
        val decoder = videoDecoder
        if (decoder == null) {
            Log.w(TAG, "Cannot stream: video surface is not ready yet")
            ui.status = "Waiting for video surface..."
            return false
        }
        if (!decoder.isConfigured()) {
            decoder.configure(displayWidth, displayHeight)
        }
        return true
    }

    /**
     * [graceful] tells the host (BYE) before closing; onDestroy cannot wait for
     * that, so it passes false. The final status text comes from the transport.
     */
    private fun disconnect(graceful: Boolean = true) {
        if (graceful) {
            aoaManager?.disconnectGracefully()
            networkClient?.stopGracefully()
        } else {
            aoaManager?.disconnect()
            networkClient?.stop()
        }
        networkClient = null
        tcpSession = null
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        isSurfaceReady = true
        val existing = videoDecoder
        if (existing == null) {
            videoDecoder = VideoDecoder(holder.surface).apply {
                listener = tcpSession
                configure(displayWidth, displayHeight)
            }
        } else {
            // The surface was recreated (resume, rotation, or a previous release).
            // Re-point the existing decoder; a codec bound to the dead surface
            // fails permanently with "The surface has been released".
            existing.setSurface(holder.surface)
            existing.configure(displayWidth, displayHeight)
        }
        aoaManager?.setVideoDecoder(videoDecoder)

        pendingQr?.let { qr ->
            pendingQr = null
            connectScanned(qr)
            return
        }
        if (aoaManager?.isConnected() == false && aoaManager?.findConnectedAccessory() != null) {
            connectUsbAoa(null)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Deliberately NOT reconfiguring the decoder here. The decoded picture's
        // size comes from the stream (the SPS), not from the surface, and the
        // SurfaceView scales it to fill the view.
        Log.d(TAG, "Surface changed: ${width}x${height} (panel ${displayWidth}x${displayHeight})")
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        isSurfaceReady = false
        aoaManager?.setVideoDecoder(null)
        // Release the decoder entirely rather than re-pointing it: its control
        // executor is shut down by release(), and a new decoder is built in
        // surfaceCreated().
        videoDecoder?.release()
        videoDecoder = null
    }

    private fun hideSystemUI() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
        )
    }

    override fun onPause() {
        super.onPause()
        wifiHosts.stopDiscovery()
        orientationWatch.disable()
        orientationMismatchSinceMs = 0L
    }

    override fun onDestroy() {
        super.onDestroy()
        SettingsBridge.ui = null
        SettingsBridge.actions = null
        SessionService.stop(this)
        userDisconnected = true
        cancelReconnect()
        disconnect(graceful = false)
        aoaManager?.release()
        aoaManager = null
        videoDecoder?.release()
    }
}

/** The wait before automatic retry number [tries] (from 0), or null to give up. */
fun reconnectDelayMs(tries: Int): Long? = when {
    tries < 2 -> 3_000L
    tries < 4 -> 5_000L
    tries < 6 -> 15_000L
    tries < 34 -> 30_000L
    else -> null
}
