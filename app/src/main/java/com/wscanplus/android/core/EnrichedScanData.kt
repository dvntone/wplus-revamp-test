package com.wscanplus.android.core

import android.net.wifi.ScanResult
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * EnrichedScanData – fully extracts every hardware & protocol field from Android [ScanResult]
 * based on the deep-dive specification for wireless threat detection and AVF toolchain ingestion.
 */
data class EnrichedScanResult(
    val ssid: String,
    val bssid: String,
    val levelDbm: Int,
    val frequencyMhz: Int,
    val band: String,
    val channel: Int,
    val timestampMicros: Long,
    val channelWidth: String,
    val centerFreq0: Int,
    val centerFreq1: Int,
    val operatorFriendlyName: String?,
    val venueName: String?,
    val isRttResponder: Boolean,
    val wifiStandard: String,
    val capabilitiesRaw: String,
    val securityTokens: List<String>,
    val securitySummary: String,
    val isWpsEnabled: Boolean,
    val isOpen: Boolean,
    val isWep: Boolean,
    val isWpa3: Boolean,
    val isWpa2: Boolean,
    val countryCode: String?,
    val vendorOuis: List<String>,
    val vendorIdentities: List<String>,
    val rawIeCount: Int,
    val riskScore: Int,
    val riskReasons: List<String>,
    val isOwe: Boolean = false,
    val isEnterprise: Boolean = false,
    val isAdHoc: Boolean = false,
    val securityTypes: List<String> = emptyList(),
    val apMldMacAddress: String? = null,
    val apMloLinkId: Int? = null
) {
    /**
     * Serializes to JSON for forwarding over local socket/MCP to AVF Linux tools (Kismet, Wireshark, etc.)
     */
    fun toJson(): String {
        val ouis = vendorOuis.joinToString("\",\"", "\"", "\"")
        val tokens = securityTokens.joinToString("\",\"", "\"", "\"")
        val reasons = riskReasons.joinToString("\",\"", "\"", "\"")
        val secTypes = securityTypes.joinToString("\",\"", "\"", "\"")
        return """{
            |"ssid":"${escapeJson(ssid)}",
            |"bssid":"$bssid",
            |"level_dbm":$levelDbm,
            |"frequency_mhz":$frequencyMhz,
            |"band":"$band",
            |"channel":$channel,
            |"timestamp_micros":$timestampMicros,
            |"channel_width":"$channelWidth",
            |"center_freq0":$centerFreq0,
            |"center_freq1":$centerFreq1,
            |"is_rtt_responder":$isRttResponder,
            |"wifi_standard":"$wifiStandard",
            |"capabilities":"${escapeJson(capabilitiesRaw)}",
            |"security_tokens":[${if (securityTokens.isEmpty()) "" else tokens}],
            |"security_types":[${if (securityTypes.isEmpty()) "" else secTypes}],
            |"security_summary":"$securitySummary",
            |"is_wps":$isWpsEnabled,
            |"is_open":$isOpen,
            |"is_owe":$isOwe,
            |"is_enterprise":$isEnterprise,
            |"is_adhoc":$isAdHoc,
            |"is_wep":$isWep,
            |"is_wpa3":$isWpa3,
            |"is_wpa2":$isWpa2,
            |"country_code":${countryCode?.let { "\"$it\"" } ?: "null"},
            |"ap_mld_mac":${apMldMacAddress?.let { "\"$it\"" } ?: "null"},
            |"ap_mlo_link_id":${apMloLinkId ?: "null"},
            |"vendor_ouis":[${if (vendorOuis.isEmpty()) "" else ouis}],
            |"vendor_identities":[${if (vendorIdentities.isEmpty()) "" else vendorIdentities.joinToString("\",\"", "\"", "\"")}],
            |"raw_ie_count":$rawIeCount,
            |"risk_score":$riskScore,
            |"risk_reasons":[${if (riskReasons.isEmpty()) "" else reasons}]
        |}""".trimMargin()
    }

    private fun escapeJson(str: String): String {
        return str.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", " ")
            .replace("\r", "")
    }
}

