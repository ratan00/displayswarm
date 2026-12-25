package com.displayswarm.client

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager

/** Keeps the CPU and Wi-Fi awake while a foreground service streams with the screen off. */
class StreamLocks(private val context: Context, private val tag: String) {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lowLatencyLock: WifiManager.WifiLock? = null

    @android.annotation.SuppressLint("WakelockTimeout") // released with the service, however long the user streams
    fun acquire() {
        if (wakeLock == null) {
            wakeLock = context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "displayswarm:$tag").apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "displayswarm:$tag").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        // Android 10+: low-latency mode switches Wi-Fi power save off (and defers
        // scans) while the app is in front. With power save on, the access point
        // holds downstream packets between beacons and audio arrives in bursts;
        // HIGH_PERF alone no longer does this on current Android.
        if (lowLatencyLock == null && Build.VERSION.SDK_INT >= 29) {
            lowLatencyLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "displayswarm:$tag-low-latency").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    fun release() {
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        try { lowLatencyLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
        lowLatencyLock = null
    }
}
