# wscan+ — Build Status & Technical Architecture

> Engine: Native Android Kotlin & Jetpack Compose (`compileSdk 35`, `targetSdk 35`, `minSdk 29`)  
> Package: `com.wscanplus.android`  
> Verification Scope: Local JVM unit + loopback TCP/HTTP integration tests + Python guest daemon loopback smoke test + Debug APK build (`./gradlew`)

---

## Subsystem Verification Matrix

| Subsystem | Status | Evidence / Verification |
|---|---|---|
| **Gradle Wrapper & Debug Build** | **PASS** | Fixed broken `sed` escape in `gradlew`; `./gradlew :app:assembleDebug` (`app/build/outputs/apk/debug/app-debug.apk`) and `compile_applet` succeed |
| **JVM Unit & Loopback Socket Tests** | **PASS** | `./gradlew :app:testDebugUnitTest --rerun-tasks` — **12 suites, 107 tests, 0 failures, 0 errors, 0 skipped** (including live GitHub HTTPS verification with `WSCAN_LIVE_GITHUB_TEST=true`) |
| **GitHub Release Updater (`UpdateChecker`, `UpdateCheckJobService`)** | **PASS (JVM + Live GitHub API)** / **BLOCKED (Device JobScheduler UI)** | Queries `/repos/{owner}/{repo}/releases?per_page=30` (default `dvntone/wplus-revamp-test`, user-configurable & regex-validated); supports **Stable**, **Beta** (`-beta`/`-rc`), **Canary** (`-canary`/`-alpha`), and **Dev** (`-dev`/`-bleeding`/`-nightly`) channels with full SemVer precedence; configurable periodic checks (`Manual`, `6h`, `12h`, `24h`, `7d`) via `JobScheduler` + launch due-check; Play-compliant zero-permission `Intent.ACTION_VIEW` to verified `https://github.com/` release/APK URLs (no `REQUEST_INSTALL_PACKAGES`). Verified via `UpdateCheckerTest` (9/9): loopback mock HTTP server + live HTTPS against `dvntone/wplus-revamp-test` (HTTP 200 -> clean `NO_RELEASES`) and `termux/termux-app` (Stable vs Beta channel selection & `.apk` asset discovery). OS `JobScheduler` background wake-up & notification tap require a physical Android device (`BLOCKED`) |
| **Secret Storage & Token Rotation (`AppPreferences`)** | **PASS** | AES-256-GCM encryption via AndroidKeyStore (fail-closed on Android runtimes), constant-time token comparison (`MessageDigest.isEqual`), `rotateMcpAuthToken()` immediate revocation, `McpPermissionMode` (`READ_ONLY`/`GUARDED`/`FULL`), fail-closed on tampered `enc:v1:` ciphertext (`AppPreferencesTest`: 7/7) |
| **Tailscale & Loopback Remote Session MCP Server (`AgentMcpServer`)** | **PASS (JVM / Loopback)** / **BLOCKED (Live Tailnet)** | Dual-stack wildcard bind in remote mode for Tailscale IPv4 (`100.64.0.0/10`) + IPv6 ULA (`fd7a:115c:a1e0::/48`); Bearer auth on **all** `/mcp` `tools/call`, `/status`, and `/api/*`; enforces `McpPermissionMode` (`READ_ONLY` / `GUARDED` / `FULL`) across MCP & REST; exposes remote session lifecycle (`wscan_session_start`/`list`/`stop`, `/api/sessions*`) & `wscan_wifi_diagnostics` (`/api/wifi/diagnostics`); blocks root/host-shell bypass; redacts inline tokens; rejects `?token=`; caps headers/bodies (`413`/`414`/`431`); strict loopback-only CORS (`AgentMcpServerTest`: 20/20). Live Tailnet peer test requires physical Pixel + Tailscale app (`BLOCKED` in headless container) |
| **Background Persistence (`McpBridgeService`)** | **PARTIAL** | Dedicated `specialUse` ForegroundService registered in `AndroidManifest.xml` and wired into `IntegrationsScreen` (including remote session mode controls, token rotation, and active session stop UI) to keep `AgentMcpServer` alive when backgrounded on Android 14–17. Runtime Doze/background verification requires physical device (`BLOCKED`) |
| **AVF Debian Guest Bridge (`PixelAvfDebianGuest` + `scripts/avf_guest_daemon.py`)** | **PASS (Protocol / Loopback)** / **BLOCKED (Live AVF VM)** | Recognizes `com.android.virtualization.terminal`, enforces single-line command framing, strict `AUTH_OK` handshake, `PING`->`PONG` liveness check, explicit `EXIT_CODE:` trailer, Debian identity verification, strict Termux SSH single-quoting, bounded exponential backoff `--supervise` mode (`1s..16s`, max 5 restarts, 60s healthy reset), atomic `0600` PID/state files, non-symlink `/mnt/shared/Download/wscanplus/token` fallback, and `--install-systemd` unit generator (`PixelAvfDebianGuestTest`: 9/9; `python3 -m py_compile` + live loopback daemon smoke test PASS). Live Pixel 10 Pro XL AVF guest test requires physical device (`BLOCKED`) |
| **Linux Tool Orchestrator & NSD Adapter (`LinuxEnvironmentService`, `TerminalAdapter`)** | **PASS (JVM)** | Constant-time auth gating (`401`), binary allowlist (`pkill` removed, `403`), path-traversal rejection (`400`), POSIX single-quoting of shell-active arguments, proven background PID capture (`$!`), fail-closed probe handling when AVF guest is unverified, and NSD listener leak fix in `AvfVmTerminalAdapter` (`LinuxEnvironmentServiceTest`: 18/18; `TerminalAdapterTest`: 3/3) |
| **Wi-Fi Scanning, Readiness & Enrichment (`WifiDiagnostics`, `EnrichedScanData`, `ScanCoordinator`)** | **PASS (JVM)** / **BLOCKED (Hardware RF)** | Added `WifiDiagnostics` (Android 9+ `LocationManager.isLocationEnabled` readiness guard, capability tier, per-BSSID `ScanResult.timestamp` staleness tracker), fixed OWE Enhanced Open / Enterprise / IBSS classification, added API 33+ `securityTypes` & Wi-Fi 7 MLO extraction, and fixed 6 GHz AP count matching in `ScanCoordinator` (`WifiDiagnosticsTest`: 4/4; `ScanCoordinatorTest`: 5/5; `AttackHeuristicsTest`: 20/20). Live Wi-Fi, USB OTG, Shizuku, and Root hardware scans require a physical device (`BLOCKED`) |
| **CI Workflows (`.github/workflows/`)** | **PARTIAL** | Added `fix/**` push trigger in `android.yml`; guarded missing `windows/` checks in `code-quality.yml` behind explicit `workflow_dispatch` input. Live GitHub Actions execution requires pushing to GitHub (`NOT TESTED` from container) |

