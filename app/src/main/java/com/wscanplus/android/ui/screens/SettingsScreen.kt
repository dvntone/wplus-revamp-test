package com.wscanplus.android.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.unit.sp
import com.wscanplus.android.core.AppPreferences
import com.wscanplus.android.core.LinuxEnvironmentService
import com.wscanplus.android.core.SystemStatusChecker
import com.wscanplus.android.core.TerminalDetector
import com.wscanplus.android.core.UpdateChecker
import com.wscanplus.android.service.UpdateCheckScheduler
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

// ── Legacy compat aliases (used by other screens) ────────────────────────────
private const val PREFS_NAME      = AppPreferences.PREFS_MAIN
private const val KEY_FIREBASE_URL = AppPreferences.KEY_FIREBASE_URL
private const val KEY_DEVICE_ID   = AppPreferences.KEY_DEVICE_ID
private const val KEY_GEMINI_KEY  = AppPreferences.KEY_GEMINI_KEY
private const val KEY_DESKTOP_HOST = AppPreferences.KEY_DESKTOP_HOST

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val scope   = rememberCoroutineScope()
    val prefs   = remember { AppPreferences.main(context) }
    val featurePrefs = remember { AppPreferences.features(context) }

    // ── Cloud / companion ──────────────────────────────────────────────────
    var firebaseUrl  by remember { mutableStateOf(prefs.getString(KEY_FIREBASE_URL, "") ?: "") }
    var deviceId     by remember { mutableStateOf(prefs.getString(KEY_DEVICE_ID, Build.MODEL) ?: Build.MODEL) }
    var geminiKey    by remember { mutableStateOf(AppPreferences.getSecureSecret(context, KEY_GEMINI_KEY)) }
    var desktopHost  by remember { mutableStateOf(prefs.getString(KEY_DESKTOP_HOST, "") ?: "") }
    var geminiKeyVisible by remember { mutableStateOf(false) }

    // ── Linux Environment Probed Binaries ───────────────────────────────────
    val probedBinaries by LinuxEnvironmentService.installedBinaries.collectAsState()
    val isProbingBinaries by LinuxEnvironmentService.isProbingBinaries.collectAsState()

    // ── Scan parameters ────────────────────────────────────────────────────
    var scanIntervalMs by remember {
        mutableStateOf(prefs.getLong(AppPreferences.KEY_SCAN_INTERVAL_MS,
            AppPreferences.DEFAULT_SCAN_INTERVAL_MS).toString())
    }
    var scanTimeoutMs by remember {
        mutableStateOf(prefs.getLong(AppPreferences.KEY_SCAN_TIMEOUT_MS,
            AppPreferences.DEFAULT_SCAN_TIMEOUT_MS).toString())
    }

    // ── Feature toggles ────────────────────────────────────────────────────
    @Composable
    fun featureToggle(key: String, default: Boolean = true) =
        remember { mutableStateOf(featurePrefs.getBoolean(key, default)) }

    var ftEvilTwin       by featureToggle(AppPreferences.KEY_FEATURE_EVIL_TWIN)
    var ftDeauthFlood    by featureToggle(AppPreferences.KEY_FEATURE_DEAUTH_FLOOD)
    var ftPmkid          by featureToggle(AppPreferences.KEY_FEATURE_PMKID)
    var ftKrack          by featureToggle(AppPreferences.KEY_FEATURE_KRACK)
    var ftFirebase       by featureToggle(AppPreferences.KEY_FEATURE_FIREBASE_SYNC)
    var ftGemini         by featureToggle(AppPreferences.KEY_FEATURE_GEMINI_AI)
    var ftCompanion      by featureToggle(AppPreferences.KEY_FEATURE_COMPANION_RELAY)
    var ftNexmon         by featureToggle(AppPreferences.KEY_FEATURE_NEXMON)
    var ftShizuku        by featureToggle(AppPreferences.KEY_FEATURE_SHIZUKU)
    var ftRootScanner    by featureToggle(AppPreferences.KEY_FEATURE_ROOT_SCANNER)
    var ftUsbWifi        by featureToggle(AppPreferences.KEY_FEATURE_USB_WIFI)
    var ftLinuxEnv       by featureToggle(AppPreferences.KEY_FEATURE_LINUX_ENV)
    var ftAutoUpdate     by featureToggle(AppPreferences.KEY_FEATURE_AUTO_UPDATE)

    // ── Terminal preference ────────────────────────────────────────────────
    val availableTerminals = remember { TerminalDetector.detectAll(context) }
    var selectedTerminalId by remember {
        mutableStateOf(prefs.getString(AppPreferences.KEY_PREFERRED_TERMINAL,
            AppPreferences.TERMINAL_TERMUX) ?: AppPreferences.TERMINAL_TERMUX)
    }
    var terminalMenuExpanded by remember { mutableStateOf(false) }

    // ── Linux environment ──────────────────────────────────────────────────
    val linuxEnv = remember { LinuxEnvironmentService.getEnvironment(context) }
    var linuxEnvDistro by remember {
        mutableStateOf(prefs.getString(AppPreferences.KEY_LINUX_ENV_DISTRO,
            AppPreferences.DEFAULT_LINUX_ENV_DISTRO) ?: AppPreferences.DEFAULT_LINUX_ENV_DISTRO)
    }

    // ── Update checker ─────────────────────────────────────────────────────
    val installedVersion = remember { UpdateChecker.getInstalledVersionName(context) }
    val observedUpdateResult by UpdateChecker.latestResult.collectAsState()
    var updateResult by remember { mutableStateOf<UpdateChecker.UpdateResult?>(observedUpdateResult) }
    var updateChecking by remember { mutableStateOf(false) }
    var selectedUpdateChannel by remember { mutableStateOf(AppPreferences.getUpdateChannel(context)) }
    var selectedUpdateInterval by remember { mutableStateOf(AppPreferences.getUpdateCheckInterval(context)) }
    var updateIntervalMenuExpanded by remember { mutableStateOf(false) }
    var updateGitHubRepo by remember { mutableStateOf(AppPreferences.getUpdateGitHubRepo(context)) }
    var lastUpdateCheckMs by remember { mutableLongStateOf(AppPreferences.getLastUpdateCheckMs(context)) }

    LaunchedEffect(observedUpdateResult) {
        if (observedUpdateResult != null) {
            updateResult = observedUpdateResult
            lastUpdateCheckMs = AppPreferences.getLastUpdateCheckMs(context)
        }
    }

    // ── Snackbar ───────────────────────────────────────────────────────────
    val snackbarHostState = remember { SnackbarHostState() }
    var savedSnackbar by remember { mutableStateOf(false) }
    LaunchedEffect(savedSnackbar) {
        if (savedSnackbar) {
            snackbarHostState.showSnackbar("Settings saved")
            savedSnackbar = false
        }
    }

    fun save() {
        prefs.edit()
            .putString(KEY_FIREBASE_URL, firebaseUrl.trim())
            .putString(KEY_DEVICE_ID, deviceId.trim())
            .putString(KEY_DESKTOP_HOST, desktopHost.trim())
            .putLong(AppPreferences.KEY_SCAN_INTERVAL_MS,
                scanIntervalMs.toLongOrNull() ?: AppPreferences.DEFAULT_SCAN_INTERVAL_MS)
            .putLong(AppPreferences.KEY_SCAN_TIMEOUT_MS,
                scanTimeoutMs.toLongOrNull() ?: AppPreferences.DEFAULT_SCAN_TIMEOUT_MS)
            .putString(AppPreferences.KEY_PREFERRED_TERMINAL, selectedTerminalId)
            .putString(AppPreferences.KEY_LINUX_ENV_DISTRO, linuxEnvDistro.trim())
            .apply()
        AppPreferences.setSecureSecret(context, KEY_GEMINI_KEY, geminiKey.trim())
        featurePrefs.edit()
            .putBoolean(AppPreferences.KEY_FEATURE_EVIL_TWIN, ftEvilTwin)
            .putBoolean(AppPreferences.KEY_FEATURE_DEAUTH_FLOOD, ftDeauthFlood)
            .putBoolean(AppPreferences.KEY_FEATURE_PMKID, ftPmkid)
            .putBoolean(AppPreferences.KEY_FEATURE_KRACK, ftKrack)
            .putBoolean(AppPreferences.KEY_FEATURE_FIREBASE_SYNC, ftFirebase)
            .putBoolean(AppPreferences.KEY_FEATURE_GEMINI_AI, ftGemini)
            .putBoolean(AppPreferences.KEY_FEATURE_COMPANION_RELAY, ftCompanion)
            .putBoolean(AppPreferences.KEY_FEATURE_NEXMON, ftNexmon)
            .putBoolean(AppPreferences.KEY_FEATURE_SHIZUKU, ftShizuku)
            .putBoolean(AppPreferences.KEY_FEATURE_ROOT_SCANNER, ftRootScanner)
            .putBoolean(AppPreferences.KEY_FEATURE_USB_WIFI, ftUsbWifi)
            .putBoolean(AppPreferences.KEY_FEATURE_LINUX_ENV, ftLinuxEnv)
            .putBoolean(AppPreferences.KEY_FEATURE_AUTO_UPDATE, ftAutoUpdate)
            .apply()
        AppPreferences.setUpdateChannel(context, selectedUpdateChannel)
        AppPreferences.setUpdateCheckInterval(context, selectedUpdateInterval)
        if (AppPreferences.isValidGitHubRepoSlug(updateGitHubRepo)) {
            AppPreferences.setUpdateGitHubRepo(context, updateGitHubRepo)
        }
        UpdateCheckScheduler.syncSchedule(context)
        savedSnackbar = true
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                actions = {
                    IconButton(onClick = {
                        // About section shortcut — scroll is handled by user
                    }) {
                        Icon(Icons.Filled.Info, contentDescription = "About")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {

            // ── Cloud Sync ─────────────────────────────────────────────────
            SectionHeader("Cloud Sync (Firebase)")
            FeatureToggleRow(
                label = "Firebase Sync",
                description = "Sync threat logs and alerts to Firebase Realtime Database. " +
                    "⚠ Disabling stops all cloud sync.",
                checked = ftFirebase,
                onCheckedChange = { ftFirebase = it },
            )
            if (ftFirebase) {
                OutlinedTextField(
                    value = firebaseUrl,
                    onValueChange = { firebaseUrl = it },
                    label = { Text("Firebase Realtime DB URL") },
                    placeholder = { Text("https://your-project.firebaseio.com") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = deviceId,
                    onValueChange = { deviceId = it },
                    label = { Text("Device ID") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }

            HorizontalDivider()

            // ── AI Analysis ────────────────────────────────────────────────
            SectionHeader("AI Analysis (Gemini)")
            FeatureToggleRow(
                label = "Gemini AI",
                description = "Send scan context to Gemini API for attack analysis.",
                checked = ftGemini,
                onCheckedChange = { ftGemini = it },
            )
            if (ftGemini) {
                OutlinedTextField(
                    value = geminiKey,
                    onValueChange = { geminiKey = it },
                    label = { Text("Gemini API Key") },
                    placeholder = { Text("AIza…") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = if (geminiKeyVisible) VisualTransformation.None
                                           else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { geminiKeyVisible = !geminiKeyVisible }) {
                            Icon(
                                imageVector = if (geminiKeyVisible) Icons.Filled.VisibilityOff
                                              else Icons.Filled.Visibility,
                                contentDescription = if (geminiKeyVisible) "Hide" else "Show",
                            )
                        }
                    },
                )
            }

            HorizontalDivider()

            // ── Companion Desktop ──────────────────────────────────────────
            SectionHeader("Companion Desktop App")
            FeatureToggleRow(
                label = "Companion Relay",
                description = "Push scan results to the Windows wscan+ instance over LAN or USB.",
                checked = ftCompanion,
                onCheckedChange = { ftCompanion = it },
            )
            if (ftCompanion) {
                OutlinedTextField(
                    value = desktopHost,
                    onValueChange = { desktopHost = it },
                    label = { Text("Desktop Host (IP:Port)") },
                    placeholder = { Text("192.168.1.100:9000") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
            }

            HorizontalDivider()

            // ── Scan Parameters ────────────────────────────────────────────
            SectionHeader("Scan Parameters")
            OutlinedTextField(
                value = scanIntervalMs,
                onValueChange = { scanIntervalMs = it },
                label = { Text("Scan interval (ms)") },
                supportingText = { Text("Time between scan cycles. Default: 5000 ms") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            OutlinedTextField(
                value = scanTimeoutMs,
                onValueChange = { scanTimeoutMs = it },
                label = { Text("Scan timeout (ms)") },
                supportingText = { Text("Max duration for a single scan attempt. Default: 8000 ms") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )

            HorizontalDivider()

            // ── Detection Modules ──────────────────────────────────────────
            SectionHeader("Detection Modules")
            Text(
                "⚠ Disabling a detection module prevents wscan+ from detecting that " +
                    "attack class. Only disable if you are certain it is not needed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            FeatureToggleRow("Evil Twin / Karma Detection", null, ftEvilTwin) { ftEvilTwin = it }
            FeatureToggleRow("Deauthentication Flood Detection", null, ftDeauthFlood) { ftDeauthFlood = it }
            FeatureToggleRow("PMKID Sniffing Detection", null, ftPmkid) { ftPmkid = it }
            FeatureToggleRow("KRACK Detection", null, ftKrack) { ftKrack = it }

            HorizontalDivider()

            // ── Scanner Backends ───────────────────────────────────────────
            SectionHeader("Scanner Backends")
            Text(
                "⚠ Disabling a scanner backend removes it from the priority list. " +
                    "The next available backend will be used automatically.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
            FeatureToggleRow("USB OTG Wi-Fi Adapter", "Priority 0 — external adapter via OTG", ftUsbWifi) { ftUsbWifi = it }
            FeatureToggleRow("Nexmon Monitor Mode", "Priority 1 — Broadcom chips (Nexus 6P, Galaxy S7/S8)", ftNexmon) { ftNexmon = it }
            FeatureToggleRow("Shizuku Privileged Scan", "Priority 2 — bypass OS throttling", ftShizuku) { ftShizuku = it }
            FeatureToggleRow("Root Scanner (airmon-ng / iw)", "Priority 3 — rooted devices", ftRootScanner) { ftRootScanner = it }

            HorizontalDivider()

            // ── Terminal Preference ────────────────────────────────────────
            SectionHeader("Terminal Preference")
            if (availableTerminals.none { it.isAvailable }) {
                Text(
                    "No terminal app detected. Install Termux for best results.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                Text(
                    "Multiple terminal environments detected. Select your preferred one.",
                    style = MaterialTheme.typography.bodySmall,
                )
                ExposedDropdownMenuBox(
                    expanded = terminalMenuExpanded,
                    onExpandedChange = { terminalMenuExpanded = !terminalMenuExpanded },
                ) {
                    OutlinedTextField(
                        value = availableTerminals
                            .firstOrNull { it.id == selectedTerminalId }
                            ?.displayName ?: selectedTerminalId,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Preferred Terminal") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(terminalMenuExpanded) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(),
                    )
                    ExposedDropdownMenu(
                        expanded = terminalMenuExpanded,
                        onDismissRequest = { terminalMenuExpanded = false },
                    ) {
                        availableTerminals.filter { it.isAvailable }.forEach { terminal ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(terminal.displayName,
                                            style = MaterialTheme.typography.bodyMedium)
                                        Text(terminal.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                },
                                onClick = {
                                    selectedTerminalId = terminal.id
                                    terminalMenuExpanded = false
                                },
                            )
                        }
                    }
                }
            }

            HorizontalDivider()

            // ── Android Linux Environment ──────────────────────────────────
            SectionHeader("Android Linux Environment")
            val linuxLabel = when (linuxEnv) {
                LinuxEnvironmentService.LinuxEnvironment.ANDROID_LINUX_VM ->
                    "✅ Pixel AVF / Android Linux VM detected"
                LinuxEnvironmentService.LinuxEnvironment.TERMUX ->
                    "✅ Termux available (fallback Linux environment)"
                LinuxEnvironmentService.LinuxEnvironment.NONE ->
                    "⚠ No Linux environment found. Enable 'Linux terminal' in Settings → Developer options or install Termux."
            }
            Text(linuxLabel, style = MaterialTheme.typography.bodySmall)
            FeatureToggleRow(
                label = "Enable Linux Environment Features",
                description = "Allow wscan+ to run commands in the Linux environment " +
                    "(aircrack-ng, iw, tcpdump setup).",
                checked = ftLinuxEnv,
                onCheckedChange = { ftLinuxEnv = it },
            )
            if (ftLinuxEnv && linuxEnv != LinuxEnvironmentService.LinuxEnvironment.NONE) {
                OutlinedTextField(
                    value = linuxEnvDistro,
                    onValueChange = { linuxEnvDistro = it },
                    label = { Text("Distro hint") },
                    supportingText = { Text("e.g. debian, ubuntu (informational only)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )

                // AVF / Linux Binaries Probe Section
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_avf_binaries_card"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    "Guest Security Binaries",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    "Probes kismet, tcpdump, tshark & tools in guest VM",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        LinuxEnvironmentService.probeInstalledBinaries(context)
                                        snackbarHostState.showSnackbar("Probed AVF guest binaries")
                                    }
                                },
                                enabled = !isProbingBinaries,
                                modifier = Modifier.testTag("settings_probe_binaries_btn")
                            ) {
                                if (isProbingBinaries) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(6.dp))
                                    Text("Probing...")
                                } else {
                                    Text("Probe")
                                }
                            }
                        }

                        if (probedBinaries.isNotEmpty()) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                probedBinaries.take(6).forEach { bin ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 2.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column {
                                            Text(
                                                bin.binary,
                                                fontWeight = FontWeight.Bold,
                                                fontFamily = FontFamily.Monospace,
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                            if (bin.isInstalled && !bin.version.isNullOrBlank()) {
                                                Text(
                                                    bin.version,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = Color(0xFF2E7D32),
                                                    fontFamily = FontFamily.Monospace
                                                )
                                            }
                                        }
                                        Text(
                                            if (bin.isInstalled) "✓ Installed" else "✗ Missing",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = if (bin.isInstalled) Color(0xFF2E7D32) else MaterialTheme.colorScheme.outline
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            // ── About & GitHub Updates ─────────────────────────────────────
            SectionHeader("About & GitHub Updates")
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("wscan+", style = MaterialTheme.typography.titleMedium)
                    Text("Installed Version: $installedVersion",
                        style = MaterialTheme.typography.bodySmall)
                    Text("Release Channel: ${selectedUpdateChannel.displayName}",
                        style = MaterialTheme.typography.bodySmall)
                    Text("Platform: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                        style = MaterialTheme.typography.bodySmall)
                    Text("Device: ${Build.MANUFACTURER} ${Build.MODEL}",
                        style = MaterialTheme.typography.bodySmall)
                    if (lastUpdateCheckMs > 0L) {
                        val formatted = remember(lastUpdateCheckMs) {
                            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                .format(Date(lastUpdateCheckMs))
                        }
                        Text("Last checked: $formatted",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Wi-Fi IDS scanner with Evil Twin, Deauth Flood, PMKID and KRACK detection.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // GitHub Repository Selector
            val repoSlugValid = AppPreferences.isValidGitHubRepoSlug(updateGitHubRepo)
            OutlinedTextField(
                value = updateGitHubRepo,
                onValueChange = { updateGitHubRepo = it },
                label = { Text("GitHub Repository (owner/repo)") },
                placeholder = { Text(AppPreferences.DEFAULT_UPDATE_GITHUB_REPO) },
                isError = !repoSlugValid,
                supportingText = {
                    Text(
                        if (repoSlugValid) "Checks https://api.github.com/repos/${updateGitHubRepo.trim()}/releases"
                        else "Must be a valid 'owner/repo' slug (e.g. ${AppPreferences.DEFAULT_UPDATE_GITHUB_REPO})"
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("update_github_repo_input"),
                singleLine = true,
            )

            // Release Channel Selector (Stable / Beta / Canary / Dev)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Release Channel",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AppPreferences.UpdateChannel.entries.forEach { channel ->
                        FilterChip(
                            selected = selectedUpdateChannel == channel,
                            onClick = {
                                selectedUpdateChannel = channel
                                AppPreferences.setUpdateChannel(context, channel)
                            },
                            label = { Text(channel.displayName, fontSize = 13.sp) },
                            modifier = Modifier.testTag("update_channel_${channel.id}")
                        )
                    }
                }
                Text(
                    text = selectedUpdateChannel.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Auto-Check Toggle & Periodic Check Timeframe
            FeatureToggleRow(
                label = "Auto-check for updates",
                description = "Periodically check GitHub Releases in the background and on launch.",
                checked = ftAutoUpdate,
                onCheckedChange = { enabled ->
                    ftAutoUpdate = enabled
                    featurePrefs.edit().putBoolean(AppPreferences.KEY_FEATURE_AUTO_UPDATE, enabled).apply()
                    UpdateCheckScheduler.syncSchedule(context)
                },
            )

            if (ftAutoUpdate) {
                ExposedDropdownMenuBox(
                    expanded = updateIntervalMenuExpanded,
                    onExpandedChange = { updateIntervalMenuExpanded = !updateIntervalMenuExpanded },
                ) {
                    OutlinedTextField(
                        value = selectedUpdateInterval.displayName,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Periodic Check Timeframe") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(updateIntervalMenuExpanded) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor()
                            .testTag("update_interval_dropdown"),
                    )
                    ExposedDropdownMenu(
                        expanded = updateIntervalMenuExpanded,
                        onDismissRequest = { updateIntervalMenuExpanded = false },
                    ) {
                        AppPreferences.UpdateCheckInterval.entries.forEach { interval ->
                            DropdownMenuItem(
                                text = { Text(interval.displayName) },
                                onClick = {
                                    selectedUpdateInterval = interval
                                    updateIntervalMenuExpanded = false
                                    AppPreferences.setUpdateCheckInterval(context, interval)
                                    UpdateCheckScheduler.syncSchedule(context)
                                },
                                modifier = Modifier.testTag("update_interval_${interval.hours}h")
                            )
                        }
                    }
                }
            }

            val isOnline = SystemStatusChecker.hasInternetConnectivity(context)
            if (!isOnline) {
                Text("Device is offline — update check unavailable.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }

            Button(
                onClick = {
                    if (!isOnline || !repoSlugValid) return@Button
                    AppPreferences.setUpdateChannel(context, selectedUpdateChannel)
                    AppPreferences.setUpdateGitHubRepo(context, updateGitHubRepo)
                    updateChecking = true
                    scope.launch {
                        updateResult = UpdateChecker.check(
                            context = context,
                            channel = selectedUpdateChannel,
                            repoSlug = updateGitHubRepo.trim()
                        )
                        lastUpdateCheckMs = AppPreferences.getLastUpdateCheckMs(context)
                        updateChecking = false
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("check_for_updates_button"),
                enabled = isOnline && repoSlugValid && !updateChecking,
            ) {
                if (updateChecking) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Checking GitHub Releases…")
                } else {
                    Icon(Icons.Filled.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Check for Updates (${selectedUpdateChannel.displayName})")
                }
            }

            updateResult?.let { result ->
                val (msg, color) = when (result.status) {
                    UpdateChecker.UpdateStatus.OFFLINE ->
                        "Offline — cannot check for updates." to MaterialTheme.colorScheme.error
                    UpdateChecker.UpdateStatus.RATE_LIMITED ->
                        (result.releaseNotes ?: "GitHub API rate limit reached.") to MaterialTheme.colorScheme.tertiary
                    UpdateChecker.UpdateStatus.ERROR ->
                        "Error: ${result.releaseNotes}" to MaterialTheme.colorScheme.error
                    UpdateChecker.UpdateStatus.NO_RELEASES ->
                        (result.releaseNotes ?: "No releases published yet for ${result.repository}.") to
                            MaterialTheme.colorScheme.onSurfaceVariant
                    UpdateChecker.UpdateStatus.UP_TO_DATE ->
                        "Up to date — installed v${result.currentVersion}, latest on ${result.selectedChannel.displayName} is v${result.latestVersion}." to
                            MaterialTheme.colorScheme.primary
                    UpdateChecker.UpdateStatus.UPDATE_AVAILABLE_UNCONFIRMED ->
                        "v${result.latestVersion} found on GitHub (${result.repository}) but not yet build-confirmed by CI." to
                            MaterialTheme.colorScheme.tertiary
                    UpdateChecker.UpdateStatus.UPDATE_AVAILABLE -> {
                        val ch = (result.matchedChannel ?: result.selectedChannel).displayName
                        "New $ch build available: v${result.latestVersion} (installed: v${result.currentVersion})" to
                            MaterialTheme.colorScheme.primary
                    }
                }

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("update_result_card"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = color, fontWeight = FontWeight.SemiBold)

                        if (!result.publishedAt.isNullOrBlank()) {
                            Text(
                                "Published: ${result.publishedAt}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!result.apkAssetName.isNullOrBlank()) {
                            val sizeMb = result.apkAssetSizeBytes?.let {
                                String.format(" (%.1f MB)", it / (1024.0 * 1024.0))
                            } ?: ""
                            Text(
                                "APK Asset: ${result.apkAssetName}$sizeMb",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        if (result.status == UpdateChecker.UpdateStatus.UPDATE_AVAILABLE &&
                            !result.releaseNotes.isNullOrBlank()
                        ) {
                            Text(
                                result.releaseNotes.take(240),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val safeApkUrl = UpdateChecker.sanitizeGitHubUrl(result.apkDownloadUrl)
                            if (result.status == UpdateChecker.UpdateStatus.UPDATE_AVAILABLE && safeApkUrl != null) {
                                Button(
                                    onClick = {
                                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeApkUrl))
                                        context.startActivity(intent)
                                    },
                                    modifier = Modifier.testTag("download_update_apk_button")
                                ) {
                                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Download APK")
                                }
                            }
                            val safeReleaseUrl = UpdateChecker.sanitizeGitHubUrl(result.releaseUrl)
                            if (safeReleaseUrl != null) {
                                OutlinedButton(
                                    onClick = {
                                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeReleaseUrl))
                                        context.startActivity(intent)
                                    },
                                    modifier = Modifier.testTag("open_github_release_button")
                                ) {
                                    Text("GitHub Releases")
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { save() },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("save_settings_button"),
            ) {
                Text("Save Settings")
            }
        }
    }
}

// ── Reusable composables ──────────────────────────────────────────────────────

@Composable
private fun SectionHeader(title: String) {
    Text(title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun FeatureToggleRow(
    label: String,
    description: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (description != null) {
                Text(description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

// ── Preference extension properties (backwards-compat for other screens) ─────

fun Context.getWscanPref(key: String, default: String = ""): String =
    getSharedPreferences(AppPreferences.PREFS_MAIN, Context.MODE_PRIVATE)
        .getString(key, default) ?: default

val Context.geminiApiKey: String   get() = AppPreferences.getSecureSecret(this, KEY_GEMINI_KEY)
val Context.firebaseDatabaseUrl: String get() = getWscanPref(KEY_FIREBASE_URL)
val Context.wscanDeviceId: String  get() = getWscanPref(KEY_DEVICE_ID, android.os.Build.MODEL)
val Context.desktopHost: String    get() = getWscanPref(KEY_DESKTOP_HOST)