object EnrichedScanParser {

    /**
     * Converts a raw Android [ScanResult] into an [EnrichedScanResult]
     */
    fun parse(scanResult: ScanResult): EnrichedScanResult {
        val ssid = scanResult.SSID ?: ""
        val bssid = scanResult.BSSID ?: "00:00:00:00:00:00"
        val level = scanResult.level
        val freq = scanResult.frequency

        val band = when {
            freq in 2400..2484 -> "2.4 GHz"
            freq in 4900..5900 -> "5 GHz"
            freq in 5925..7125 -> "6 GHz (Wi-Fi 6E/7)"
            else -> "Unknown ($freq MHz)"
        }

        val channel = frequencyToChannel(freq)
        val timestamp = scanResult.timestamp

        val channelWidth = parseChannelWidth(scanResult)
        val centerFreq0 = scanResult.centerFreq0
        val centerFreq1 = scanResult.centerFreq1

        val operatorName = scanResult.operatorFriendlyName?.toString()?.ifBlank { null }
        val venueName = scanResult.venueName?.toString()?.ifBlank { null }

        val isRtt = scanResult.is80211mcResponder

        val standard = parseWifiStandard(scanResult)
        val capabilitiesRaw = scanResult.capabilities ?: ""
        val securityTokens = parseSecurityTokens(capabilitiesRaw)
        val parsedCaps = parseCapabilitiesFlags(capabilitiesRaw)
        val securityTypes = parseApi33SecurityTypes(scanResult)
        val (mldMac, mloLinkId) = parseApi33Mlo(scanResult)

        // Parse Information Elements (IE 221 vendor OUIs, IE 7 country)
        val ieData = parseInformationElements(scanResult)

        // Calculate Threat Risk Score
        val riskReasons = mutableListOf<String>()
        var score = 0

        if (parsedCaps.isOpen) {
            score += 40
            riskReasons.add("Unencrypted open network transmits data in plaintext")
        }
        if (parsedCaps.isWep) {
            score += 65
            riskReasons.add("Obsolete WEP cipher is trivially cracked in minutes")
        }
        if (parsedCaps.isWps) {
            score += 20
            riskReasons.add("WPS enabled - vulnerable to offline PIN brute-force")
        }
        if (parsedCaps.isAdHoc) {
            score += 20
            riskReasons.add("Ad-Hoc (IBSS) peer-to-peer beacon detected")
        }
        if (ssid.isEmpty()) {
            score += 15
            riskReasons.add("Hidden SSID beacon detected")
        }
        if (ieData.countryCode != null && ieData.countryCode != "US" && ieData.countryCode != "US ") {
            riskReasons.add("Foreign regulatory country code: ${ieData.countryCode}")
        }

        return EnrichedScanResult(
            ssid = ssid,
            bssid = bssid,
            levelDbm = level,
            frequencyMhz = freq,
            band = band,
            channel = channel,
            timestampMicros = timestamp,
            channelWidth = channelWidth,
            centerFreq0 = centerFreq0,
            centerFreq1 = centerFreq1,
            operatorFriendlyName = operatorName,
            venueName = venueName,
            isRttResponder = isRtt,
            wifiStandard = standard,
            capabilitiesRaw = capabilitiesRaw,
            securityTokens = securityTokens,
            securitySummary = parsedCaps.securitySummary,
            isWpsEnabled = parsedCaps.isWps,
            isOpen = parsedCaps.isOpen,
            isWep = parsedCaps.isWep,
            isWpa3 = parsedCaps.isWpa3,
            isWpa2 = parsedCaps.isWpa2,
            countryCode = ieData.countryCode,
            vendorOuis = ieData.vendorOuis,
            vendorIdentities = ieData.vendorIdentities,
            rawIeCount = ieData.totalIes,
            riskScore = score.coerceIn(0, 100),
            riskReasons = riskReasons,
            isOwe = parsedCaps.isOwe,
            isEnterprise = parsedCaps.isEnterprise,
            isAdHoc = parsedCaps.isAdHoc,
            securityTypes = securityTypes,
            apMldMacAddress = mldMac,
            apMloLinkId = mloLinkId
        )
    }