---

## Verified Unit & Integration Test Suites

Run via `WSCAN_LIVE_GITHUB_TEST=true ./gradlew :app:testDebugUnitTest --rerun-tasks`:

- `com.wscanplus.android.ScanCoordinatorTest` — 5 tests passed
- `com.wscanplus.android.WifiDiagnosticsTest` — 4 tests passed (readiness states, timestamp staleness tracker, OWE/Enterprise/IBSS parser, 6 GHz spectrum count)
- `com.wscanplus.android.core.AgentMcpServerTest` — 20 tests passed (live loopback HTTP auth, `/status` auth, CORS, query-token rejection, `413` body-cap, activity token redaction, `McpPermissionMode` `READ_ONLY`/`GUARDED`/`FULL` gates, `/api/sessions`, `/api/wifi/diagnostics`, token rotation)
- `com.wscanplus.android.core.AiProviderManagerTest` — 3 tests passed
- `com.wscanplus.android.core.AppPreferencesTest` — 7 tests passed
- `com.wscanplus.android.core.AttackHeuristicsTest` — 20 tests passed
- `com.wscanplus.android.core.AvfModularToolchainTest` — 3 tests passed
- `com.wscanplus.android.core.IntegrationsManagerTest` — 6 tests passed
- `com.wscanplus.android.core.LinuxEnvironmentServiceTest` — 18 tests passed
- `com.wscanplus.android.core.PixelAvfDebianGuestTest` — 9 tests passed (loopback mock daemon `AUTH_OK`, `AUTH_FAILED`, `PING`->`PONG`, truncated-EOF checks)
- `com.wscanplus.android.core.TerminalAdapterTest` — 3 tests passed
- `com.wscanplus.android.core.UpdateCheckerTest` — 9 tests passed (SemVer/pre-release ordering, Stable/Beta/Canary/Dev channel filtering, URL sanitization, repo slug validation, periodic cadence due checks, loopback HTTP server, and live `https://api.github.com` verification)

**Total:** 12 suites, 107 tests, 0 failures, 0 errors, 0 skipped.

---

## Tailscale + AVF Debian End-to-End Setup (Pixel 10 Pro XL / Android 17)

1. **Debian Guest Daemon (inside Android Linux Terminal — `com.android.virtualization.terminal`):**
   - Open **Integrations → AVF Terminal** in `wscan+` and tap **Copy Guest Daemon Setup (Port 8766)** — or run `python3 scripts/avf_guest_daemon.py --supervise` (or `--install-systemd` for persistent user service) with `~/.config/wscanplus/token` mode `0600`.
   - Enable port forwarding for TCP port `8766` in Android Terminal's built-in Port Forwarding settings.
2. **Tailscale Remote MCP Session Bridge (inside `wscan+`):**
   - Connect the Pixel to your Tailnet via the official Tailscale app.
   - Open **Integrations → AI Agent & MCP**, enable **Allow Tailscale Remote Connections**, choose the **Remote Session Permission Mode** (`Read-Only`, `Guarded` default, or `Full Shell`), and tap **Start Server** (runs inside `McpBridgeService` foreground service).
   - Tap **Copy Tailnet MCP** to copy the client JSON (`http://<tailscale-ip>:8080/mcp` + `Authorization: Bearer <token>`). Use **Rotate Auth Token** anytime to immediately revoke existing remote clients.

---

## Build Commands

```bash
# Run full unit & loopback integration test suite
./gradlew :app:testDebugUnitTest --rerun-tasks

# Assemble Debug APK (outputs app/build/outputs/apk/debug/app-debug.apk)
./gradlew :app:assembleDebug

# Syntax-check the Debian guest bridge daemon
python3 -m py_compile scripts/avf_guest_daemon.py
```
