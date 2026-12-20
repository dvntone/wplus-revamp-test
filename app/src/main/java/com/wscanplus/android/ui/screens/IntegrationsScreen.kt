package com.wscanplus.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wscanplus.android.WscanPlusApplication
import com.wscanplus.android.core.AgentMcpServer
import com.wscanplus.android.core.AppPreferences
import com.wscanplus.android.core.IntegrationsManager
import com.wscanplus.android.core.LinuxEnvironmentService
import com.wscanplus.android.core.PixelAvfDebianGuest
import com.wscanplus.android.core.TailscaleDetector
import com.wscanplus.android.core.TermuxBridge
import com.wscanplus.android.service.McpBridgeService
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IntegrationsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }

    val app = context.applicationContext as WscanPlusApplication
    val mcpServer = app.mcpServer

    // Top Tabs
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabTitles = listOf("AVF Terminal", "AI Agent & MCP", "System Status")

    // State for integration statuses
    var pixelAvf by remember { mutableStateOf(IntegrationsManager.getPixelAvfInfo(context)) }
    var shizukuStatus by remember { mutableStateOf(IntegrationsManager.getShizukuStatus(context)) }
    var rootInfo by remember { mutableStateOf(IntegrationsManager.getRootInfo(context)) }
    var adbInfo by remember { mutableStateOf(IntegrationsManager.getAdbInfo(context)) }
    var termuxStatus by remember { mutableStateOf(TermuxBridge.TermuxStatus()) }
    var avfGuestState by remember { mutableStateOf(PixelAvfDebianGuest.AvfGuestState()) }
    var tailscaleStatus by remember { mutableStateOf(TailscaleDetector.detect(context)) }
    var allowRemoteMcp by remember { mutableStateOf(AppPreferences.isMcpAllowRemoteEnabled(context)) }
    var mcpPermissionMode by remember { mutableStateOf(AppPreferences.getMcpPermissionMode(context)) }
    var mcpAuthToken by remember { mutableStateOf(AppPreferences.getOrCreateMcpAuthToken(context)) }
    var activeSessions by remember { mutableStateOf(LinuxEnvironmentService.getActiveSessions()) }

    // AVF Debian Probed Binaries State
    val probedBinaries by LinuxEnvironmentService.installedBinaries.collectAsState()
    val isProbingBinaries by LinuxEnvironmentService.isProbingBinaries.collectAsState()

    // MCP Server State
    var isMcpRunning by remember { mutableStateOf(mcpServer.isServerRunning()) }
    var localIp by remember { mutableStateOf(AgentMcpServer.getLocalIpAddress()) }

    // Terminal console state
    var selectedBackend by remember { mutableStateOf(IntegrationsManager.ExecutionBackend.PIXEL_AVF) }
    var backendMenuExpanded by remember { mutableStateOf(false) }
    var commandInput by remember { mutableStateOf("uname -a") }
    var commandOutput by remember { mutableStateOf("") }
    var isExecuting by remember { mutableStateOf(false) }

    fun refreshAllStatuses() {
        pixelAvf = IntegrationsManager.getPixelAvfInfo(context)
        shizukuStatus = IntegrationsManager.getShizukuStatus(context)
        rootInfo = IntegrationsManager.getRootInfo(context)
        adbInfo = IntegrationsManager.getAdbInfo(context)
        isMcpRunning = mcpServer.isServerRunning()
        localIp = AgentMcpServer.getLocalIpAddress()
        tailscaleStatus = TailscaleDetector.detect(context)
        allowRemoteMcp = AppPreferences.isMcpAllowRemoteEnabled(context)
        mcpPermissionMode = AppPreferences.getMcpPermissionMode(context)
        mcpAuthToken = AppPreferences.getOrCreateMcpAuthToken(context)
        activeSessions = LinuxEnvironmentService.getActiveSessions()
        scope.launch {
            termuxStatus = TermuxBridge.getTermuxStatus(context)
        }
        scope.launch {
            avfGuestState = PixelAvfDebianGuest.probeGuestState(context)
        }
        scope.launch {
            LinuxEnvironmentService.probeInstalledBinaries(context)
        }
    }

    LaunchedEffect(Unit) {
        refreshAllStatuses()
    }

    DisposableEffect(Unit) {
        val listener = Shizuku.OnRequestPermissionResultListener { _, _ ->
            refreshAllStatuses()
        }
        try {
            Shizuku.addRequestPermissionResultListener(listener)
        } catch (_: Throwable) {}

        onDispose {
            try {
                Shizuku.removeRequestPermissionResultListener(listener)
            } catch (_: Throwable) {}
        }
    }

    fun runCommand(cmd: String) {
        if (cmd.isBlank() || isExecuting) return
        isExecuting = true
        scope.launch {
            val res = IntegrationsManager.executeDiagnostic(context, selectedBackend, cmd)
            val resultText = buildString {
                appendLine("$ [${selectedBackend.displayName}] $cmd")
                appendLine("Exit code: ${res.exitCode}")
                if (res.output.isNotBlank()) {
                    appendLine("--- STDOUT ---")
                    appendLine(res.output)
                }
                if (!res.error.isNullOrBlank()) {
                    appendLine("--- STDERR / ERROR ---")
                    appendLine(res.error)
                }
                appendLine()
            }
            commandOutput = resultText + commandOutput
            isExecuting = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Terminal & AI Integrations", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(
                        onClick = {
                            refreshAllStatuses()
                            scope.launch { snackbarHostState.showSnackbar("Statuses refreshed") }
                        },
                        modifier = Modifier.testTag("refresh_integrations_button")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            // Navigation Tabs
            PrimaryTabRow(selectedTabIndex = selectedTab) {
                tabTitles.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = { Text(title, fontWeight = FontWeight.SemiBold) }
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                when (selectedTab) {
                    0 -> {
                        // ── Tab 0: Direct AVF Terminal Session & Environments ────
                        // Pixel AVF Guest VM Card with 5-State Reporting
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(Icons.Filled.Terminal, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                                        Column {
                                            Text("Pixel AVF Debian Guest VM", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                            Text(
                                                avfGuestState.osPrettyName ?: (if (pixelAvf.isTerminalAppInstalled) "Pixel Linux VM Terminal Installed" else pixelAvf.description),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                            )
                                        }
                                    }

                                    FilledTonalButton(
                                        onClick = { IntegrationsManager.launchPixelTerminal(context) },
                                        modifier = Modifier.testTag("launch_pixel_terminal_btn")
                                    ) {
                                        Text("Open Terminal")
                                    }
                                }

                                // 5 Independent AVF Connection States
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    StateChip("Installed", avfGuestState.isInstalled)
                                    StateChip("Authorized", avfGuestState.isAuthorized)
                                    StateChip("Running", avfGuestState.isRunning)
                                    StateChip("Reachable", avfGuestState.isReachable)
                                    StateChip("Debian Verified", avfGuestState.isExecutionVerified)
                                }

                                if (avfGuestState.installedTools.isNotEmpty()) {
                                    Text(
                                        text = "Discovered Guest Tools: ${avfGuestState.installedTools.joinToString(", ")}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            val token = AppPreferences.getOrCreateMcpAuthToken(context)
                                            val setupCmd = PixelAvfDebianGuest.getGuestDaemonSetupCommand(token)
                                            clipboardManager.setText(AnnotatedString(setupCmd))
                                            scope.launch {
                                                snackbarHostState.showSnackbar(
                                                    "Copied Debian guest daemon setup (port ${PixelAvfDebianGuest.DEFAULT_AGENT_PORT}). Paste in Terminal and enable Port Forwarding."
                                                )
                                            }
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("copy_guest_daemon_setup_btn")
                                    ) {
                                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Copy Guest Daemon Setup (Port ${PixelAvfDebianGuest.DEFAULT_AGENT_PORT})")
                                    }
                                }
                            }
                        }

                        // Probed AVF Guest Security Binaries Card (Kismet, tcpdump, TShark)
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("probed_binaries_card"),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            Icons.Filled.Security,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                        Column {
                                            Text(
                                                "Debian Guest Security Binaries",
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Bold
                                            )
                                            val installedCount = probedBinaries.count { it.isInstalled }
                                            val totalCount = if (probedBinaries.isNotEmpty()) probedBinaries.size else 3
                                            Text(
                                                if (probedBinaries.isEmpty()) "Probe kismet, tcpdump, tshark & tools"
                                                else "$installedCount of $totalCount installed in guest",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }

                                    FilledTonalButton(
                                        onClick = {
                                            scope.launch {
                                                LinuxEnvironmentService.probeInstalledBinaries(context)
                                                snackbarHostState.showSnackbar("Probed AVF guest binaries")
                                            }
                                        },
                                        enabled = !isProbingBinaries,
                                        modifier = Modifier.testTag("probe_avf_binaries_button")
                                    ) {
                                        if (isProbingBinaries) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text("Probing...")
                                        } else {
                                            Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Probe Binaries")
                                        }
                                    }
                                }

                                if (isProbingBinaries) {
                                    LinearProgressIndicator(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("probing_progress_indicator")
                                    )
                                }

                                // List of core probed tools
                                val displayList = if (probedBinaries.isNotEmpty()) {
                                    probedBinaries
                                } else {
                                    // Default initial representation before probe
                                    listOf(
                                        LinuxEnvironmentService.InstalledBinaryInfo(
                                            binary = "kismet",
                                            displayName = "Kismet Wireless IDS",
                                            isInstalled = false,
                                            version = null,
                                            category = LinuxEnvironmentService.ToolCategory.WIFI_AUDIT
                                        ),
                                        LinuxEnvironmentService.InstalledBinaryInfo(
                                            binary = "tcpdump",
                                            displayName = "tcpdump Packet Capture",
                                            isInstalled = false,
                                            version = null,
                                            category = LinuxEnvironmentService.ToolCategory.PACKET_ANALYSIS
                                        ),
                                        LinuxEnvironmentService.InstalledBinaryInfo(
                                            binary = "tshark",
                                            displayName = "TShark Protocol Dissector",
                                            isInstalled = false,
                                            version = null,
                                            category = LinuxEnvironmentService.ToolCategory.PACKET_ANALYSIS
                                        )
                                    )
                                }

                                Column(
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    displayList.forEach { info ->
                                        Surface(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("binary_item_${info.binary}"),
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.surface,
                                            tonalElevation = 2.dp
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                                            ) {
                                                Icon(
                                                    imageVector = when (info.category) {
                                                        LinuxEnvironmentService.ToolCategory.WIFI_AUDIT -> Icons.Filled.Wifi
                                                        LinuxEnvironmentService.ToolCategory.PACKET_ANALYSIS -> Icons.Filled.NetworkCheck
                                                        LinuxEnvironmentService.ToolCategory.SDR_RF -> Icons.Filled.Sensors
                                                        LinuxEnvironmentService.ToolCategory.NETWORK_DISCOVERY -> Icons.Filled.Radar
                                                        LinuxEnvironmentService.ToolCategory.IDS_IPS -> Icons.Filled.Shield
                                                    },
                                                    contentDescription = null,
                                                    tint = if (info.isInstalled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                                    modifier = Modifier.size(24.dp)
                                                )

                                                Column(modifier = Modifier.weight(1f)) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                    ) {
                                                        Text(
                                                            text = info.binary,
                                                            style = MaterialTheme.typography.titleSmall,
                                                            fontWeight = FontWeight.Bold,
                                                            fontFamily = FontFamily.Monospace
                                                        )
                                                        Text(
                                                            text = "(${info.displayName})",
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }

                                                    if (info.isInstalled) {
                                                        if (!info.version.isNullOrBlank()) {
                                                            Text(
                                                                text = "Version: ${info.version}",
                                                                style = MaterialTheme.typography.bodySmall,
                                                                fontWeight = FontWeight.SemiBold,
                                                                fontFamily = FontFamily.Monospace,
                                                                color = Color(0xFF2E7D32)
                                                            )
                                                        }
                                                        if (!info.binaryPath.isNullOrBlank()) {
                                                            Text(
                                                                text = "Path: ${info.binaryPath}",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                fontFamily = FontFamily.Monospace,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                                            )
                                                        }
                                                    } else {
                                                        Text(
                                                            text = "Not found in AVF guest ($ sudo apt install ${info.binary})",
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.8f)
                                                        )
                                                    }
                                                }

                                                // Installed / Missing Status Chip
                                                Surface(
                                                    shape = RoundedCornerShape(12.dp),
                                                    color = if (info.isInstalled) Color(0xFFE8F5E9) else MaterialTheme.colorScheme.surfaceVariant
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                                    ) {
                                                        Icon(
                                                            imageVector = if (info.isInstalled) Icons.Filled.CheckCircle else Icons.Filled.Cancel,
                                                            contentDescription = null,
                                                            tint = if (info.isInstalled) Color(0xFF2E7D32) else MaterialTheme.colorScheme.onSurfaceVariant,
                                                            modifier = Modifier.size(14.dp)
                                                        )
                                                        Text(
                                                            text = if (info.isInstalled) "Installed" else "Missing",
                                                            fontSize = 11.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = if (info.isInstalled) Color(0xFF2E7D32) else MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Termux Linux Userland Card with 5-State Reporting
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(Icons.Filled.Code, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                                        Column {
                                            Text("Termux Userland & TUI", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                            Text(
                                                termuxStatus.statusMessage,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                                            )
                                        }
                                    }

                                    if (termuxStatus.isInstalled) {
                                        FilledTonalButton(
                                            onClick = { TermuxBridge.launchTermux(context) },
                                            modifier = Modifier.testTag("launch_termux_btn")
                                        ) {
                                            Text("Open Termux")
                                        }
                                    }
                                }

                                // 5 Independent Termux Connection States
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    StateChip("Installed", termuxStatus.isInstalled)
                                    StateChip("Permission", termuxStatus.isPermissionGranted)
                                    StateChip("Running", termuxStatus.isRunning)
                                    StateChip("Reachable", termuxStatus.isReachable)
                                    StateChip("Verified", termuxStatus.isExecutionVerified)
                                }

                                if (termuxStatus.installedTools.isNotEmpty()) {
                                    Text(
                                        text = "Discovered Userland Tools: ${termuxStatus.installedTools.joinToString(", ")}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                            }
                        }

                        // Terminal Console Card
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("terminal_console_card"),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Interactive Diagnostic Shell",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    IconButton(
                                        onClick = {
                                            clipboardManager.setText(AnnotatedString(commandOutput))
                                            scope.launch { snackbarHostState.showSnackbar("Copied output") }
                                        },
                                        enabled = commandOutput.isNotBlank()
                                    ) {
                                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copy")
                                    }
                                }

                                // Backend Selector
                                ExposedDropdownMenuBox(
                                    expanded = backendMenuExpanded,
                                    onExpandedChange = { backendMenuExpanded = !backendMenuExpanded }
                                ) {
                                    OutlinedTextField(
                                        value = selectedBackend.displayName,
                                        onValueChange = {},
                                        readOnly = true,
                                        label = { Text("Active Terminal Backend") },
                                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(backendMenuExpanded) },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .menuAnchor()
                                    )
                                    ExposedDropdownMenu(
                                        expanded = backendMenuExpanded,
                                        onDismissRequest = { backendMenuExpanded = false }
                                    ) {
                                        IntegrationsManager.ExecutionBackend.entries.forEach { backend ->
                                            DropdownMenuItem(
                                                text = { Text(backend.displayName) },
                                                onClick = {
                                                    selectedBackend = backend
                                                    backendMenuExpanded = false
                                                }
                                            )
                                        }
                                    }
                                }

                                // Quick Command Presets
                                Text(
                                    text = "Quick Diagnostic Presets:",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    listOf(
                                        "uname -a",
                                        "iw dev",
                                        "cmd wifi status",
                                        "cmd wifi scan-results",
                                        "airmon-ng",
                                        "id",
                                        "cat /proc/version",
                                        "getprop ro.product.model"
                                    ).forEach { cmd ->
                                        AssistChip(
                                            onClick = {
                                                commandInput = cmd
                                                runCommand(cmd)
                                            },
                                            label = { Text(cmd, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
                                        )
                                    }
                                }

                                // Command Input Row
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = commandInput,
                                        onValueChange = { commandInput = it },
                                        label = { Text("Command") },
                                        singleLine = true,
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("command_input_field"),
                                        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace)
                                    )
                                    Button(
                                        onClick = { runCommand(commandInput) },
                                        enabled = !isExecuting && commandInput.isNotBlank(),
                                        modifier = Modifier.testTag("run_command_button")
                                    ) {
                                        if (isExecuting) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp,
                                                color = MaterialTheme.colorScheme.onPrimary
                                            )
                                        } else {
                                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }

                                // Terminal Output Window
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 180.dp, max = 340.dp)
                                        .background(Color(0xFF0D1117), shape = RoundedCornerShape(8.dp))
                                        .padding(12.dp)
                                        .verticalScroll(rememberScrollState())
                                ) {
                                    Text(
                                        text = if (commandOutput.isBlank())
                                            "> Pixel AVF Terminal & Subsystem ready.\n> Type a command or pick a preset above to begin."
                                        else
                                            commandOutput,
                                        color = Color(0xFF58A6FF),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp
                                    )
                                }

                                if (commandOutput.isNotBlank()) {
                                    TextButton(
                                        onClick = { commandOutput = "" },
                                        modifier = Modifier.align(Alignment.End)
                                    ) {
                                        Text("Clear Terminal")
                                    }
                                }
                            }
                        }
                    }

                    1 -> {
                        // ── Tab 1: AI Agent & MCP Bridge ─────────────────────────
                        // ── Tab 1: AI Agent & MCP Bridge ─────────────────────────
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isMcpRunning)
                                    MaterialTheme.colorScheme.primaryContainer
                                else
                                    MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (isMcpRunning) Color(0xFF2EA043) else MaterialTheme.colorScheme.outline,
                                            modifier = Modifier.size(12.dp)
                                        ) {}
                                        Column {
                                            Text(
                                                text = "On-Device MCP Bridge Server",
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold
                                            )
                                            Text(
                                                text = if (isMcpRunning) {
                                                    "Active on port ${mcpServer.port} (${if (mcpServer.isRemoteModeActive) "Tailscale + Loopback" else "Loopback Only"})"
                                                } else {
                                                    "Server Inactive"
                                                },
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                    }

                                    Button(
                                        onClick = {
                                            if (isMcpRunning) {
                                                mcpServer.stop()
                                                try {
                                                    McpBridgeService.stop(context)
                                                } catch (_: Exception) {}
                                                isMcpRunning = mcpServer.isServerRunning()
                                                scope.launch { snackbarHostState.showSnackbar("MCP Server stopped") }
                                            } else {
                                                val started = mcpServer.start(allowRemote = allowRemoteMcp)
                                                isMcpRunning = started
                                                if (started) {
                                                    try {
                                                        McpBridgeService.start(context, allowRemoteMcp)
                                                    } catch (_: Exception) {
                                                        // Foreground service promotion is best-effort if restricted
                                                    }
                                                    scope.launch { snackbarHostState.showSnackbar("MCP Server listening on port ${mcpServer.port}") }
                                                } else {
                                                    val err = mcpServer.lastError ?: "Failed to bind port ${mcpServer.port}"
                                                    scope.launch { snackbarHostState.showSnackbar(err) }
                                                }
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = if (isMcpRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                        ),
                                        modifier = Modifier.testTag("toggle_mcp_server_button")
                                    ) {
                                        Text(if (isMcpRunning) "Stop" else "Start Server")
                                    }
                                }

                                if (mcpServer.lastError != null) {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.errorContainer,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                                            Text(
                                                text = mcpServer.lastError ?: "Server error",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onErrorContainer
                                            )
                                        }
                                    }
                                }

                                HorizontalDivider()

                                // 7 Independent Connection States
                                Text("Independent Connection States:", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    StateChip("Local MCP", isMcpRunning)
                                    StateChip("Tailnet Connected", tailscaleStatus.isConnected)
                                    StateChip("Remote Enabled", allowRemoteMcp)
                                    StateChip("Remote Reachable", isMcpRunning && mcpServer.isRemoteModeActive && tailscaleStatus.isConnected)
                                    StateChip("Client Authenticated", mcpServer.lastAuthenticatedClient != null)
                                    StateChip("Debian Available", avfGuestState.isReachable)
                                    StateChip("Debian Verified", avfGuestState.isExecutionVerified)
                                }

                                HorizontalDivider()

                                // Remote Tailscale Policy Switch
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Allow Tailscale Remote Connections", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            text = if (allowRemoteMcp) {
                                                "Exposing to Tailnet clients (100.64.0.0/10 & fd7a:115c:a1e0::/48). WAN and untrusted LAN are blocked."
                                            } else {
                                                "Restricted to local loopback (127.0.0.1) only."
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Switch(
                                        checked = allowRemoteMcp,
                                        onCheckedChange = { enable ->
                                            allowRemoteMcp = enable
                                            AppPreferences.main(context).edit().putBoolean(AppPreferences.KEY_MCP_ALLOW_REMOTE, enable).apply()
                                            if (isMcpRunning) {
                                                val restarted = mcpServer.start(allowRemote = enable)
                                                isMcpRunning = restarted
                                                if (restarted) {
                                                    try {
                                                        McpBridgeService.start(context, enable)
                                                    } catch (_: Exception) {}
                                                }
                                            }
                                        },
                                        modifier = Modifier.testTag("mcp_remote_switch")
                                    )
                                }

                                // Remote Session Permission Mode Selector
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        "Remote Session Permission Mode",
                                        fontWeight = FontWeight.SemiBold,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        AppPreferences.McpPermissionMode.entries.forEach { mode ->
                                            FilterChip(
                                                selected = mcpPermissionMode == mode,
                                                onClick = {
                                                    mcpPermissionMode = mode
                                                    AppPreferences.setMcpPermissionMode(context, mode)
                                                    scope.launch {
                                                        snackbarHostState.showSnackbar("Remote session mode: ${mode.displayName}")
                                                    }
                                                },
                                                label = { Text(mode.displayName, fontSize = 12.sp) },
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .testTag("mcp_mode_${mode.id}")
                                            )
                                        }
                                    }
                                    Text(
                                        text = mcpPermissionMode.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                // Active Endpoints Display
                                val preferredTailnetIp = TailscaleDetector.getPreferredTailscaleIp(tailscaleStatus)
                                val formattedTailnetHost = preferredTailnetIp?.let { TailscaleDetector.formatHostForUrl(it) }

                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("Connection Endpoints:", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)

                                        if (allowRemoteMcp && formattedTailnetHost != null) {
                                            Text("• Tailnet MCP URL: http://$formattedTailnetHost:${mcpServer.port}/mcp", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                            Text("• Tailnet Sessions: http://$formattedTailnetHost:${mcpServer.port}/api/sessions", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                            Text("• Tailnet Terminal: http://$formattedTailnetHost:${mcpServer.port}/api/terminal", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                        }

                                        Text("• Localhost MCP: http://127.0.0.1:${mcpServer.port}/mcp", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                        Text("• Host Bridge: adb forward tcp:${mcpServer.port} tcp:${mcpServer.port}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = MaterialTheme.colorScheme.secondary)
                                        Text("• Threat Logs: http://127.0.0.1:${mcpServer.port}/api/threats", fontFamily = FontFamily.Monospace, fontSize = 12.sp)

                                        if (mcpServer.lastAuthenticatedClient != null) {
                                            Text("• Last Authenticated Client: ${mcpServer.lastAuthenticatedClient}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Color(0xFF2E7D32))
                                        }
                                    }
                                }

                                // Copy Config & Token Rotation Buttons
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            val endpoint = if (allowRemoteMcp && formattedTailnetHost != null) {
                                                "http://$formattedTailnetHost:${mcpServer.port}/mcp"
                                            } else {
                                                "http://127.0.0.1:${mcpServer.port}/mcp"
                                            }
                                            val configJson = """
{
  "mcpServers": {
    "wscanplus-avf": {
      "url": "$endpoint",
      "headers": {
        "Authorization": "Bearer $mcpAuthToken"
      }
    }
  }
}
                                            """.trimIndent()
                                            clipboardManager.setText(AnnotatedString(configJson))
                                            scope.launch { snackbarHostState.showSnackbar("Copied MCP config ($endpoint)") }
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("copy_mcp_config_button")
                                    ) {
                                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(if (allowRemoteMcp && formattedTailnetHost != null) "Copy Tailnet MCP" else "Copy MCP Config")
                                    }

                                    OutlinedButton(
                                        onClick = {
                                            val hostStr = if (allowRemoteMcp && formattedTailnetHost != null) formattedTailnetHost else "127.0.0.1"
                                            val curlCmd = "curl -X GET http://$hostStr:${mcpServer.port}/api/sessions -H \"Authorization: Bearer $mcpAuthToken\""
                                            clipboardManager.setText(AnnotatedString(curlCmd))
                                            scope.launch { snackbarHostState.showSnackbar("Copied authenticated CLI command") }
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("copy_cli_command_button")
                                    ) {
                                        Icon(Icons.Filled.Code, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Copy CLI Command")
                                    }
                                }

                                OutlinedButton(
                                    onClick = {
                                        mcpAuthToken = AppPreferences.rotateMcpAuthToken(context)
                                        mcpServer.clearAuthenticatedClient()
                                        scope.launch {
                                            snackbarHostState.showSnackbar("MCP auth token rotated. Re-copy config and restart guest daemon with new token.")
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("rotate_mcp_token_button")
                                ) {
                                    Icon(Icons.Filled.VpnKey, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Rotate Auth Token (Revoke Remote Sessions)")
                                }

                                if (mcpServer.totalQueriesHandled > 0) {
                                    Text(
                                        text = "Activity: ${mcpServer.totalQueriesHandled} requests handled (Last: ${mcpServer.lastQuerySummary})",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }

                        // Active Remote Guest Sessions Card
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "Active Remote Sessions (${activeSessions.size})",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    TextButton(
                                        onClick = { activeSessions = LinuxEnvironmentService.getActiveSessions() },
                                        modifier = Modifier.testTag("refresh_remote_sessions_button")
                                    ) {
                                        Text("Refresh")
                                    }
                                }

                                if (activeSessions.isEmpty()) {
                                    Text(
                                        text = "No background guest tool sessions running. Remote Tailscale MCP clients in Guarded or Full mode can start tracked sessions via wscan_session_start or POST /api/sessions/start.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else {
                                    activeSessions.forEach { session ->
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(10.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = "${session.sessionName} (${session.toolId})",
                                                        fontWeight = FontWeight.SemiBold,
                                                        style = MaterialTheme.typography.bodyMedium
                                                    )
                                                    Text(
                                                        text = "ID: ${session.sessionId} • PID: ${session.pid ?: "n/a"} • ${session.executionChannel}",
                                                        fontFamily = FontFamily.Monospace,
                                                        fontSize = 11.sp,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                TextButton(
                                                    onClick = {
                                                        scope.launch {
                                                            val stopped = LinuxEnvironmentService.stopToolSession(
                                                                context = context,
                                                                sessionId = session.sessionId,
                                                                authToken = mcpAuthToken
                                                            )
                                                            activeSessions = LinuxEnvironmentService.getActiveSessions()
                                                            snackbarHostState.showSnackbar(
                                                                if (stopped) "Stopped session ${session.sessionId}"
                                                                else "Could not stop session ${session.sessionId}"
                                                            )
                                                        }
                                                    },
                                                    modifier = Modifier.testTag("stop_session_${session.sessionId}")
                                                ) {
                                                    Text("Stop", color = MaterialTheme.colorScheme.error)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // MCP Tools Showcase
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text("Exposed MCP Tools for AI Agents", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)

                                McpToolItem(
                                    name = "wscan_session_start / list / stop",
                                    desc = "Manage tracked allowlisted Debian guest sessions with verified PID lifecycle control (Guarded / Full)."
                                )
                                McpToolItem(
                                    name = "avf_run_command",
                                    desc = "Direct shell execution in the Pixel AVF Debian guest (requires Full Shell permission mode)."
                                )
                                McpToolItem(
                                    name = "wscan_wifi_diagnostics",
                                    desc = "Inspect real Android Wi-Fi scan readiness, Location toggle, permissions, and API capability tier."
                                )
                                McpToolItem(
                                    name = "wscan_get_threats / wscan_analyze_threats",
                                    desc = "Inspect captured Wi-Fi threats (Evil Twin, Deauth Floods, PMKID, KRACK) and run heuristic audits."
                                )
                                McpToolItem(
                                    name = "wscan_system_status",
                                    desc = "Returns Pixel AVF, Tailscale, Shizuku, Root, permission mode, and active session status."
                                )
                            }
                        }
                    }

                    2 -> {
                        // ── Tab 2: System Status & Hardware Cards ────────────────
                        StatusOverviewRow(
                            pixelAvf = pixelAvf,
                            shizuku = shizukuStatus,
                            root = rootInfo,
                            adb = adbInfo
                        )

                        // Pixel AVF Card
                        IntegrationCard(
                            title = "Native Pixel AVF Linux Terminal",
                            subtitle = "Google Pixel Linux Virtual Machine (Debian/Ubuntu)",
                            icon = Icons.Filled.Computer,
                            isActive = pixelAvf.isTerminalAppInstalled,
                            statusText = if (pixelAvf.isTerminalAppInstalled) "Installed & Ready"
                            else if (pixelAvf.isPixelDevice && pixelAvf.isAvfSupported) "Available in Developer Options"
                            else if (pixelAvf.isAvfSupported) "AVF Supported"
                            else "Unavailable",
                            color = MaterialTheme.colorScheme.primary
                        ) {
                            Text(text = pixelAvf.description, style = MaterialTheme.typography.bodySmall)
                            Text(
                                text = "Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (${pixelAvf.androidVersion})",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        val launched = IntegrationsManager.launchPixelTerminal(context)
                                        if (!launched) {
                                            scope.launch { snackbarHostState.showSnackbar("Enable in Developer options.") }
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Filled.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (pixelAvf.isTerminalAppInstalled) "Launch App" else "Enable in Settings")
                                }
                                OutlinedButton(onClick = { IntegrationsManager.openDeveloperSettings(context) }) {
                                    Text("Dev Options")
                                }
                            }
                        }

                        // Shizuku Card
                        IntegrationCard(
                            title = "Shizuku Privileged ADB Service",
                            subtitle = "User-space ADB daemon without root",
                            icon = Icons.Filled.Security,
                            isActive = shizukuStatus.isPermissionGranted,
                            statusText = shizukuStatus.statusMessage,
                            color = MaterialTheme.colorScheme.secondary
                        ) {
                            Text(
                                text = "Bypasses Android Wi-Fi scan throttling (4 scans / 2 min) and grants elevated access to Wi-Fi management APIs.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        if (!shizukuStatus.isBinderAlive) {
                                            scope.launch { snackbarHostState.showSnackbar("Shizuku is not running.") }
                                        } else {
                                            IntegrationsManager.requestShizukuPermission()
                                        }
                                    },
                                    enabled = !shizukuStatus.isPermissionGranted,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Filled.LockOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (shizukuStatus.isPermissionGranted) "Granted" else "Request Permission")
                                }
                            }
                        }

                        // Root Card
                        IntegrationCard(
                            title = "Root Access (Superuser)",
                            subtitle = rootInfo.rootManager ?: "Direct su binary",
                            icon = Icons.Filled.Bolt,
                            isActive = rootInfo.isSuBinaryFound,
                            statusText = if (rootInfo.isSuBinaryFound) "Detected (${rootInfo.rootManager ?: "su"})" else "No root found",
                            color = MaterialTheme.colorScheme.tertiary
                        ) {
                            Text(
                                text = "Required for raw 802.11 monitor mode (airmon-ng), packet injection, and hardware Wi-Fi dongles.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        scope.launch {
                                            val res = IntegrationsManager.testRootAccess()
                                            if (res.success) {
                                                snackbarHostState.showSnackbar("Root Verified: ${res.output}")
                                            } else {
                                                snackbarHostState.showSnackbar("Root Failed: ${res.error}")
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Filled.VerifiedUser, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Verify Root Access")
                                }
                            }
                        }

                        // Wireless ADB Card
                        IntegrationCard(
                            title = "Wireless & ADB Debugging",
                            subtitle = "Local wireless ADB shell & remote connectivity",
                            icon = Icons.Filled.Wifi,
                            isActive = adbInfo.isWirelessAdbEnabled,
                            statusText = if (adbInfo.isWirelessAdbEnabled) "Wireless Debugging Active"
                            else if (adbInfo.isUsbDebuggingEnabled) "USB Debugging Enabled"
                            else "Debugging Inactive",
                            color = MaterialTheme.colorScheme.secondary
                        ) {
                            Text(text = adbInfo.statusDescription, style = MaterialTheme.typography.bodySmall)
                            Button(
                                onClick = { IntegrationsManager.openDeveloperSettings(context) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Filled.SettingsEthernet, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Wireless Debugging Settings")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun McpToolItem(name: String, desc: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(name, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
            Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun StatusOverviewRow(
    pixelAvf: IntegrationsManager.PixelAvfInfo,
    shizuku: IntegrationsManager.ShizukuStatus,
    root: IntegrationsManager.RootInfo,
    adb: IntegrationsManager.AdbInfo
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        StatusBadge("Pixel AVF", pixelAvf.isTerminalAppInstalled, if (pixelAvf.isTerminalAppInstalled) "VM Ready" else "Available")
        StatusBadge("Shizuku", shizuku.isPermissionGranted, if (shizuku.isPermissionGranted) "Active" else "Pending")
        StatusBadge("Root", root.isSuBinaryFound, if (root.isSuBinaryFound) (root.rootManager ?: "su") else "None")
        StatusBadge("Wireless ADB", adb.isWirelessAdbEnabled, if (adb.isWirelessAdbEnabled) "Active" else "Off")
    }
}

@Composable
private fun StatusBadge(label: String, isActive: Boolean, valueText: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isActive) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(
                        color = if (isActive) Color(0xFF2EA043) else Color(0xFF8B949E),
                        shape = RoundedCornerShape(4.dp)
                    )
            )
            Column {
                Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                Text(valueText, style = MaterialTheme.typography.labelSmall, fontSize = 10.sp)
            }
        }
    }
}

@Composable
private fun IntegrationCard(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    isActive: Boolean,
    statusText: String,
    color: Color,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = color.copy(alpha = 0.15f),
                        modifier = Modifier.size(36.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
                        }
                    }
                    Column {
                        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (isActive) Color(0xFF2EA043).copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Text(
                        text = statusText,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isActive) Color(0xFF2EA043) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            content()
        }
    }
}

@Composable
private fun StateChip(label: String, isOk: Boolean) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isOk) Color(0xFF2EA043).copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(
                        color = if (isOk) Color(0xFF2EA043) else Color(0xFF8B949E),
                        shape = RoundedCornerShape(3.dp)
                    )
            )
            Text(
                text = label,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isOk) Color(0xFF1B6B2F) else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

