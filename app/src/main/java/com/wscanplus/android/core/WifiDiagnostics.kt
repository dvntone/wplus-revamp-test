package com.wscanplus.android.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * WifiDiagnostics – real device Wi-Fi scan readiness, hardware capability tier,
 * and per-BSSID timestamp freshness diagnostics (no simulated or fabricated data).
 */
object WifiDiagnostics {

    enum class ScanReadiness(val displayName: String, val actionableHint: String) {
        READY("Ready", "Wi-Fi radio, Location services, and permissions are ready for scanning."),
        WIFI_DISABLED("Wi-Fi Disabled", "Enable Wi-Fi in Android Settings to scan access points."),
        LOCATION_SERVICES_OFF(
            "Location Services Off",
            "Android 9+ requires system Location Services to be enabled for WifiManager.getScanResults()."
        ),
        PERMISSION_DENIED(
            "Location Permission Denied",
            "Grant ACCESS_FINE_LOCATION (and NEARBY_WIFI_DEVICES on Android 13+) to read Wi-Fi scans."
        ),
        WIFI_UNAVAILABLE("Wi-Fi Service Unavailable", "Device does not expose Android WifiManager.")
    }

    enum class CapabilityTier {
        FULL,
        PARTIAL,
        MINIMAL
    }

    data class FreshnessSummary(
        val totalAps: Int,
        val freshCount: Int,
        val staleCount: Int,
        val isAllStale: Boolean
    )

