# wscan+ — Known Issues & Status

> Update this file whenever a new issue is discovered or verified fixed.

---

## Status Key
- `[OPEN]` — Active issue, not yet fixed
- `[PARTIAL]` — Code fix implemented and unit-tested; live hardware/CI runtime confirmation still required
- `[FIXED]` — Verified fixed with local test evidence
- `[WONT FIX]` — Hardware/platform limitation

---

## Recently Resolved (Security, Tailscale MCP & AVF Connectivity)

### KI-001 [FIXED] Broken `gradlew` Shell Wrapper Ignored CLI Arguments
- **Affected:** `/gradlew`
- **Root cause:** Stray backslash escape (`\;`) in `save()` caused GNU `sed` to fail and drop all Gradle arguments, silently running `:help` with exit code `0`.
- **Resolution:** Fixed `sed` script syntax; verified `./gradlew :app:testDebugUnitTest --rerun-tasks` executes all 98 tests across 11 suites and `./gradlew :app:assembleDebug` builds the APK.

### KI-002 [FIXED] Unauthenticated `/mcp` Tool Calls, Query-String Token Acceptance & Wildcard/Reflected CORS
- **Affected:** `AgentMcpServer.kt`
- **Root cause:** Several `/mcp` `tools/call` operations bypassed Bearer token checks, URL query strings accepted `?token=`, remote mode reflected arbitrary `Origin` headers, and HTTP parsing used unbounded `BufferedReader`/`CharArray(contentLength)`.
- **Resolution:** Enforced constant-time Bearer token auth on all `/mcp` `tools/call` operations, removed query-string token acceptance, restricted CORS strictly to loopback origins, and replaced HTTP parsing with bounded byte-accurate `BufferedInputStream` reading (`413`/`414`/`431`). Verified by live loopback socket tests in `AgentMcpServerTest`.

### KI-003 [FIXED] Secret Decryption Fallthrough & Legacy Hex Token Corruption
- **Affected:** `AppPreferences.kt`
- **Root cause:** Failed `enc:v1:` decryption fell through to return raw ciphertext, legacy Base64 heuristic decoded 32-char hex tokens as Base64, and AndroidKeyStore failure silently degraded to an ephemeral RAM key on Android runtimes.
- **Resolution:** Fails closed to fallback on decryption error, skips Base64 decoding on hex tokens and known key prefixes, and restricts the ephemeral key fallback strictly to non-Android JVM tests. Verified in `AppPreferencesTest`.

### KI-004 [FIXED] Android 17 AVF Terminal Package Mismatch, Guest Protocol & Supervision Hardening
- **Affected:** `IntegrationsManager.kt`, `LinuxEnvironmentService.kt`, `PixelAvfDebianGuest.kt`, `TerminalAdapter.kt`, `AndroidManifest.xml`, `scripts/avf_guest_daemon.py`
- **Root cause:** Android 17 Pixel AVF Linux Terminal uses package `com.android.virtualization.terminal`; `PixelAvfDebianGuest` previously defaulted `exitCode = 0` on abrupt socket close, lacked explicit `AUTH_OK` / `PING` liveness / single-line validation, `AvfVmTerminalAdapter` leaked `NsdManager.DiscoveryListener` on reconnect, and the guest daemon lacked restart supervision.
- **Resolution:** Prioritized `com.android.virtualization.terminal`, added `PING`->`PONG` liveness, bounded exponential backoff `--supervise` mode, atomic `0600` PID/state files, `--install-systemd` unit generator, non-symlink `/mnt/shared/Download/wscanplus/token` fallback, and NSD listener cleanup. Verified via loopback tests in `PixelAvfDebianGuestTest` and Python daemon smoke test.

### KI-005 [FIXED] Shell Argument Escaping, `pkill` Exposure & Session PID Guessing
- **Affected:** `LinuxEnvironmentService.kt`, `AgentMcpServer.kt`, `IntegrationsScreen.kt`
- **Root cause:** `pkill` remained in `ALLOWED_SECURITY_BINARIES`, `validateAndEscapeArgument` left globs/quotes/tildes unquoted, `startToolSession` guessed PIDs via `ps -C`, and remote MCP clients lacked permission-mode isolation or session lifecycle controls.
- **Resolution:** Removed `pkill`, single-quoted shell-active arguments, captured exact child PID (`$!`), added `McpPermissionMode` (`READ_ONLY` / `GUARDED` / `FULL`), token rotation (`rotateMcpAuthToken`), and remote session MCP/REST/UI controls. Verified in `LinuxEnvironmentServiceTest` and `AgentMcpServerTest`.

