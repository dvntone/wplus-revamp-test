# wscan+ CI/build repair — Claude handoff

**Audit date:** 2026-12-24  
**Repository:** `dvntone/wplus-revamp-test`  
**Base:** `main` at `dac29905e33f9d17ed73d1339b3f53b927f3235d`  
**Repair branch:** `copilot/ci-build-repair-2026-12-24`  
**Scope:** current test repository only. Do not mix in the deprecated `dvntone/wscanplus` repository or old issue #383.

## Executive status

The latest main-branch CI run (20 Dec 2026) showed:
- Android CI: **FAILURE** — run [50672610872](https://github.com/dvntone/wplus-revamp-test/actions/runs/50672610872)
- Code Quality Gate: **FAILURE** — run [50672610899](https://github.com/dvntone/wplus-revamp-test/actions/runs/50672610899)
- Android release APK job and quality summary/marker jobs were skipped downstream.

GitHub reported the failed jobs, but their log blobs were no longer retrievable during this audit (GitHub returned `BlobNotFound`). Therefore, do not claim that a particular old log line proves the historical failure cause. The source inspection below identifies deterministic configuration defects that explain why the pipelines are not robust.

## Changes made on the repair branch

These are source changes committed to the branch; they have **not yet been runtime-verified**. Do not mark them FIXED until the new GitHub Actions runs pass.

### 1. Firebase configuration is now optional for local/CI builds

**File:** `app/build.gradle.kts`

- Removed unconditional application of `com.google.gms.google-services`.
- The plugin is now applied only when `app/google-services.json` exists.
- When the private Firebase file is absent, Gradle logs that Firebase is disabled; Room/WIDS local build remains intended to work.
- The root version-catalog plugin declaration remains available for configured Firebase builds.

**Why:** The current repository tree does not contain `app/google-services.json`, while the app module applied Google Services unconditionally. The known-issues file also describes Firebase configuration as optional/private. A missing file must not block a local/offline WIDS build.

**Important runtime caveat:** `FirebaseSyncService` calls `FirebaseDatabase.getInstance()`. Do not instantiate or invoke Firebase sync when Firebase is not configured. Verify the UI/service wiring and add a guarded availability check before exposing cloud sync as enabled. This change fixes Gradle configuration, not Firebase runtime initialization.

### 2. Windows quality gate no longer fails a repository that has no Windows solution

**File:** `.github/workflows/code-quality.yml`

- Added a post-checkout detection step for `windows/WscanPlus.sln`.
- .NET setup, restore, build, tests, publish and verification are conditional on the solution being present.
- When absent, the Windows summary reports **Not applicable** rather than failing because the working directory/project is missing.
- The Windows build command was changed to PowerShell-safe logging: `--verbosity normal 2>&1 | Tee-Object ...`. This avoids the unquoted semicolon in the prior `/flp:logfile=...;verbosity=normal` argument being parsed as a PowerShell statement separator.
- A duplicate YAML `if:` key was caught during post-push validation in the Windows output-verification step; the conditions were combined into one expression in the latest branch commit. The workflow must be revalidated after that correction.

**Why:** The current Git tree contains no `windows/` paths. The Quality Gate nevertheless ran a Windows job that unconditionally restored `windows/WscanPlus.sln`, built and published from `windows/WscanPlus`. That job cannot succeed in the current repository layout.

**Decision required:** If a Windows companion is meant to be part of this repository, restore/commit its actual solution and tests, then re-enable the gate as a required build. Do not silently claim Windows support from an absent project.

### 3. Release artifacts are no longer allowed to masquerade as signed when no signing key is configured

**Files:**
- `.github/workflows/android.yml`
- `.github/workflows/android-release.yml`

- Release APK job in Android CI now requires repository variable `WSCANPLUS_RELEASE_SIGNING_ENABLED=true`. Debug build/test artifact remains independent.
- Dedicated release APK/AAB jobs also require that repository variable and the configured signing secrets.
- Removed optional/conditional signing steps from those release jobs once enabled.
- APK signature verification is now mandatory and its exit status is no longer suppressed with `|| true`.
- The verifier is discovered from the installed Android SDK build-tools directory instead of hardcoding build-tools 35.0.0.

**Repository configuration required before enabling release jobs:**
- Repository variable: `WSCANPLUS_RELEASE_SIGNING_ENABLED=true`
- Secrets: `KEYSTORE_BASE64`, `KEYSTORE_STORE_PASSWORD`, `KEYSTORE_KEY_ALIAS`, `KEYSTORE_KEY_PASSWORD`

Leave the variable unset/false until all four secrets point to the intended release key. This intentionally skips signed release publishing while preserving debug CI.

## Source audit findings for Claude

### Android app / scanner

| Area | Assessment | Required verification |
|---|---|---|
| Standard Android Wi-Fi scan | PARTIAL | Verify fresh scan vs cached results, permission/location readiness and Android 17 behavior on Pixel 10 Pro XL. |
| Scan coordination | PARTIAL | Verify service lifecycle, no overlapping scans, cancellation and persistence. |
| Evil Twin/Karma heuristics | PARTIAL | False-positive controls for mesh, roaming, enterprise and multi-SSID APs; use confidence scoring, not definitive attack labels. |
| Deauth detection | STUB/PARTIAL | Handler exists, but prove real raw monitor-mode frames are produced and routed to it. AP scan results are not raw 802.11 frame capture. |
| EAPOL/PMKID | STUB/PARTIAL | Verify parser direction and M1 source semantics; AP-transmitted M1 must not be mistaken for an unassociated client. |
| KRACK | STUB/PARTIAL | Duplicate replay counters alone are insufficient; ordinary retransmission must not be treated as proof. |
| USB OTG / Root / Shizuku | PARTIAL | Prove permission grants, interface discovery, command exit status and actual chipset/kernel support on device. |
| Nexmon | UNDETERMINED | Do not claim Pixel 10 Pro XL support without device/driver evidence. |
| AVF bridge | PARTIAL | Validate guest discovery, authenticated connection, daemon lifecycle and actual command execution on the Pixel. |

Relevant files:
- `app/src/main/java/com/wscanplus/android/core/AttackHeuristics.kt`
- `app/src/main/java/com/wscanplus/android/service/ScanCoordinator.kt`
- `app/src/main/java/com/wscanplus/android/service/WifiScanningService.kt`
- `app/src/main/java/com/wscanplus/android/service/RootWifiScanner.kt`
- `app/src/main/java/com/wscanplus/android/service/UsbWifiScanner.kt`
- `app/src/main/java/com/wscanplus/android/core/FirebaseSyncService.kt`

### MCP / terminal security

Existing safeguards are directionally good and should be preserved:
- remote MCP disabled by default;
- loopback default;
- bearer token protected with Android Keystore-backed storage;
- constant-time token comparison;
- permission mode defaults to GUARDED;
- terminal endpoint requires FULL; root execution has separate opt-in;
- AVF bridge should fail rather than silently substitute the Android host shell.

Do not treat bearer authentication as command safety. FULL mode intentionally enables powerful guest shell execution. Add explicit per-command allowlists/approval and retain audit logging. Verify all controls on device and from an external MCP client.

Relevant files:
- `app/src/main/java/com/wscanplus/android/core/AppPreferences.kt`
- `app/src/main/java/com/wscanplus/android/core/AgentMcpServer.kt`
- `app/src/main/java/com/wscanplus/android/core/PixelAvfDebianGuest.kt`

## Required validation sequence

1. Inspect this branch's diff and ensure no unrelated application behavior changed.
2. Wait for GitHub Actions on this branch/PR:
   - Android CI: `test`, then `assembleDebug`, then artifact upload.
   - Android Quality Gate: Kotlin compile, lint, ktlint, unit tests, debug APK.
   - Windows gate: explicitly Not applicable while no Windows solution exists.
3. If Android fails, use the actual new job log and fix the first deterministic failure. Do not infer from stale December 20 runs.
4. Confirm debug APK artifact exists; record exact artifact name, commit SHA and SHA-256. Do not call it signed.
5. Run a clean install and launch on a physical Pixel 10 Pro XL (Android 17). Verify permissions, scan start/stop, actual scan results, Room persistence, process restart, CSV export and no duplicate concurrent scan.
6. Only after the above, test each privileged backend independently: Shizuku, root, USB adapter, AVF guest. Record device, Android build, adapter/chipset, kernel/driver, command, exit code and observed output.
7. Separately validate signed APK/AAB only after release signing variable and secrets are configured. Verify signature and certificate identity; never suppress verifier errors.

## Acceptance criteria

- [ ] Android unit tests pass.
- [ ] Android debug APK assembles and is uploaded.
- [ ] Lint and Kotlin compile pass.
- [ ] Windows quality gate reports N/A until a Windows solution is actually present.
- [ ] No release artifact is uploaded unless signature verification passes.
- [ ] APK SHA-256 and source commit are recorded.
- [ ] Runtime scan → persisted record → export is demonstrated on hardware.
- [ ] Raw 802.11 frame capture is proven before deauth/EAPOL/KRACK are marked WORKING.

## Do not overstate

The branch changes above are CI/configuration repairs, not proof that wscan+ is a complete WIDS. No local Gradle build, Windows build, emulator, APK install, Pixel test, or packet-capture validation was performed by this audit. The previous CI log artifacts were unavailable. Keep status labels evidence-based: WORKING / PARTIAL / STUB / ABSENT / UNDETERMINED.
