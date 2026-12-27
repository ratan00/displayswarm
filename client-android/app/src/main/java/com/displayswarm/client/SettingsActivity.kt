package com.displayswarm.client

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.TextAppearanceSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import kotlin.math.roundToInt

/**
 * The settings screen, built from platform views in a plain [ScrollView] the way
 * Android's own Settings app scrolls (standard fling and overscroll), instead of
 * inside the Compose layer over the video: scrolling there stuttered and jumped.
 *
 * It is a separate, opaque activity: the session activity behind it stops drawing
 * while it is open (the stream resumes with a keyframe on return), which is what
 * keeps the scrolling smooth; a translucent window made the compositor blend the
 * live video under every frame. It reads and writes the same state
 * ([ClientUiState] and [AppSettings]) and calls the same [ClientActions] as the
 * Compose screens, through [SettingsBridge].
 */
class SettingsActivity : AppCompatActivity() {
    private val fg by lazy { getColor(R.color.vm_text) }
    private val muted by lazy { getColor(R.color.vm_text_muted) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val state = SettingsBridge.ui
        val actions = SettingsBridge.actions
        if (state == null || actions == null) {
            finish()
            return
        }
        val s = state.settings
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(96))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.vm_bg))
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            // On a wide screen a switch at the far edge is hard to match with its label.
            val width = minOf(resources.displayMetrics.widthPixels, dp(680))
            addView(page, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        }
        setContentView(FrameLayout(this).apply {
            addView(scroll)
            // Lies over the scrolling view, not in it, so it does not touch how that scrolls.
            addView(ComposeView(context).apply {
                setContent { AppTheme { MiniPlayer { startActivity(android.content.Intent(context, SoundShareActivity::class.java)) } } }
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        })

        page.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(MaterialButton(this@SettingsActivity, null, com.google.android.material.R.attr.materialIconButtonStyle).apply {
                setIconResource(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
                iconTint = ColorStateList.valueOf(fg)
                contentDescription = "Back"
                setOnClickListener { finish() }
            })
            addView(text("Settings", 24f, fg).apply { setPadding(dp(8), 0, 0, 0); ViewCompat.setAccessibilityHeading(this, true) })
        })

        /** Starts a titled card; what follows goes into it. */
        fun section(title: String): LinearLayout {
            page.addView(text(title, 14f, getColor(R.color.vm_accent)).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(16), dp(20), dp(16), dp(8))
                ViewCompat.setAccessibilityHeading(this, true)
            })
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply { setColor(getColor(R.color.vm_surface)); cornerRadius = dp(20).toFloat() }
                setPadding(dp(16), dp(8), dp(16), dp(8))
                page.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        fun percent(v: Float) = "${(v * 100).roundToInt()}%"

        fun LinearLayout.slider(
            label: String, from: Float, to: Float, current: Float, step: Float = 0f,
            shown: (Float) -> String = ::percent, onMove: (Float) -> Unit = {}, onDone: (Float) -> Unit
        ) {
            var value = current.coerceIn(from, to)
            val number = text(shown(value), 14f, muted)
            addView(LinearLayout(this@SettingsActivity).apply {
                setPadding(0, dp(12), 0, 0)
                addView(text(label, 16f, fg), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(number)
            })
            addView(Slider(this@SettingsActivity).apply {
                valueFrom = from
                valueTo = to
                if (step > 0f) stepSize = step
                this.value = value
                contentDescription = label
                setLabelFormatter { shown(it) }
                addOnChangeListener { _, v, fromUser -> if (fromUser) { value = v; number.text = shown(v); onMove(v) } }
                addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                    override fun onStartTrackingTouch(slider: Slider) {}
                    override fun onStopTrackingTouch(slider: Slider) { onDone(value) }
                })
            })
        }

        val updates = section("App updates")
        val current = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (e: Exception) { "?" }
        val updateStatus = text("Version $current", 14f, muted)
        updates.addView(updateStatus.apply { setPadding(0, dp(8), 0, dp(8)) })
        var releasePage = UpdateChecker.RELEASES_PAGE
        val updateButton = themedButton("Check for updates") {}
        fun checkForUpdates(force: Boolean) {
            updateStatus.text = "Version $current, checking for updates\u2026"
            Thread {
                val latest = UpdateChecker.latest(applicationContext, force)
                runOnUiThread {
                    updateStatus.text = when {
                        latest == null -> "Version $current. Could not check for updates."
                        UpdateChecker.isNewer(current, latest.tag) -> "Version $current. Update available: ${latest.tag}"
                        else -> "Version $current. You are up to date."
                    }
                    if (latest != null && UpdateChecker.isNewer(current, latest.tag)) {
                        releasePage = latest.url
                        updateButton.text = "Download ${latest.tag}"
                    }
                }
            }.start()
        }
        updateButton.setOnClickListener {
            if (updateButton.text.startsWith("Download")) {
                openLink(releasePage)
            } else checkForUpdates(force = true)
        }
        updates.addView(updateButton)
        checkForUpdates(force = false)

        section("Screen").apply {
            switchRow("Keep screen on", null, state.keepScreenOn) { state.keepScreenOn = it; s.keepScreenOn = it; actions.settingsChanged() }
            switchRow("Lock rotation", "Stay sideways, whichever way the phone is held", state.rotationLock) { actions.setRotationLock(it) }
            val scale = switchRow("Match this screen's scale", "The PC sizes text for this phone. Applies on the next connection.", state.autoScale) {}
            slider("Scale", 100f, 300f, state.hostScale.toFloat(), step = 25f, shown = { "${it.toInt()}%" }) { state.hostScale = it.toInt(); s.hostScale = it.toInt() }
            val manual = listOf(getChildAt(childCount - 2), getChildAt(childCount - 1))
            // The fixed scale is of use only with the automatic one off.
            fun show(auto: Boolean) = manual.forEach { it.visibility = if (auto) View.GONE else View.VISIBLE }
            show(state.autoScale)
            scale.setOnCheckedChangeListener { _, on -> state.autoScale = on; s.autoScale = on; show(on) }
        }

        section("Connection and quality").apply {
            chips(listOf("Auto", "Maximum", "Balanced", "Data saver"), state.videoQuality) { actions.setVideoQuality(it) }
            summary("Auto follows the link. Maximum is the sharpest and needs a fast one; Data saver is for a weak one.")
            switchRow("Reconnect by itself", "When the link to the PC drops", state.autoReconnect) { state.autoReconnect = it; s.autoReconnect = it }
            switchRow("Show statistics", "Frame rate and delay, over the picture", state.showStats) { state.showStats = it; s.showStats = it }
        }

        section("Sound").apply {
            switchRow("Play the PC's sound here", null, state.audioOut) { actions.setAudio(it) }
            switchRow("Send this microphone to the PC", null, state.mic) { actions.setMic(it) }
            addView(themedButton("Music and sound between phones") { startActivity(android.content.Intent(this@SettingsActivity, SoundShareActivity::class.java)) })
        }

        section("Touch").apply {
            switchRow("Touchpad mode", "Off: fingers act directly on the screen", state.touchMode == TouchMode.TOUCHPAD) {
                actions.setTouchMode(if (it) TouchMode.TOUCHPAD else TouchMode.DIRECT)
            }
            switchRow("Natural scrolling", null, state.naturalScroll) { state.naturalScroll = it; s.naturalScroll = it; actions.settingsChanged() }
            slider("Pointer speed", 0.5f, 2.5f, state.pointerSpeed, onMove = { state.pointerSpeed = it }) { state.pointerSpeed = it; s.pointerSpeed = it; actions.settingsChanged() }
            slider("Scroll speed", 0.5f, 3f, state.scrollSpeed) { state.scrollSpeed = it; s.scrollSpeed = it; actions.settingsChanged() }
            slider("Touch sensitivity", 0.5f, 2f, state.touchSensitivity) { state.touchSensitivity = it; s.touchSensitivity = it; actions.settingsChanged() }
            addView(themedButton("Reset macro buttons") { state.macros = Macro.DEFAULTS; s.macros = Macro.DEFAULTS })
        }

        section("Pen").apply {
            switchRow("Palm rejection", "Ignore fingers while the pen is near", state.palmRejection) {
                state.palmRejection = it; s.palmRejection = it; actions.settingsChanged()
            }
            switchRow("Stroke prediction preview", "Shows a local dot ahead of the pen; nothing predicted is sent", state.strokePrediction) {
                state.strokePrediction = it; s.strokePrediction = it; actions.settingsChanged()
            }
            slider("Pen sensitivity", 0.5f, 2f, state.penSensitivity) { state.penSensitivity = it; s.penSensitivity = it; actions.settingsChanged() }
            val all = PenButtonAction.entries
            addView(text("Barrel button 1", 16f, fg).apply { setPadding(0, dp(8), 0, 0) })
            chips(all.map { it.label }, all.indexOf(state.penButton1)) { state.penButton1 = all[it]; s.penButton1 = all[it]; actions.settingsChanged() }
            addView(text("Barrel button 2", 16f, fg).apply { setPadding(0, dp(8), 0, 0) })
            chips(all.map { it.label }, all.indexOf(state.penButton2)) { state.penButton2 = all[it]; s.penButton2 = all[it]; actions.settingsChanged() }
        }

        section("Developer").apply {
            addView(text("DisplaySwarm is free and open source, made by ARATAN.", 14f, muted).apply { setPadding(0, dp(8), 0, dp(4)) })
            addView(themedButton("GitHub: ratan00") { openLink(DEVELOPER_GITHUB) })
            addView(themedButton("Instagram: @dev.aratan") { openLink(DEVELOPER_INSTAGRAM) })
        }
    }

    private fun openLink(url: String) {
        try {
            startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (e: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "No app can open $url", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun themedButton(label: String, onClick: () -> Unit) =
        MaterialButton(this, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
            text = label
            setTextColor(fg)
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.vm_surface_variant))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
            setOnClickListener { onClick() }
        }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(t: String, sp: Float, color: Int) = TextView(this).apply {
        text = t
        textSize = sp
        setTextColor(color)
    }

    private fun LinearLayout.summary(t: String) {
        addView(text(t, 13f, muted).apply { setPadding(0, dp(4), 0, 0) })
    }

    private fun LinearLayout.switchRow(title: String, summary: String?, checked: Boolean, onChange: (Boolean) -> Unit): MaterialSwitch {
        // One view for label, explanation and switch, so all of it can be tapped and is read out together.
        val row = MaterialSwitch(this@SettingsActivity).apply {
            text = if (summary == null) title else SpannableStringBuilder(title).append("\n").append(
                summary, TextAppearanceSpan(null, 0, sp(13f), ColorStateList.valueOf(muted), null), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            textSize = 16f
            setTextColor(fg)
            minHeight = dp(56)
            switchPadding = dp(16)
            setPadding(0, dp(6), 0, dp(6))
            isChecked = checked
            setOnCheckedChangeListener { _, v -> onChange(v) }
        }
        addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return row
    }

    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics).toInt()

    private fun LinearLayout.chips(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
        val group = ChipGroup(this@SettingsActivity).apply { isSingleSelection = true; isSelectionRequired = true; chipSpacingVertical = 0 }
        labels.forEachIndexed { i, label ->
            group.addView(Chip(this@SettingsActivity).apply {
                id = View.generateViewId()
                text = label
                isCheckable = true
                isChecked = i == selected
                setTextColor(fg)
                chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(getColor(R.color.vm_accent_container), getColor(R.color.vm_surface))
                )
                chipStrokeColor = ColorStateList.valueOf(getColor(R.color.vm_surface_variant))
                chipStrokeWidth = dp(1).toFloat()
                setOnClickListener { onSelect(i) }
            })
        }
        addView(group)
    }
}

internal const val DEVELOPER_GITHUB = "https://github.com/ratan00"
internal const val DEVELOPER_INSTAGRAM = "https://www.instagram.com/dev.aratan/"

/** How [SettingsActivity] reaches the running session's UI state and actions (same process). */
object SettingsBridge {
    var ui: ClientUiState? = null
    var actions: ClientActions? = null
}
