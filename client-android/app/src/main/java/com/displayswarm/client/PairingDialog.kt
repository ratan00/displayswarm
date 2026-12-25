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
    /** Asks whether to trust a PC that lets phones in without a PIN. Safe to call from any thread. */
    suspend fun confirmUnprotected(activity: Activity, host: String): Boolean = suspendCancellableCoroutine { cont ->
        activity.runOnUiThread {
            if (activity.isFinishing) {
                cont.resume(false)
                return@runOnUiThread
            }
            val dialog = AlertDialog.Builder(activity)
                .setTitle("This PC did not ask for a PIN")
                .setMessage(
                    "\"$host\" lets any phone connect, so there is no proof that it is your PC. " +
                        "Continue only if you turned on Skip pairing on it. " +
                        "Someone else's PC could receive what you type, copy or say."
                )
                .setPositiveButton("It is my PC") { _, _ -> if (cont.isActive) cont.resume(true) }
                .setNegativeButton("Cancel") { _, _ -> if (cont.isActive) cont.resume(false) }
                .setOnCancelListener { if (cont.isActive) cont.resume(false) }
                .create()
            cont.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
            dialog.show()
        }
    }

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