    private fun frequencyToChannel(freq: Int): Int {
        return when {
            freq == 2484 -> 14
            freq in 2412..2472 -> (freq - 2407) / 5
            freq in 5170..5825 -> (freq - 5000) / 5
            freq in 5955..7115 -> (freq - 5950) / 5
            else -> 0
        }
    }

    private fun parseChannelWidth(scanResult: ScanResult): String {
        return when (scanResult.channelWidth) {
            ScanResult.CHANNEL_WIDTH_20MHZ -> "20 MHz"
            ScanResult.CHANNEL_WIDTH_40MHZ -> "40 MHz"
            ScanResult.CHANNEL_WIDTH_80MHZ -> "80 MHz"
            ScanResult.CHANNEL_WIDTH_160MHZ -> "160 MHz"
            ScanResult.CHANNEL_WIDTH_80MHZ_PLUS_MHZ -> "80+80 MHz"
            6 -> "320 MHz (Wi-Fi 7)" // CHANNEL_WIDTH_320MHZ added in API 33
            else -> "Default"
        }
    }

    private fun parseWifiStandard(scanResult: ScanResult): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return when (scanResult.wifiStandard) {
                ScanResult.WIFI_STANDARD_11N -> "802.11n (Wi-Fi 4)"
                ScanResult.WIFI_STANDARD_11AC -> "802.11ac (Wi-Fi 5)"
                ScanResult.WIFI_STANDARD_11AX -> "802.11ax (Wi-Fi 6/6E)"
                ScanResult.WIFI_STANDARD_11BE -> "802.11be (Wi-Fi 7)"
                ScanResult.WIFI_STANDARD_LEGACY -> "Legacy (802.11a/b/g)"
                else -> "Standard"
            }
        }
        return "Standard"
    }

    data class ParsedCapabilities(
        val isOpen: Boolean,
        val isOwe: Boolean,
        val isWep: Boolean,
        val isWpa2: Boolean,
        val isWpa3: Boolean,
        val isEnterprise: Boolean,
        val isWps: Boolean,
        val isAdHoc: Boolean,
        val securitySummary: String
    )

    fun parseCapabilitiesFlags(capabilities: String): ParsedCapabilities {
        val upper = capabilities.uppercase()
        val isOwe = upper.contains("OWE")
        val isWep = upper.contains("WEP")
        val isWpa3 = upper.contains("SAE") || upper.contains("WPA3") || upper.contains("EAP_SUITE_B_192")
        val isWpa2 = upper.contains("WPA2") || upper.contains("RSN")
        val isEnterprise = upper.contains("EAP")
        val isWps = upper.contains("WPS")
        val isAdHoc = upper.contains("[IBSS]")
        val isOpen = isNetworkOpen(capabilities)

        val summary = when {
            isOwe -> if (upper.contains("OWE_TRANSITION")) "OWE Transition (Enhanced Open)" else "OWE (Enhanced Open)"
            isOpen -> "Open (Unencrypted)"
            isWep -> "WEP (Insecure)"
            isWpa3 && isEnterprise -> "WPA3-Enterprise"
            isWpa3 && isWpa2 -> "WPA3 / WPA2 Mixed"
            isWpa3 -> "WPA3-SAE"
            isWpa2 && isEnterprise -> "WPA2-Enterprise"
            isWpa2 -> "WPA2-PSK"
            upper.contains("WPA") -> if (isEnterprise) "WPA-Enterprise (Obsolete)" else "WPA-TKIP (Obsolete)"
            else -> capabilities.ifBlank { "Unknown" }
        }

        return ParsedCapabilities(
            isOpen = isOpen,
            isOwe = isOwe,
            isWep = isWep,
            isWpa2 = isWpa2,
            isWpa3 = isWpa3,
            isEnterprise = isEnterprise,
            isWps = isWps,
            isAdHoc = isAdHoc,
            securitySummary = summary
        )
    }

    fun parseSecurityTokens(capabilities: String): List<String> {
        val regex = Regex("\\[(.*?)\\]")
        return regex.findAll(capabilities).map { it.groupValues[1] }.toList()
    }

    fun isNetworkOpen(capabilities: String): Boolean {
        if (capabilities.isBlank()) return true
        val upper = capabilities.uppercase()
        return !upper.contains("WPA") &&
            !upper.contains("WEP") &&
            !upper.contains("SAE") &&
            !upper.contains("EAP") &&
            !upper.contains("RSN") &&
            !upper.contains("OWE") &&
            !upper.contains("WAPI")
    }

    private fun parseApi33SecurityTypes(scanResult: ScanResult): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return emptyList()
        return try {
            scanResult.securityTypes.map { type ->
                when (type) {
                    0 -> "OPEN"
                    1 -> "WEP"
                    2 -> "PSK"
                    3 -> "EAP"
                    4 -> "SAE"
                    5 -> "EAP_WPA3_ENTERPRISE_192_BIT"
                    6 -> "OWE"
                    7 -> "WAPI_PSK"
                    8 -> "WAPI_CERT"
                    9 -> "EAP_WPA3_ENTERPRISE"
                    11 -> "PASSPOINT_R1_R2"
                    12 -> "PASSPOINT_R3"
                    13 -> "DPP"
                    else -> "TYPE_$type"
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun parseApi33Mlo(scanResult: ScanResult): Pair<String?, Int?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null to null
        return try {
            val mldMac = scanResult.apMldMacAddress?.toString()
            val linkId = scanResult.apMloLinkId.takeIf { it >= 0 }
            mldMac to linkId
        } catch (_: Throwable) {
            null to null
        }
    }

    private data class ParsedIes(
        val countryCode: String?,
        val vendorOuis: List<String>,
        val vendorIdentities: List<String>,
        val totalIes: Int
    )

    private fun parseInformationElements(scanResult: ScanResult): ParsedIes {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ParsedIes(null, emptyList(), emptyList(), 0)
        }

        return try {
            val ies = scanResult.informationElements ?: return ParsedIes(null, emptyList(), emptyList(), 0)
            var country: String? = null
            val ouis = mutableListOf<String>()
            val vendors = mutableListOf<String>()

            for (ie in ies) {
                when (ie.id) {
                    7 -> { // Country IE
                        val buffer = ie.bytes.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                        if (buffer.remaining() >= 2) {
                            val c1 = buffer.get().toInt().toChar()
                            val c2 = buffer.get().toInt().toChar()
                            country = "$c1$c2"
                        }
                    }
                    221 -> { // Vendor Specific IE
                        val buffer = ie.bytes.duplicate().order(ByteOrder.BIG_ENDIAN)
                        if (buffer.remaining() >= 3) {
                            val b1 = buffer.get().toInt() and 0xFF
                            val b2 = buffer.get().toInt() and 0xFF
                            val b3 = buffer.get().toInt() and 0xFF
                            val ouiHex = String.format("%02X:%02X:%02X", b1, b2, b3)
                            ouis.add(ouiHex)

                            val vendorName = when (ouiHex) {
                                "00:50:F2" -> "Microsoft (WPS/WMM)"
                                "00:40:96" -> "Cisco Systems"
                                "50:6F:9A" -> "Wi-Fi Alliance"
                                "00:17:F2" -> "Apple Inc."
                                "F8:32:E4" -> "Ubiquiti Networks"
                                "00:03:7F" -> "Atheros / Qualcomm"
                                "00:10:18" -> "Broadcom"
                                "00:0C:E7" -> "Mediatek"
                                else -> "Vendor OUI $ouiHex"
                            }
                            if (!vendors.contains(vendorName)) {
                                vendors.add(vendorName)
                            }
                        }
                    }
                }
            }

            ParsedIes(country, ouis, vendors, ies.size)
        } catch (_: Exception) {
            ParsedIes(null, emptyList(), emptyList(), 0)
        }
    }
}
