package com.wscanplus.android

import com.wscanplus.android.core.EnrichedScanParser
import com.wscanplus.android.core.WifiDiagnostics
import com.wscanplus.android.service.ScanCoordinator
import com.wscanplus.android.service.ScanResultCompat
import com.wscanplus.android.service.WifiScanner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WifiDiagnosticsTest {

    @Test
    fun `evaluateReadiness distinguishes Location Services Off, Wi-Fi Disabled, Permission Denied, and Ready`() {
        assertEquals(
            WifiDiagnostics.ScanReadiness.WIFI_UNAVAILABLE,
            WifiDiagnostics.evaluateReadiness(
                wifiAvailable = false,
                wifiEnabled = false,
                locationServicesEnabled = false,
                fineLocationGranted = true,
                apiLevel = 34
            )
        )
        assertEquals(
            WifiDiagnostics.ScanReadiness.PERMISSION_DENIED,
            WifiDiagnostics.evaluateReadiness(
                wifiAvailable = true,
                wifiEnabled = true,
                locationServicesEnabled = true,
                fineLocationGranted = false,
                apiLevel = 34
            )
        )
        assertEquals(
            WifiDiagnostics.ScanReadiness.PERMISSION_DENIED,
            WifiDiagnostics.evaluateReadiness(
                wifiAvailable = true,
                wifiEnabled = true,
                locationServicesEnabled = true,
                fineLocationGranted = true,
                nearbyWifiGranted = false,
                apiLevel = 33
            )
        )
        assertEquals(
            WifiDiagnostics.ScanReadiness.WIFI_DISABLED,
            WifiDiagnostics.evaluateReadiness(
                wifiAvailable = true,
                wifiEnabled = false,
                locationServicesEnabled = true,
                fineLocationGranted = true,
                nearbyWifiGranted = true,
                apiLevel = 34
            )
        )
        assertEquals(
            WifiDiagnostics.ScanReadiness.LOCATION_SERVICES_OFF,
            WifiDiagnostics.evaluateReadiness(
                wifiAvailable = true,
                wifiEnabled = true,
                locationServicesEnabled = false,
                fineLocationGranted = true,
                nearbyWifiGranted = true,
                apiLevel = 34
            )
        )
        assertEquals(
            WifiDiagnostics.ScanReadiness.READY,
            WifiDiagnostics.evaluateReadiness(
                wifiAvailable = true,
                wifiEnabled = true,
                locationServicesEnabled = true,
                fineLocationGranted = true,
                nearbyWifiGranted = true,
                apiLevel = 34
            )
        )
    }

    @Test
    fun `ScanFreshnessTracker detects fresh batches, throttled unchanged batches, and partial updates`() {
        val tracker = WifiDiagnostics.ScanFreshnessTracker()

        val first = tracker.evaluateTimestamps(
            listOf("AA:BB:CC:DD:EE:01" to 1000L, "AA:BB:CC:DD:EE:02" to 1200L)
        )
        assertEquals(2, first.freshCount)
        assertEquals(0, first.staleCount)
        assertFalse(first.isAllStale)

        // Exact same timestamps -> OS-throttled cached batch
        val throttled = tracker.evaluateTimestamps(
            listOf("aa:bb:cc:dd:ee:01" to 1000L, "AA:BB:CC:DD:EE:02" to 1200L)
        )
        assertEquals(0, throttled.freshCount)
        assertEquals(2, throttled.staleCount)
        assertTrue(throttled.isAllStale)

        // One AP refreshed, one unchanged
        val partial = tracker.evaluateTimestamps(
            listOf("AA:BB:CC:DD:EE:01" to 2500L, "AA:BB:CC:DD:EE:02" to 1200L)
        )
        assertEquals(1, partial.freshCount)
        assertEquals(1, partial.staleCount)
        assertFalse(partial.isAllStale)

        tracker.reset()
        val afterReset = tracker.evaluateTimestamps(listOf("AA:BB:CC:DD:EE:01" to 2500L))
        assertEquals(1, afterReset.freshCount)
        assertFalse(afterReset.isAllStale)
    }

    @Test
    fun `EnrichedScanParser correctly distinguishes OWE, Open, Enterprise, WPA3-SAE, WEP, and IBSS`() {
        val owe = EnrichedScanParser.parseCapabilitiesFlags("[RSN-OWE-CCMP][ESS]")
        assertFalse("OWE Enhanced Open must NOT be flagged as unencrypted open", owe.isOpen)
        assertTrue(owe.isOwe)
        assertTrue(owe.securitySummary.contains("OWE"))

        val open = EnrichedScanParser.parseCapabilitiesFlags("[ESS]")
        assertTrue(open.isOpen)
        assertFalse(open.isOwe)
        assertEquals("Open (Unencrypted)", open.securitySummary)

        val enterprise = EnrichedScanParser.parseCapabilitiesFlags("[WPA2-EAP-CCMP][ESS]")
        assertFalse(enterprise.isOpen)
        assertTrue(enterprise.isEnterprise)
        assertEquals("WPA2-Enterprise", enterprise.securitySummary)

        val wpa3Sae = EnrichedScanParser.parseCapabilitiesFlags("[RSN-SAE-CCMP][ESS]")
        assertTrue(wpa3Sae.isWpa3)
        assertFalse(wpa3Sae.isOpen)

        val adhoc = EnrichedScanParser.parseCapabilitiesFlags("[WEP][IBSS]")
        assertTrue(adhoc.isWep)
        assertTrue(adhoc.isAdHoc)
        assertFalse(adhoc.isOpen)
    }

    @Test
    fun `ScanCoordinator accurately counts 6 GHz access points in LiveSpectrumStats`() = runBlocking {
        val coordinator = ScanCoordinator()
        val triBandScanner = object : WifiScanner {
            override suspend fun scan() = listOf(
                ScanResultCompat.create("11:22:33:44:55:01", "Corp24", -55, 2437),
                ScanResultCompat.create("11:22:33:44:55:02", "Corp5", -50, 5180),
                ScanResultCompat.create("11:22:33:44:55:03", "Corp6E", -48, 6115)
            )
        }

        val res = coordinator.requestInstantScan(null, triBandScanner)
        assertTrue(res.success)
        val stats = coordinator.scanState.value.liveStats
        assertEquals(3, stats.totalAps)
        assertEquals(1, stats.band24Count)
        assertEquals(1, stats.band5Count)
        assertEquals("6 GHz AP must be counted in band6Count", 1, stats.band6Count)
    }
}