### KI-011 [FIXED] Wi-Fi Scan Readiness Blindness, OWE Misclassification & 6 GHz Count Bug
- **Affected:** `WifiDiagnostics.kt`, `EnrichedScanData.kt`, `StandardWifiScanner.kt`, `ScanCoordinator.kt`
- **Root cause:** `StandardWifiScanner` did not check Android 9+ global `LocationManager.isLocationEnabled()` (causing silent empty scan results mislabeled as throttling), `EnrichedScanParser` flagged OWE Enhanced Open as unencrypted open and lacked API 33+ `securityTypes`/MLO fields, and `ScanCoordinator` compared `band == "6 GHz"` against `"6 GHz (Wi-Fi 6E/7)"` (always counting 0).
- **Resolution:** Added `WifiDiagnostics` (readiness guard, capability tier, per-BSSID `ScanResult.timestamp` staleness tracking, and `/api/wifi/diagnostics` / `wscan_wifi_diagnostics`), fixed OWE/Enterprise/IBSS classification + API 33+ fields, and fixed 6 GHz band counting. Verified in `WifiDiagnosticsTest`.

---

## Active / Open Issues & Platform Limitations

### KI-006 [PARTIAL] Live Pixel 10 Pro XL (Android 17) + Tailscale + AVF Hardware Verification
- **Affected:** End-to-end runtime path (`Remote MCP Client -> Tailscale -> wscan+ McpBridgeService -> AVF Debian port 8766`)
- **Status:** All code paths and loopback socket protocols pass automated JVM tests, and `McpBridgeService` keeps the listener alive as a ForegroundService. Live verification on a physical Pixel 10 Pro XL connected to a real Tailnet with Android Terminal port-forwarding enabled is **BLOCKED** inside this headless build environment and must be tested on-device.

### KI-012 [OPEN — owner action] GitHub Account Billing Lock Prevents Every Actions Job
- **Affected:** all workflows
- **Status:** Every failed job carries the annotation "The job was not started because your account is locked due to a billing issue." No job has ever executed in this repository, so there are no logs. Clear it under GitHub → Settings → Billing and licensing, then re-run.

### KI-007 [PARTIAL] GitHub Actions CI & SonarCloud Workflows
- **Affected:** `.github/workflows/*`, `app/build.gradle.kts`
- **Status:** Defects below are fixed and verified locally (Gradle tasks, `actionlint`, `scripts/workflow-tests/run.sh`). Live confirmation is blocked by KI-012.
  - `google-services` plugin was applied without `google-services.json`, so every build failed.
  - Release keystore path resolved against `app/` while CI writes it to the repo root, so signed builds could not work.
  - Quality gate steps piped into `tee` without `pipefail` and always passed; its Windows job targeted a `windows/` tree that does not exist.
  - Signing secrets were expanded by the shell; signature verification errors were swallowed; unsigned APKs could be released.
  - Boolean dispatch inputs were compared with strings; malformed versions were accepted.
- **Remaining:** ktlint and Android Lint are advisory only. `windows.yml` is dormant (no `windows/` tree). SonarCloud needs `SONAR_TOKEN` and `SONAR_ORGANIZATION`.

### KI-008 [OPEN] Firebase Sync Has No Configuration
- **Affected:** `app/google-services.json`, `FirebaseSyncService.kt`
- **Status:** `google-services.json` is not in the repository. Builds succeed without it, but cloud sync needs a real file; local Room database and WIDS detection function without it.

### KI-009 [WONT FIX] Nexmon Monitor Mode Hardware Restriction
- **Affected:** `NexmonScanner.kt`
- **Status:** Nexmon firmware patching applies only to specific legacy Broadcom devices. Pixel and modern Android devices fall back automatically through `ScanCoordinator`.

### KI-010 [OPEN] Targeted Per-Device Deauth & Configurable Companion Port
- **Affected:** `AttackHeuristics.kt`, `CompanionClient.kt`
- **Status:** Deauth detection currently tracks frame burst counts globally rather than filtering specifically by local station MAC; `CompanionClient` port remains defaulted to `9000`.
