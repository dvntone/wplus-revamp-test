# wscan+ (Wi-Fi Intrusion Detection System for Android)

**wscan+** is an advanced Wi-Fi Intrusion Detection System (WIDS) for Android designed to detect and alert users to common 802.11 wireless attacks including **Evil Twin / Karma**, **Deauthentication floods**, **PMKID sniffing**, and **KRACK** in real time.

## Features

- **Heuristic Intrusion Detection Engine**:
  - **Evil Twin / Karma**: Detects duplicate SSIDs broadcasting from rogue BSSIDs and flags OUI vendor mismatches.
  - **Deauth Flood**: Detects rapid bursts of 802.11 Deauthentication/Disassociation frames.
  - **PMKID Sniffing**: Identifies anomalous EAPOL handshake M1 frames from unassociated client MACs.
  - **KRACK**: Identifies key reinstallation attacks via duplicate EAPOL Message-3 replay counters.
- **Modern Jetpack Compose UI**:
  - Clean Material 3 design with dynamic light/dark theming and edge-to-edge support.
  - Live scan status and recent detection cards with severity indicators.
  - Interactive "Simulate" test trigger to verify heuristics on devices or emulators.
- **Alerts & Data Export**:
  - Local persistence via Room SQLite database.
  - Severity filtering (All / High / Medium).
  - Wireshark-compatible **PCAP** export and standard **CSV** log export.
- **Gemini AI Threat Analysis**:
  - Leverages Google Gemini AI to analyze threat patterns, categorize attack intent, and generate mitigation guidance.
  - Built-in local security audit fallback when offline.
- **Multiple Scanner Backends**:
  - OTG USB Wi-Fi Adapter support.
  - Nexmon monitor mode for supported Broadcom chipsets.
  - Shizuku privileged user-space scanning to bypass OS throttling.
  - Root scanner (`airmon-ng` / `iw dev`).
  - Standard Android Wi-Fi manager scanner.
- **Advanced Terminal & System Integrations**:
  - **Native Pixel AVF Linux Terminal Integration**: Detects Android 17's native AVF Terminal (`com.android.virtualization.terminal` as well as legacy Pixel/AOSP Terminal packages) and communicates strictly with the Debian guest over the authenticated loopback/port-forwarded guest agent (`127.0.0.1:8766`, `scripts/avf_guest_daemon.py`) without ever substituting Android host shell output.
  - **Authenticated Tailscale & Loopback MCP Bridge Server (`McpBridgeService`)**: Embedded JSON-RPC 2.0 MCP server (`AgentMcpServer`) hosted inside a dedicated ForegroundService so remote connections survive backgrounding on Android 14–17. Defaults to `127.0.0.1:8080`, with an opt-in Tailscale remote mode restricted strictly to Tailscale IPv4 (`100.64.0.0/10`), Tailscale IPv6 ULA (`fd7a:115c:a1e0::/48`), and loopback. All `/mcp` `tools/call` operations and `/api/*` endpoints require `Authorization: Bearer <token>` verified in constant time.
  - **REST & MCP Endpoints**: `/mcp` (JSON-RPC 2.0), `/api/terminal` (authenticated guest command runner), `/api/threats` (authenticated live threat JSON feed), `/api/frames/deauth`, `/api/frames/eapol`, and `/health`.
  - **Shizuku Privileged ADB Service**: Elevates commands to ADB UID 2000 without requiring root; triggers privileged non-throttled scans (`cmd wifi start-scan`).
  - **Root Access & Superuser (su)**: Detects Magisk, KernelSU, and APatch; executes elevated commands (`airmon-ng`, `iw dev`, `tcpdump`) for monitor mode and raw capture when explicitly authorized.
  - **Wireless / ADB Debugging**: Manages USB and Wireless Debugging states, with direct shortcuts to developer options.
  - **Interactive Diagnostic Terminal**: Integrated Integrations screen with tabs for AVF Terminal (including one-tap copyable Debian guest daemon setup), AI Agent & MCP (with 7 independent connection state chips), and System Status.
- **Companion Mode & Cloud Sync**:
  - Push scan results to companion desktop relay over LAN/USB.
  - Optional Firebase sync (requires real `google-services.json`).

## Project Structure

```
wscan+/
├── app/
│   ├── src/main/java/com/wscanplus/android/
│   │   ├── core/         # Attack heuristics, Tailscale/AVF/MCP bridge, secrets, AI services
│   │   ├── data/db/      # Room database, ThreatLog entities, DAO
│   │   ├── service/      # McpBridgeService, WifiScanningService, watchdog, scanner backends
│   │   ├── ui/           # Jetpack Compose UI (Screens, Theme, Components)
│   │   ├── MainActivity.kt
│   │   └── WscanPlusApplication.kt
│   ├── src/test/         # JVM unit and loopback TCP/HTTP integration tests
│   └── build.gradle.kts
├── scripts/
│   └── avf_guest_daemon.py  # Zero-dependency Python 3 authenticated Debian guest daemon (port 8766)
├── gradle/
│   └── libs.versions.toml
├── build.gradle.kts
└── settings.gradle.kts
```

## Build & Verify

```bash
# Run unit and loopback socket integration tests
./gradlew :app:testDebugUnitTest --rerun-tasks

# Assemble Debug APK (app/build/outputs/apk/debug/app-debug.apk)
./gradlew :app:assembleDebug

# Verify Debian guest daemon syntax
python3 -m py_compile scripts/avf_guest_daemon.py
```

See `BUILD_STATUS.md` and `KNOWN_ISSUES.md` for verified test evidence, setup steps for Pixel 10 Pro XL (Android 17), and current platform limitations.