    data class DiagnosticReport(
        val readiness: ScanReadiness,
        val capabilityTier: CapabilityTier,
        val apiLevel: Int,
        val wifiEnabled: Boolean,
        val locationServicesEnabled: Boolean,
        val fineLocationGranted: Boolean,
        val nearbyWifiGranted: Boolean,
        val scanThrottleDisabled: Boolean,
        val supports5Ghz: Boolean,
        val supports6Ghz: Boolean,
        val supportsRtt: Boolean,
        val supportsWifiStandardApi: Boolean,
        val supportsInformationElements: Boolean,
        val supportsSecurityTypesApi: Boolean,
        val warnings: List<String>
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("readiness", readiness.name)
            put("readinessLabel", readiness.displayName)
            put("actionableHint", readiness.actionableHint)
            put("capabilityTier", capabilityTier.name)
            put("apiLevel", apiLevel)
            put("wifiEnabled", wifiEnabled)
            put("locationServicesEnabled", locationServicesEnabled)
            put("fineLocationGranted", fineLocationGranted)
            put("nearbyWifiGranted", nearbyWifiGranted)
            put("scanThrottleDisabled", scanThrottleDisabled)
            put("hardware", JSONObject().apply {
                put("supports5Ghz", supports5Ghz)
                put("supports6Ghz", supports6Ghz)
                put("supportsRtt", supportsRtt)
                put("supportsWifiStandardApi", supportsWifiStandardApi)
                put("supportsInformationElements", supportsInformationElements)
                put("supportsSecurityTypesApi", supportsSecurityTypesApi)
            })
            put("warnings", JSONArray(warnings))
        }
    }

    /**
     * Tracks the last seen boot-relative [ScanResult.timestamp] (in microseconds) per BSSID
     * to detect OS-throttled cached scan batches even when [WifiManager.getScanResults] is non-empty.
     */
    class ScanFreshnessTracker {
        private val lastSeenMicrosByBssid = ConcurrentHashMap<String, Long>()

        fun evaluate(results: List<ScanResult>): FreshnessSummary {
            if (results.isEmpty()) {
                return FreshnessSummary(totalAps = 0, freshCount = 0, staleCount = 0, isAllStale = false)
            }
            var fresh = 0
            var stale = 0
            for (ap in results) {
                val bssid = (ap.BSSID ?: "").lowercase()
                val ts = ap.timestamp
                if (bssid.isBlank() || ts <= 0L) {
                    fresh++
                    continue
                }
                val prev = lastSeenMicrosByBssid.put(bssid, ts)
                if (prev != null && ts <= prev) {
                    stale++
                } else {
                    fresh++
                }
            }
            return FreshnessSummary(
                totalAps = results.size,
                freshCount = fresh,
                staleCount = stale,
                isAllStale = fresh == 0 && stale > 0
            )
        }

        fun evaluateTimestamps(bssidTimestamps: List<Pair<String, Long>>): FreshnessSummary {
            if (bssidTimestamps.isEmpty()) {
                return FreshnessSummary(totalAps = 0, freshCount = 0, staleCount = 0, isAllStale = false)
            }
            var fresh = 0
            var stale = 0
            for ((rawBssid, ts) in bssidTimestamps) {
                val bssid = rawBssid.lowercase()
                if (bssid.isBlank() || ts <= 0L) {
                    fresh++
                    continue
                }
                val prev = lastSeenMicrosByBssid.put(bssid, ts)
                if (prev != null && ts <= prev) {
                    stale++
                } else {
                    fresh++
                }
            }
            return FreshnessSummary(
                totalAps = bssidTimestamps.size,
                freshCount = fresh,
                staleCount = stale,
                isAllStale = fresh == 0 && stale > 0
            )
        }

        fun reset() {
            lastSeenMicrosByBssid.clear()
        }
    }

    /**
     * Checks whether global Android Location Services are enabled (required on Android 9+
     * for [WifiManager.getScanResults] to return non-empty results).
     */
    fun isLocationServicesEnabled(context: Context): Boolean {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (lm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lm.isLocationEnabled
            } else if (lm != null) {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            } else {
                @Suppress("DEPRECATION")
                val mode = Settings.Secure.getInt(
                    context.contentResolver,
                    Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_OFF
                )
                mode != Settings.Secure.LOCATION_MODE_OFF
            }
        } catch (_: Exception) {
            false
        }
    }

    fun checkReadiness(context: Context): ScanReadiness {
        val wm = try {
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        } catch (_: Exception) {
            null
        } ?: return ScanReadiness.WIFI_UNAVAILABLE

        val fineGranted = try {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
        val nearbyGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                    PackageManager.PERMISSION_GRANTED
            } catch (_: Exception) {
                false
            }
        } else {
            true
        }

        return evaluateReadiness(
            wifiAvailable = true,
            wifiEnabled = try { wm.isWifiEnabled } catch (_: Exception) { false },
            locationServicesEnabled = isLocationServicesEnabled(context),
            fineLocationGranted = fineGranted,
            nearbyWifiGranted = nearbyGranted,
            apiLevel = Build.VERSION.SDK_INT
        )
    }

    fun evaluateReadiness(
        wifiAvailable: Boolean,
        wifiEnabled: Boolean,
        locationServicesEnabled: Boolean,
        fineLocationGranted: Boolean,
        nearbyWifiGranted: Boolean = true,
        apiLevel: Int = Build.VERSION.SDK_INT
    ): ScanReadiness {
        if (!wifiAvailable) return ScanReadiness.WIFI_UNAVAILABLE
        if (!fineLocationGranted || (apiLevel >= Build.VERSION_CODES.TIRAMISU && !nearbyWifiGranted)) {
            return ScanReadiness.PERMISSION_DENIED
        }
        if (!wifiEnabled) return ScanReadiness.WIFI_DISABLED
        if (apiLevel >= Build.VERSION_CODES.P && !locationServicesEnabled) {
            return ScanReadiness.LOCATION_SERVICES_OFF
        }
        return ScanReadiness.READY
    }

    fun collect(context: Context): DiagnosticReport {
        val api = Build.VERSION.SDK_INT
        val wm = try {
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        } catch (_: Exception) {
            null
        }
        val wifiEnabled = try { wm?.isWifiEnabled == true } catch (_: Exception) { false }
        val locationEnabled = isLocationServicesEnabled(context)
        val fineGranted = try {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
        val nearbyGranted = if (api >= Build.VERSION_CODES.TIRAMISU) {
            try {
                ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                    PackageManager.PERMISSION_GRANTED
            } catch (_: Exception) {
                false
            }
        } else {
            true
        }
        val throttleDisabled = try {
            SystemStatusChecker.isScanThrottleDisabled(context)
        } catch (_: Exception) {
            false
        }

        val supports5Ghz = try { wm?.is5GHzBandSupported == true } catch (_: Exception) { false }
        val supports6Ghz = if (api >= Build.VERSION_CODES.R && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { wm?.is6GHzBandSupported == true } catch (_: Exception) { false }
        } else false
        val supportsRtt = try {
            context.packageManager?.hasSystemFeature(PackageManager.FEATURE_WIFI_RTT) == true
        } catch (_: Exception) {
            false
        }
        val supportsWifiStandard = api >= Build.VERSION_CODES.R
        val supportsIes = api >= Build.VERSION_CODES.R
        val supportsSecTypes = api >= Build.VERSION_CODES.TIRAMISU

        val readiness = evaluateReadiness(
            wifiAvailable = wm != null,
            wifiEnabled = wifiEnabled,
            locationServicesEnabled = locationEnabled,
            fineLocationGranted = fineGranted,
            nearbyWifiGranted = nearbyGranted,
            apiLevel = api
        )

        val warnings = mutableListOf<String>()
        if (readiness != ScanReadiness.READY) {
            warnings.add("${readiness.displayName}: ${readiness.actionableHint}")
        }
        if (!throttleDisabled) {
            warnings.add("Android Wi-Fi scan throttling is active (max 4 scans per 2 min in foreground).")
        }

        val tier = when {
            readiness == ScanReadiness.READY && supportsIes && supportsSecTypes -> CapabilityTier.FULL
            readiness == ScanReadiness.READY && supportsWifiStandard -> CapabilityTier.PARTIAL
            else -> CapabilityTier.MINIMAL
        }

        return DiagnosticReport(
            readiness = readiness,
            capabilityTier = tier,
            apiLevel = api,
            wifiEnabled = wifiEnabled,
            locationServicesEnabled = locationEnabled,
            fineLocationGranted = fineGranted,
            nearbyWifiGranted = nearbyGranted,
            scanThrottleDisabled = throttleDisabled,
            supports5Ghz = supports5Ghz,
            supports6Ghz = supports6Ghz,
            supportsRtt = supportsRtt,
            supportsWifiStandardApi = supportsWifiStandard,
            supportsInformationElements = supportsIes,
            supportsSecurityTypesApi = supportsSecTypes,
            warnings = warnings
        )
    }
}
