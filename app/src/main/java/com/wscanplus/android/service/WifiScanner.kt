package com.wscanplus.android.service

import android.net.wifi.ScanResult
import android.os.Build

/** Common interface for all Wi-Fi scanner backends. */
interface WifiScanner {
    suspend fun scan(): List<ScanResult>
}

/**
 * Compatibility builder to construct standard [ScanResult] instances from
 * raw Linux terminal/root/USB iw/airodump scans.
 */
object ScanResultCompat {
    fun create(
        bssid: String,
        ssid: String,
        level: Int,
        frequency: Int,
        capabilities: String = "[WPA2-PSK-CCMP][ESS]"
    ): ScanResult {
        // The no-arg constructor is public API only from Android 11 (API 30).
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ScanResult()
        } else {
            ScanResult::class.java.getDeclaredConstructor().newInstance()
        }
        return result.apply {
            BSSID = bssid
            SSID = ssid
            this.level = level
            this.frequency = frequency
            this.capabilities = capabilities
        }
    }
}
