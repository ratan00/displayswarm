package com.displayswarm.client

import android.app.Activity
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** A minimal PIN prompt for pairing; the connect screen may replace it with its own. */
object PairingDialog {
    /** Shows the PIN dialog and returns the entered PIN, or null if cancelled. Safe to call from any thread. */
    suspend fun askPin(activity: Activity, message: String): String? = suspendCancellableCoroutine { cont ->
        activity.runOnUiThread {
            if (activity.isFinishing) {
                cont.resume(null)
                return@runOnUiThread
            }
            val input = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                hint = "6-digit PIN"
                filters = arrayOf(InputFilter.LengthFilter(6))
                gravity = Gravity.CENTER
                textSize = 24f
                letterSpacing = 0.2f
            }
            // A dialog gives a bare view no margin of its own.
            val margin = (24 * activity.resources.displayMetrics.density).toInt()
            val framed = FrameLayout(activity).apply { setPadding(margin, margin / 2, margin, 0); addView(input) }
            val dialog = AlertDialog.Builder(activity)
                .setTitle("Pair with this PC")
                .setMessage(message.ifBlank { "Enter the PIN shown on the PC" })
                .setView(framed)
                .setCancelable(true)
                .setPositiveButton("Pair") { _, _ -> if (cont.isActive) cont.resume(input.text.toString()) }
                .setNegativeButton("Cancel") { _, _ -> if (cont.isActive) cont.resume(null) }
                .setOnCancelListener { if (cont.isActive) cont.resume(null) }
                .create()
            cont.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
            dialog.show()
        }
    }
}
