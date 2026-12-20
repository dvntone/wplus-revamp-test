package com.wscanplus.android.core

import android.content.Context
import android.util.Log
import com.wscanplus.android.data.db.AppDatabase
import com.wscanplus.android.data.db.ThreatLog
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AgentMcpServer – on-device Model Context Protocol (MCP) and REST bridge server.
 *
 * Allows CLI AI agents (Claude Code, Gemini CLI, local terminal agents, GlassHaven / SSH Haven)
 * and local network tools to:
 * 1. Execute commands directly in the Pixel AVF Linux VM or terminal environments.
 * 2. Query real-time Wi-Fi threat detections (Evil Twin, Deauth Floods, PMKID, KRACK).
 * 3. Trigger threat analysis and security remediation audits.
 * 4. Trigger Wi-Fi scans and export PCAP / CSV logs.
 */
data class McpAgentActivity(
    val id: String = java.util.UUID.randomUUID().toString(),
    val timestamp: Long = System.currentTimeMillis(),
    val clientName: String,
    val toolName: String,
    val latencyMs: Long,
    val status: String = "ok",
    val summary: String = "",
)

class AgentMcpServer(private val context: Context, val port: Int = 8080) {

    private val isRunning = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    var lastQueryTimestamp: Long = 0
        private set
    var totalQueriesHandled: Int = 0
        private set
    var lastQuerySummary: String = "No requests yet"
        private set
    var lastError: String? = null
        private set
    var lastAuthenticatedClient: String? = null
        private set
    var lastAuthenticatedTimestamp: Long = 0L
        private set
    var isRemoteModeActive: Boolean = false
        private set
    var activeBoundAddress: String = "127.0.0.1"
        private set

    val agentActivities = kotlinx.coroutines.flow.MutableStateFlow<List<McpAgentActivity>>(
        emptyList()
    )

    fun recordActivity(clientName: String, toolName: String, latencyMs: Long, status: String, summary: String) {
        val entry = McpAgentActivity(
            clientName = clientName,
            toolName = toolName,
            latencyMs = latencyMs,
            status = status,
            summary = summary
        )
        agentActivities.value = (listOf(entry) + agentActivities.value).take(50)
    }

    fun isServerRunning(): Boolean = isRunning.get()

    /**
     * Clears tracked authenticated client metadata (invoked when rotating the MCP bearer token).
     */
    fun clearAuthenticatedClient() {
        lastAuthenticatedClient = null
        lastAuthenticatedTimestamp = 0L
    }

    /**
     * Evaluates whether an MCP tool is permitted under the active [AppPreferences.McpPermissionMode].
     */
    fun isToolAllowedInMode(toolName: String, mode: AppPreferences.McpPermissionMode): Boolean {
        return when (mode) {
            AppPreferences.McpPermissionMode.READ_ONLY -> toolName in READ_ONLY_TOOLS
            AppPreferences.McpPermissionMode.GUARDED -> toolName in READ_ONLY_TOOLS || toolName in GUARDED_MUTATION_TOOLS
            AppPreferences.McpPermissionMode.FULL -> true
        }
    }

    /**
     * Start the on-device MCP / REST bridge server.
     * When [allowRemote] is false (default), binds strictly to loopback 127.0.0.1.
     * When [allowRemote] is true, binds to 0.0.0.0 while enforcing Tailscale CGNAT IP allowlist filtering.
     */
    fun start(allowRemote: Boolean = AppPreferences.isMcpAllowRemoteEnabled(context)): Boolean {
        if (isRunning.get()) {
            if (isRemoteModeActive == allowRemote) return true
            stop()
        }

        lastError = null
        return try {
            val bindHost = if (allowRemote) "0.0.0.0 / ::" else "127.0.0.1"
            val socket = if (allowRemote) {
                // Wildcard dual-stack bind accepts both Tailscale IPv4 (100.64.0.0/10) and IPv6 ULA (fd7a:115c:a1e0::/48)
                ServerSocket(port, 50)
            } else {
                ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))
            }
            serverSocket = socket
            isRunning.set(true)
            isRemoteModeActive = allowRemote
            activeBoundAddress = bindHost

            serverJob = scope.launch {
                val modeLabel = if (allowRemote) "Tailscale + Loopback ($bindHost:$port)" else "Strict Loopback (127.0.0.1:$port)"
                Log.i(TAG, "Agent MCP Server listening on $modeLabel")
                while (isActive && isRunning.get()) {
                    try {
                        val client = socket.accept()
                        launch {
                            handleClient(client)
                        }
                    } catch (e: Exception) {
                        if (!isRunning.get()) break
                        Log.w(TAG, "Accept error: ${e.message}")
                    }
                }
            }
            true
        } catch (e: java.net.BindException) {
            val msg = "Port conflict: Port $port is already bound by another service."
            Log.e(TAG, msg, e)
            lastError = msg
            isRunning.set(false)
            false
        } catch (e: Exception) {
            val msg = "Failed to start Agent MCP Server on port $port: ${e.message}"
            Log.e(TAG, msg, e)
            lastError = msg
            isRunning.set(false)
            false
        }
    }

    /**
     * Stop the server and release sockets and coroutines.
     */
    fun stop() {
        isRunning.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverJob?.cancel()
        serverSocket = null
        Log.i(TAG, "Agent MCP Server stopped")
    }

    /**
     * Validates an authorization token in constant time against the secure persistent secret in AppPreferences.
     */
    fun validateToken(tokenCandidate: String?): Boolean {
        if (tokenCandidate.isNullOrBlank()) return false
        val expected = AppPreferences.getOrCreateMcpAuthToken(context).trim()
        if (expected.isEmpty()) return false
        val clean = tokenCandidate.trim()
            .removePrefix("Bearer ")
            .removePrefix("bearer ")
            .trim()
        return AppPreferences.constantTimeEquals(clean, expected)
    }

    /**
     * Reads a CRLF-terminated HTTP header line from a raw byte stream without over-buffering into the body.
     */
    private fun readHttpLine(input: BufferedInputStream, maxBytes: Int): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (baos.size() < maxBytes) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString(Charsets.UTF_8.name())
            }
            if (b == '\n'.code) {
                val raw = baos.toByteArray()
                val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, len, Charsets.UTF_8)
            }
            baos.write(b)
            prev = b
        }
        throw IllegalArgumentException("HTTP header line exceeded maximum length")
    }

    /**
     * Handle incoming HTTP / MCP request with zero-trust token authentication and Tailscale / loopback enforcement.
     */
    private suspend fun handleClient(client: Socket) = withContext(Dispatchers.IO) {
        var clientOrigin: String? = null
        try {
            // Enforce Tailscale and loopback network boundary using the active bound mode
            val remoteAddr = client.inetAddress
            val allowRemote = isRemoteModeActive
            if (!TailscaleDetector.isAuthorizedClientAddress(remoteAddr, allowRemote)) {
                Log.w(TAG, "Rejected unauthorized origin connection attempt from ${remoteAddr.hostAddress} (remoteAllowed=$allowRemote)")
                client.close()
                return@withContext
            }

            client.soTimeout = 15000
            val input = BufferedInputStream(client.getInputStream())
            val out = OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8)

            val requestLine = try {
                readHttpLine(input, MAX_HEADER_LINE_BYTES)
            } catch (_: IllegalArgumentException) {
                sendResponse(out, 414, "URI Too Long", "application/json", """{"error":"Request line too long"}""", null)
                return@withContext
            } ?: return@withContext

            val parts = requestLine.split(" ")
            if (parts.size < 2) return@withContext

            val method = parts[0].uppercase()
            val rawPath = parts[1]
            val path = rawPath.substringBefore("?")

            // Read headers with total header count/size cap
            var contentLength = 0
            var invalidContentLength = false
            val headers = mutableMapOf<String, String>()
            var headerBytes = requestLine.length
            var headerCount = 0
            while (true) {
                val line = try {
                    readHttpLine(input, MAX_HEADER_LINE_BYTES)
                } catch (_: IllegalArgumentException) {
                    sendResponse(out, 431, "Request Header Fields Too Large", "application/json", """{"error":"Header too large"}""", null)
                    return@withContext
                } ?: break
                if (line.isEmpty()) break
                headerBytes += line.length
                headerCount++
                if (headerBytes > MAX_TOTAL_HEADER_BYTES || headerCount > MAX_HEADER_COUNT) {
                    sendResponse(out, 431, "Request Header Fields Too Large", "application/json", """{"error":"Headers exceed limit"}""", null)
                    return@withContext
                }
                val colonIdx = line.indexOf(':')
                if (colonIdx > 0) {
                    val k = line.substring(0, colonIdx).trim().lowercase()
                    val v = line.substring(colonIdx + 1).trim()
                    headers[k] = v
                    if (k == "content-length") {
                        val parsed = v.toIntOrNull()
                        if (parsed == null || parsed < 0) {
                            invalidContentLength = true
                        } else {
                            contentLength = parsed
                        }
                    }
                }
            }

            clientOrigin = headers["origin"]

            if (invalidContentLength) {
                sendResponse(out, 400, "Bad Request", "application/json", """{"error":"Invalid Content-Length header"}""", clientOrigin)
                return@withContext
            }
            if (contentLength > MAX_BODY_BYTES) {
                sendResponse(out, 413, "Payload Too Large", "application/json", """{"error":"Request body exceeds $MAX_BODY_BYTES byte limit"}""", clientOrigin)
                return@withContext
            }

            // Read exact Content-Length bytes (UTF-8 safe)
            val body = if (contentLength > 0) {
                val buf = ByteArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val r = input.read(buf, readTotal, contentLength - readTotal)
                    if (r == -1) break
                    readTotal += r
                }
                String(buf, 0, readTotal, Charsets.UTF_8)
            } else ""

            val bodyJson = if (body.isNotBlank()) {
                try { JSONObject(body) } catch (_: Exception) { null }
            } else null

            // Handle CORS preflight
            if (method == "OPTIONS") {
                sendResponse(out, 204, "No Content", "text/plain", "", clientOrigin)
                return@withContext
            }

            lastQueryTimestamp = System.currentTimeMillis()
            totalQueriesHandled++

            // Security check: Accept tokens ONLY via HTTP headers or request body (never URL query strings)
            val authHeader = headers["authorization"] ?: headers["x-mcp-token"] ?: ""
            val bodyToken = bodyJson?.optString("token")?.ifBlank { null }
                ?: bodyJson?.optString("authToken")?.ifBlank { null }
            val candidateToken = authHeader.ifBlank { bodyToken ?: "" }

            val isAuthorized = validateToken(candidateToken)
            if (isAuthorized) {
                lastAuthenticatedClient = remoteAddr.hostAddress
                lastAuthenticatedTimestamp = System.currentTimeMillis()
            }

            when {
                // Lightweight Health Check (minimal liveness info; detailed state requires auth on /status)
                path == "/health" && method == "GET" -> {
                    lastQuerySummary = "REST: /health"
                    val tailscale = TailscaleDetector.detect(context)
                    val resp = JSONObject().apply {
                        put("status", "UP")
                        put("loopbackOnly", !isRemoteModeActive)
                        put("remoteModeActive", isRemoteModeActive)
                        put("tailscaleConnected", tailscale.isConnected)
                        put("authRequired", true)
                    }
                    sendResponse(out, 200, "OK", "application/json", resp.toString(), clientOrigin)
                }

                // MCP Endpoint: JSON-RPC 2.0 (allows discovery, but all tools/call strictly check token)
                path == "/mcp" || path == "/rpc" -> {
                    lastQuerySummary = "MCP Protocol Request"
                    val responseJson = handleMcpRequest(body, isAuthorized, remoteAddr.hostAddress)
                    sendResponse(out, 200, "OK", "application/json", responseJson, clientOrigin)
                }

                // REST: Terminal execution in AVF or selected backend (Strictly Authenticated)
                path == "/api/terminal" && method == "POST" -> {
                    lastQuerySummary = "REST: /api/terminal"
                    val reqJson = bodyJson ?: JSONObject()
                    val inlineToken = reqJson.optString("token").ifBlank { reqJson.optString("authToken") }
                    val isTerminalAuthorized = isAuthorized || validateToken(inlineToken)

                    if (!isTerminalAuthorized) {
                        Log.w(TAG, "Unauthorized /api/terminal invocation attempt from ${client.inetAddress.hostAddress}")
                        val errResp = JSONObject().apply {
                            put("success", false)
                            put("exitCode", 401)
                            put("error", "Unauthorized: Valid authorization token required for command execution. Provide Authorization: Bearer <token> or 'token' in request body.")
                            put("status", 401)
                        }
                        sendResponse(out, 401, "Unauthorized", "application/json", errResp.toString(), clientOrigin)
                        return@withContext
                    }
                    lastAuthenticatedClient = remoteAddr.hostAddress
                    lastAuthenticatedTimestamp = System.currentTimeMillis()

                    val permissionMode = AppPreferences.getMcpPermissionMode(context)
                    if (permissionMode != AppPreferences.McpPermissionMode.FULL) {
                        val resp = JSONObject().apply {
                            put("success", false)
                            put("exitCode", 403)
                            put("output", "")
                            put("error", "Raw shell execution via /api/terminal requires FULL remote session permission mode (current mode: ${permissionMode.displayName}).")
                            put("permissionMode", permissionMode.id)
                            put("status", 403)
                        }
                        sendResponse(out, 403, "Forbidden", "application/json", resp.toString(), clientOrigin)
                        return@withContext
                    }

                    val cmd = reqJson.optString("command", "uname -a")
                    val backendName = reqJson.optString("backend", "PIXEL_AVF")
                    val backend = try {
                        IntegrationsManager.ExecutionBackend.valueOf(backendName.uppercase())
                    } catch (_: Exception) {
                        IntegrationsManager.ExecutionBackend.PIXEL_AVF
                    }

                    val allowRoot = AppPreferences.isMcpAllowRootEnabled(context)
                    // Enforce policy: Root execution over MCP must be explicitly enabled
                    if (backend == IntegrationsManager.ExecutionBackend.ROOT && !allowRoot) {
                        val resp = JSONObject().apply {
                            put("success", false)
                            put("exitCode", 403)
                            put("output", "")
                            put("error", "Root command execution via MCP is disabled by default for device security. Enable in Settings.")
                            put("backend", backend.displayName)
                            put("status", 403)
                        }
                        sendResponse(out, 403, "Forbidden", "application/json", resp.toString(), clientOrigin)
                        return@withContext
                    }

                    val res = IntegrationsManager.executeDiagnostic(
                        context = context,
                        backend = backend,
                        command = cmd,
                        allowRoot = allowRoot,
                        allowHostShellFallback = false
                    )
                    val resp = JSONObject().apply {
                        put("success", res.success)
                        put("exitCode", res.exitCode)
                        put("output", res.output)
                        put("error", res.error ?: "")
                        put("command", cmd)
                        put("backend", backend.displayName)
                    }
                    sendResponse(out, 200, "OK", "application/json", resp.toString(), clientOrigin)
                }

                // All other API endpoints (including /status) require isAuthorized
                !isAuthorized -> {
                    Log.w(TAG, "Unauthorized request attempt to $path from ${client.inetAddress.hostAddress}")
                    val errResp = JSONObject().apply {
                        put("error", "Unauthorized")
                        put("message", "Valid Bearer token required. Configure Authorization: Bearer <token>")
                        put("status", 401)
                    }
                    sendResponse(out, 401, "Unauthorized", "application/json", errResp.toString(), clientOrigin)
                }

                // Authenticated System Status
                (path == "/status" || path == "/api/status") && method == "GET" -> {
                    lastQuerySummary = "REST: /status"
                    val pixelAvf = IntegrationsManager.getPixelAvfInfo(context)
                    val shizuku = IntegrationsManager.getShizukuStatus(context)
                    val root = IntegrationsManager.getRootInfo(context)
                    val adb = IntegrationsManager.getAdbInfo(context)
                    val tailscale = TailscaleDetector.detect(context)

                    val resp = JSONObject().apply {
                        put("app", "wscan+")
                        put("version", "1.0.0")
                        put("loopbackOnly", !isRemoteModeActive)
                        put("bindAddress", activeBoundAddress)
                        put("remoteModeActive", isRemoteModeActive)
                        put("tailscale", JSONObject().apply {
                            put("installed", tailscale.isInstalled)
                            put("vpnActive", tailscale.isVpnActive)
                            put("connected", tailscale.isConnected)
                            put("ipv4", tailscale.tailscaleIpv4)
                            put("ipv6", tailscale.tailscaleIpv6)
                            put("interface", tailscale.interfaceName)
                            put("statusMessage", tailscale.statusMessage)
                        })
                        put("authRequired", true)
                        put("permissionMode", AppPreferences.getMcpPermissionMode(context).id)
                        put("activeSessionCount", LinuxEnvironmentService.getActiveSessions().size)
                        put("lastAuthenticatedClient", lastAuthenticatedClient ?: "none")
                        put("pixelAvf", JSONObject().apply {
                            put("isPixel", pixelAvf.isPixelDevice)
                            put("avfSupported", pixelAvf.isAvfSupported)
                            put("terminalInstalled", pixelAvf.isTerminalAppInstalled)
                            put("description", pixelAvf.description)
                        })
                        put("shizuku", JSONObject().apply {
                            put("running", shizuku.isBinderAlive)
                            put("permissionGranted", shizuku.isPermissionGranted)
                            put("version", shizuku.version)
                        })
                        put("root", JSONObject().apply {
                            put("available", root.isSuBinaryFound)
                            put("manager", root.rootManager ?: "none")
                            put("mcpRootAllowed", AppPreferences.isMcpAllowRootEnabled(context))
                        })
                        put("wirelessAdb", JSONObject().apply {
                            put("enabled", adb.isWirelessAdbEnabled)
                            put("usbEnabled", adb.isUsbDebuggingEnabled)
                        })
                    }
                    sendResponse(out, 200, "OK", "application/json", resp.toString(), clientOrigin)
                }

                // REST: Remote Session List (Authenticated, allowed in all permission modes)
                path == "/api/sessions" && method == "GET" -> {
                    lastQuerySummary = "REST: /api/sessions"
                    val sessions = LinuxEnvironmentService.getActiveSessions()
                    val now = System.currentTimeMillis()
                    val arr = JSONArray()
                    sessions.forEach { s ->
                        arr.put(JSONObject().apply {
                            put("sessionId", s.sessionId)
                            put("toolId", s.toolId)
                            put("sessionName", s.sessionName)
                            put("pid", s.pid ?: JSONObject.NULL)
                            put("executionChannel", s.executionChannel)
                            put("isRunning", s.isRunning)
                            put("uptimeSeconds", ((now - s.startTimeMs).coerceAtLeast(0L)) / 1000L)
                        })
                    }
                    val resp = JSONObject().apply {
                        put("count", sessions.size)
                        put("permissionMode", AppPreferences.getMcpPermissionMode(context).id)
                        put("sessions", arr)
                    }
                    sendResponse(out, 200, "OK", "application/json", resp.toString(), clientOrigin)
                }

                // REST: Start Remote Guest Tool Session (Requires GUARDED or FULL mode)
                path == "/api/sessions/start" && method == "POST" -> {
                    lastQuerySummary = "REST: /api/sessions/start"
                    val mode = AppPreferences.getMcpPermissionMode(context)
                    if (mode == AppPreferences.McpPermissionMode.READ_ONLY) {
                        val err = JSONObject().apply {
                            put("success", false)
                            put("error", "Starting remote sessions is blocked in Read-Only permission mode.")
                            put("permissionMode", mode.id)
                            put("status", 403)
                        }
                        sendResponse(out, 403, "Forbidden", "application/json", err.toString(), clientOrigin)
                        return@withContext
                    }
                    val reqJson = bodyJson ?: JSONObject()
                    val toolId = reqJson.optString("toolId", "").trim()
                    val sessionName = reqJson.optString("sessionName", toolId.ifBlank { "remote-session" }).trim()
                    val argsArr = reqJson.optJSONArray("arguments")
                    val argsList = mutableListOf<String>()
                    if (argsArr != null) {
                        for (i in 0 until argsArr.length()) {
                            argsList.add(argsArr.optString(i))
                        }
                    }
                    if (toolId.isBlank()) {
                        sendResponse(out, 400, "Bad Request", "application/json", """{"success":false,"error":"toolId is required"}""", clientOrigin)
                        return@withContext
                    }
                    val verifiedToken = AppPreferences.getOrCreateMcpAuthToken(context)
                    val session = LinuxEnvironmentService.startToolSession(
                        context = context,
                        toolId = toolId,
                        arguments = argsList,
                        sessionName = sessionName,
                        authToken = verifiedToken
                    )
                    val resp = JSONObject().apply {
                        put("success", session.isRunning)
                        put("sessionId", session.sessionId)
                        put("toolId", session.toolId)
                        put("sessionName", session.sessionName)
                        put("pid", session.pid ?: JSONObject.NULL)
                        put("executionChannel", session.executionChannel)
                    }
                    val statusCode = if (session.isRunning) 200 else if (session.executionChannel == "SANDBOX_VALIDATOR") 403 else 502
                    val statusText = when (statusCode) {
                        200 -> "OK"
                        403 -> "Forbidden"
                        else -> "Bad Gateway"
                    }
                    sendResponse(out, statusCode, statusText, "application/json", resp.toString(), clientOrigin)
                }

                // REST: Stop Remote Guest Tool Session by ID (Requires GUARDED or FULL mode)
                path == "/api/sessions/stop" && method == "POST" -> {
                    lastQuerySummary = "REST: /api/sessions/stop"
                    val mode = AppPreferences.getMcpPermissionMode(context)
                    if (mode == AppPreferences.McpPermissionMode.READ_ONLY) {
                        val err = JSONObject().apply {
                            put("success", false)
                            put("error", "Stopping remote sessions is blocked in Read-Only permission mode.")
                            put("permissionMode", mode.id)
                            put("status", 403)
                        }
                        sendResponse(out, 403, "Forbidden", "application/json", err.toString(), clientOrigin)
                        return@withContext
                    }
                    val reqJson = bodyJson ?: JSONObject()
                    val sessionId = reqJson.optString("sessionId", "").trim()
                    if (sessionId.isBlank()) {
                        sendResponse(out, 400, "Bad Request", "application/json", """{"success":false,"error":"sessionId is required"}""", clientOrigin)
                        return@withContext
                    }
                    val verifiedToken = AppPreferences.getOrCreateMcpAuthToken(context)
                    val stopped = LinuxEnvironmentService.stopToolSession(context, sessionId, verifiedToken)
                    val resp = JSONObject().apply {
                        put("success", stopped)
                        put("sessionId", sessionId)
                    }
                    sendResponse(out, if (stopped) 200 else 404, if (stopped) "OK" else "Not Found", "application/json", resp.toString(), clientOrigin)
                }

                // REST: Real Device Wi-Fi Scan Readiness & Capabilities Diagnostics
                path == "/api/wifi/diagnostics" && method == "GET" -> {
                    lastQuerySummary = "REST: /api/wifi/diagnostics"
                    val report = WifiDiagnostics.collect(context)
                    sendResponse(out, 200, "OK", "application/json", report.toJson().toString(), clientOrigin)
                }

                // REST: Ingest raw or parsed Deauth frames from Kismet / tshark / AVF
                path == "/api/frames/deauth" && method == "POST" -> {
                    lastQuerySummary = "REST: /api/frames/deauth"
                    if (AppPreferences.getMcpPermissionMode(context) == AppPreferences.McpPermissionMode.READ_ONLY) {
                        sendResponse(out, 403, "Forbidden", "application/json", """{"error":"Frame ingestion blocked in Read-Only mode","status":403}""", clientOrigin)
                        return@withContext
                    }
                    val reqJson = bodyJson ?: JSONObject()
                    val src = reqJson.optString("sourceMac")
                    val dest = reqJson.optString("destMac", "ff:ff:ff:ff:ff:ff")
                    val bssid = reqJson.optString("bssid", src)
                    val reason = reqJson.optInt("reasonCode", 7)
                    val frame = AttackHeuristics.DeauthFrame(
                        sourceMac = src,
                        destMac = dest,
                        bssid = bssid,
                        reasonCode = reason,
                        timestampMs = System.currentTimeMillis()
                    )
                    com.wscanplus.android.service.WifiScanningService.ingestDeauthFrame(frame)
                    val resp = JSONObject().apply {
                        put("status", "accepted")
                        put("frame", "deauth")
                        put("bssid", bssid)
                    }
                    sendResponse(out, 200, "OK", "application/json", resp.toString(), clientOrigin)
                }

                // REST: Ingest EAPOL handshake frames from Kismet / tshark / AVF
                path == "/api/frames/eapol" && method == "POST" -> {
                    lastQuerySummary = "REST: /api/frames/eapol"
                    if (AppPreferences.getMcpPermissionMode(context) == AppPreferences.McpPermissionMode.READ_ONLY) {
                        sendResponse(out, 403, "Forbidden", "application/json", """{"error":"Frame ingestion blocked in Read-Only mode","status":403}""", clientOrigin)
                        return@withContext
                    }
                    val reqJson = bodyJson ?: JSONObject()
                    val src = reqJson.optString("sourceMac")
                    val bssid = reqJson.optString("bssid")
                    val msgNum = reqJson.optInt("messageNumber", 1)
                    val replay = reqJson.optLong("replayCounter", 1L)
                    val frame = AttackHeuristics.EapolFrame(
                        sourceMac = src,
                        bssid = bssid,
                        messageNumber = msgNum,
                        replayCounter = replay,
                        nonce = ByteArray(32),
                        timestampMs = System.currentTimeMillis()
                    )
                    com.wscanplus.android.service.WifiScanningService.ingestEapolFrame(frame)
                    val resp = JSONObject().apply {
                        put("status", "accepted")
                        put("frame", "eapol")
                        put("bssid", bssid)
                        put("messageNumber", msgNum)
                    }
                    sendResponse(out, 200, "OK", "application/json", resp.toString(), clientOrigin)
                }

                // REST: Recent threats JSON
                path == "/api/threats" -> {
                    lastQuerySummary = "REST: /api/threats"
                    val db = AppDatabase.getInstance(context)
                    val threats = db.threatLogDao().getRecent(50)
                    val arr = JSONArray()
                    threats.forEach { t ->
                        arr.put(JSONObject().apply {
                            put("id", t.id)
                            put("timestamp", t.timestamp)
                            put("attackType", t.attackType)
                            put("severity", t.severity)
                            put("bssid", t.bssid)
                            put("ssid", t.ssid)
                            put("description", t.description)
                        })
                    }
                    val resp = JSONObject().apply {
                        put("count", threats.size)
                        put("threats", arr)
                    }
                    sendResponse(out, 200, "OK", "application/json", resp.toString(), clientOrigin)
                }

                else -> {
                    sendResponse(
                        out,
                        404,
                        "Not Found",
                        "application/json",
                        JSONObject().apply { put("error", "Endpoint not found. Use /mcp, /api/terminal, /api/sessions, /api/sessions/start, /api/sessions/stop, /api/wifi/diagnostics, /api/threats, /api/frames/deauth, /api/frames/eapol, /status, or /health") }.toString(),
                        clientOrigin
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling client request", e)
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    /**
     * Handle Model Context Protocol (MCP) JSON-RPC 2.0 requests.
     */
    suspend fun handleMcpRequest(
        body: String,
        isRequestAuthorized: Boolean = false,
        clientAddress: String? = null
    ): String {
        val json = try { JSONObject(body) } catch (e: Exception) {
            return makeRpcError(null, -32700, "Parse error: ${e.message}")
        }

        val id = json.opt("id")
        val method = json.optString("method")
        val params = json.optJSONObject("params") ?: JSONObject()

        return when (method) {
            "initialize" -> {
                JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", JSONObject().apply {
                        put("protocolVersion", "2024-11-05")
                        put("serverInfo", JSONObject().apply {
                            put("name", "wscanplus-avf-agent")
                            put("version", "1.0.0")
                        })
                        put("capabilities", JSONObject().apply {
                            put("tools", JSONObject())
                            put("logging", JSONObject())
                        })
                    })
                }.toString()
            }

            "notifications/initialized", "ping" -> {
                JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", JSONObject().apply { put("status", "ok") })
                }.toString()
            }

            "tools/list" -> {
                val tools = JSONArray().apply {
                    // Tool 1: avf_run_command (strictly authenticated)
                    put(JSONObject().apply {
                        put("name", "avf_run_command")
                        put("description", "Execute direct shell commands in the Google Pixel AVF Linux VM or terminal environment. Requires authorization token.")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject().apply {
                                put("command", JSONObject().apply {
                                    put("type", "string")
                                    put("description", "Shell command to run (e.g. 'iw dev', 'uname -a', 'airmon-ng', 'tcpdump --version')")
                                })
                                put("backend", JSONObject().apply {
                                    put("type", "string")
                                    put("enum", JSONArray(listOf("PIXEL_AVF", "SHIZUKU", "ROOT", "ADB_SHELL", "AUTO")))
                                    put("description", "Execution backend. Default is PIXEL_AVF.")
                                })
                                put("token", JSONObject().apply {
                                    put("type", "string")
                                    put("description", "Authorization token configured in wscan+ AppPreferences. Required if not authenticated via HTTP header.")
                                })
                            })
                            put("required", JSONArray().apply { put("command") })
                        })
                    })

                    // Tool 2: wscan_get_threats
                    put(JSONObject().apply {
                        put("name", "wscan_get_threats")
                        put("description", "Retrieve captured Wi-Fi threats detected by wscan+ (Evil Twin, Deauth Floods, PMKID Sniffing, KRACK).")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject().apply {
                                put("limit", JSONObject().apply {
                                    put("type", "integer")
                                    put("description", "Maximum number of threat logs to return (default: 20)")
                                })
                                put("severity", JSONObject().apply {
                                    put("type", "string")
                                    put("enum", JSONArray(listOf("ALL", "HIGH", "MEDIUM", "LOW")))
                                    put("description", "Filter by severity level (default: ALL)")
                                })
                            })
                        })
                    })

                    // Tool 3: wscan_analyze_threats
                    put(JSONObject().apply {
                        put("name", "wscan_analyze_threats")
                        put("description", "Run automated security heuristic audit on captured Wi-Fi threats and produce actionable remediation advice.")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject())
                        })
                    })

                    // Tool 4: wscan_system_status
                    put(JSONObject().apply {
                        put("name", "wscan_system_status")
                        put("description", "Check status of Google Pixel AVF, Shizuku, Root, and Wireless Debugging.")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject())
                        })
                    })

                    // Tool 5: avf_detect_tools
                    put(JSONObject().apply {
                        put("name", "avf_detect_tools")
                        put("description", "Probe AVF/Terminal for red and blue team tools (Kismet, Wireshark/tshark, rtl_tcp, bettercap, aircrack-ng, etc.).")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject())
                        })
                    })

                    // Tool 6: avf_usb_sdr_config
                    put(JSONObject().apply {
                        put("name", "avf_usb_sdr_config")
                        put("description", "Detect connected USB SDR dongles and generate the definitive AVF vm_config.json usb_config block.")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject())
                        })
                    })

                    // Tool 7: avf_hardware_telemetry
                    put(JSONObject().apply {
                        put("name", "avf_hardware_telemetry")
                        put("description", "Get live GPS NMEA forward bridge status and reverse Kismet telemetry.")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject())
                        })
                    })

                    // Tool 8: wscan_ingest_deauth
                    put(JSONObject().apply {
                        put("name", "wscan_ingest_deauth")
                        put("description", "Ingest captured 802.11 Deauth/Disassociation frames from Kismet, tshark, or AVF capture tools for intrusion detection.")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject().apply {
                                put("sourceMac", JSONObject().apply { put("type", "string"); put("description", "Transmitter MAC address") })
                                put("destMac", JSONObject().apply { put("type", "string"); put("description", "Target MAC or broadcast ff:ff:ff:ff:ff:ff") })
                                put("bssid", JSONObject().apply { put("type", "string"); put("description", "Access Point BSSID") })
                                put("reasonCode", JSONObject().apply { put("type", "integer"); put("description", "802.11 deauth reason code (default: 7)") })
                            })
                            put("required", JSONArray().apply { put("sourceMac") })
                        })
                    })

                    // Tool 9: wscan_ingest_eapol
                    put(JSONObject().apply {
                        put("name", "wscan_ingest_eapol")
                        put("description", "Ingest WPA/WPA2/WPA3 4-way handshake EAPOL frames for PMKID harvesting and KRACK replay attack analysis.")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject().apply {
                                put("sourceMac", JSONObject().apply { put("type", "string"); put("description", "Transmitting client or AP MAC") })
                                put("bssid", JSONObject().apply { put("type", "string"); put("description", "Access point BSSID") })
                                put("messageNumber", JSONObject().apply { put("type", "integer"); put("description", "EAPOL message number (1-4)") })
                                put("replayCounter", JSONObject().apply { put("type", "integer"); put("description", "Handshake replay counter") })
                            })
                            put("required", JSONArray().apply { put("sourceMac"); put("bssid"); put("messageNumber") })
                        })
                    })

                    // Tool 10: wscan_session_start
                    put(JSONObject().apply {
                        put("name", "wscan_session_start")
                        put("description", "Start a tracked, allowlisted Debian guest background tool session with verified PID tracking. Requires GUARDED or FULL mode.")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject().apply {
                                put("toolId", JSONObject().apply { put("type", "string"); put("description", "Allowlisted Linux binary name (e.g. 'tcpdump', 'tshark', 'iw')") })
                                put("arguments", JSONObject().apply {
                                    put("type", "array")
                                    put("items", JSONObject().apply { put("type", "string") })
                                    put("description", "Validated argument vector")
                                })
                                put("sessionName", JSONObject().apply { put("type", "string"); put("description", "Human-readable session label") })
                            })
                            put("required", JSONArray().apply { put("toolId") })
                        })
                    })

                    // Tool 11: wscan_session_list
                    put(JSONObject().apply {
                        put("name", "wscan_session_list")
                        put("description", "List active tracked remote guest tool sessions with PID, channel, and uptime.")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject())
                        })
                    })

                    // Tool 12: wscan_session_stop
                    put(JSONObject().apply {
                        put("name", "wscan_session_stop")
                        put("description", "Stop a specific tracked remote guest tool session by sessionId using targeted PID termination.")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject().apply {
                                put("sessionId", JSONObject().apply { put("type", "string"); put("description", "Active sessionId returned by wscan_session_start or wscan_session_list") })
                            })
                            put("required", JSONArray().apply { put("sessionId") })
                        })
                    })

                    // Tool 13: wscan_wifi_diagnostics
                    put(JSONObject().apply {
                        put("name", "wscan_wifi_diagnostics")
                        put("description", "Collect real device Wi-Fi scan readiness (Location Services toggle, Wi-Fi state, permissions, throttle state, and API capability tier).")
                        put("inputSchema", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject())
                        })
                    })
                }

                JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", JSONObject().apply {
                        put("tools", tools)
                    })
                }.toString()
            }

            "tools/call" -> {
                val toolName = params.optString("name")
                val arguments = params.optJSONObject("arguments") ?: JSONObject()
                val paramToken = params.optString("token").ifBlank { params.optString("authToken") }
                val effectiveAuth = isRequestAuthorized || validateToken(paramToken)
                executeToolCall(id, toolName, arguments, effectiveAuth, clientAddress)
            }

            else -> {
                makeRpcError(id, -32601, "Method '$method' not found")
            }
        }
    }

    suspend fun executeToolCall(
        id: Any?,
        toolName: String,
        args: JSONObject,
        isRequestAuthorized: Boolean = false,
        clientAddress: String? = null
    ): String {
        val startMs = System.currentTimeMillis()
        val argToken = args.optString("token").ifBlank { args.optString("authToken") }
        val isToolAuthorized = isRequestAuthorized || validateToken(argToken)

        // Zero-trust gate: ALL MCP tool calls require valid authentication (read, telemetry, ingestion, and execution)
        if (!isToolAuthorized) {
            Log.w(TAG, "Unauthorized MCP tools/call '$toolName' invocation rejected")
            recordActivity(
                clientName = "CLI Agent",
                toolName = toolName,
                latencyMs = System.currentTimeMillis() - startMs,
                status = "error",
                summary = "Rejected unauthorized tool invocation"
            )
            return makeRpcError(
                id,
                -32001,
                "Unauthorized: Valid authorization token required for MCP tool execution. Provide Authorization: Bearer <token> header or token parameter."
            )
        }
        if (!clientAddress.isNullOrBlank()) {
            lastAuthenticatedClient = clientAddress
            lastAuthenticatedTimestamp = System.currentTimeMillis()
        }

        // Enforce remote session permission mode (READ_ONLY / GUARDED / FULL)
        val permissionMode = AppPreferences.getMcpPermissionMode(context)
        if (!isToolAllowedInMode(toolName, permissionMode)) {
            Log.w(TAG, "Blocked MCP tool '$toolName' under permission mode ${permissionMode.id}")
            recordActivity(
                clientName = clientAddress ?: "CLI Agent",
                toolName = toolName,
                latencyMs = System.currentTimeMillis() - startMs,
                status = "blocked",
                summary = "Blocked by ${permissionMode.displayName} mode"
            )
            return makeRpcError(
                id,
                -32003,
                "Forbidden: Tool '$toolName' is not permitted in ${permissionMode.displayName} remote session mode. Switch mode in wscan+ Integrations -> AI Agent & MCP."
            )
        }

        val result = when (toolName) {
            "avf_run_command" -> {

                val cmd = args.optString("command", "")
                val backendStr = args.optString("backend", "PIXEL_AVF")
                val backend = try {
                    IntegrationsManager.ExecutionBackend.valueOf(backendStr.uppercase())
                } catch (_: Exception) {
                    IntegrationsManager.ExecutionBackend.PIXEL_AVF
                }

                if (cmd.isBlank()) {
                    return makeRpcError(id, -32602, "Command parameter cannot be blank")
                }

                val allowRoot = AppPreferences.isMcpAllowRootEnabled(context)
                if (backend == IntegrationsManager.ExecutionBackend.ROOT && !allowRoot) {
                    return makeRpcError(id, -32003, "Root execution via MCP is disabled by default for device security. Enable in Settings.")
                }

                val res = IntegrationsManager.executeDiagnostic(
                    context = context,
                    backend = backend,
                    command = cmd,
                    allowRoot = allowRoot,
                    allowHostShellFallback = false
                )
                val text = buildString {
                    appendLine("Command: $cmd")
                    appendLine("Backend: ${backend.displayName}")
                    appendLine("Success: ${res.success} (exit code ${res.exitCode})")
                    if (res.output.isNotBlank()) {
                        appendLine("Output:")
                        appendLine(res.output)
                    }
                    if (!res.error.isNullOrBlank()) {
                        appendLine("Error / Stderr:")
                        appendLine(res.error)
                    }
                }
                makeToolSuccessResponse(id, text)
            }

            "wscan_get_threats" -> {
                val limit = args.optInt("limit", 20)
                val severity = args.optString("severity", "ALL").uppercase()
                val db = AppDatabase.getInstance(context)
                val threats = db.threatLogDao().getRecent(limit)
                val filtered = if (severity == "ALL") threats else threats.filter { it.severity.equals(severity, true) }

                val text = if (filtered.isEmpty()) {
                    "No matching threat logs recorded in wscan+ database."
                } else {
                    buildString {
                        appendLine("Found ${filtered.size} threat records:")
                        filtered.forEachIndexed { i, t ->
                            appendLine("${i + 1}. [${t.severity}] ${t.attackType} | BSSID: ${t.bssid} | SSID: ${t.ssid}")
                            appendLine("   Details: ${t.description}")
                        }
                    }
                }
                makeToolSuccessResponse(id, text)
            }

            "wscan_analyze_threats" -> {
                val db = AppDatabase.getInstance(context)
                val threats = db.threatLogDao().getRecent(50)
                val text = if (threats.isEmpty()) {
                    "No threat logs currently in database to analyze."
                } else {
                    val grouped = threats.groupBy { it.attackType }
                    buildString {
                        appendLine("=== WSCAN+ THREAT ASSESSMENT ===")
                        appendLine("Total events: ${threats.size}")
                        appendLine("Attack types detected:")
                        grouped.forEach { (type, list) ->
                            appendLine("  - $type: ${list.size} occurrences")
                        }
                        appendLine("\nRemediation Strategy:")
                        if (grouped.containsKey("EVIL_TWIN")) {
                            appendLine("  • EVIL TWIN: Enable 802.11w Protected Management Frames (PMF). Avoid unauthenticated captive portals.")
                        }
                        if (grouped.containsKey("DEAUTH_FLOOD")) {
                            appendLine("  • DEAUTH FLOOD: Active jamming attempt detected. Relocate to 5GHz/6GHz band or isolate rogue transmitter MAC.")
                        }
                        if (grouped.containsKey("KRACK")) {
                            appendLine("  • KRACK: WPA2 4-way handshake nonce retransmission detected. Ensure client and AP firmware patches are applied.")
                        }
                        if (grouped.containsKey("PMKID_SNIFFING")) {
                            appendLine("  • PMKID SNIFFING: Upgrade to WPA3-SAE to prevent offline dictionary/hashcat recovery of passphrase.")
                        }
                    }
                }
                makeToolSuccessResponse(id, text)
            }

            "wscan_system_status" -> {
                val pixelAvf = IntegrationsManager.getPixelAvfInfo(context)
                val shizuku = IntegrationsManager.getShizukuStatus(context)
                val root = IntegrationsManager.getRootInfo(context)
                val adb = IntegrationsManager.getAdbInfo(context)

                val text = buildString {
                    appendLine("=== WSCAN+ SYSTEM & INTEGRATIONS STATUS ===")
                    appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (${pixelAvf.androidVersion})")
                    appendLine("Remote Permission Mode: ${permissionMode.displayName} (${permissionMode.id})")
                    appendLine("Active Remote Sessions: ${LinuxEnvironmentService.getActiveSessions().size}")
                    appendLine("Pixel AVF Terminal: ${if (pixelAvf.isTerminalAppInstalled) "Installed & Ready" else pixelAvf.description}")
                    appendLine("Shizuku ADB Service: ${shizuku.statusMessage}")
                    appendLine("Root Access: ${if (root.isSuBinaryFound) "Detected (${root.rootManager ?: "su"})" else "None"}")
                    appendLine("Wireless Debugging: ${if (adb.isWirelessAdbEnabled) "Active" else "Inactive"}")
                }
                makeToolSuccessResponse(id, text)
            }

            "avf_detect_tools" -> {
                val tools = AvfToolchainDetector.tools.value
                val text = buildString {
                    appendLine("=== AVF & LINUX SECURITY TOOLCHAIN AUDIT ===")
                    tools.forEach { tool ->
                        val status = when {
                            tool.isRunning -> "[ACTIVE DAEMON - PORT ${tool.defaultPort}]"
                            tool.isDetected -> "[INSTALLED: ${tool.binaryPath ?: "PATH"}]"
                            else -> "[NOT DETECTED]"
                        }
                        appendLine("${tool.name} ($status)")
                        appendLine("  Team: ${tool.team.label} | Category: ${tool.category.label}")
                        if (tool.versionInfo != null) appendLine("  Version: ${tool.versionInfo}")
                        appendLine("  Cmd: ${tool.command} ${tool.recommendedArgs}")
                    }
                }
                makeToolSuccessResponse(id, text)
            }

            "avf_usb_sdr_config" -> {
                AvfHardwareBridge.probeUsbSdr(context)
                val state = AvfHardwareBridge.sdrState.value
                val text = buildString {
                    appendLine("=== AVF USB PASSTHROUGH & SDR STATUS ===")
                    appendLine("Discovered USB Devices: ${state.connectedDevices.size}")
                    state.connectedDevices.forEach { dev ->
                        appendLine("  • ${dev.deviceName} [${dev.combinedId}] (SDR: ${dev.isRecognizedSdr})")
                    }
                    appendLine("\nGenerated vm_config.json block:")
                    appendLine(state.generatedVmConfigJson)
                    appendLine("\nVerified Boot Allow-List Gate:")
                    appendLine(state.gateExplanation)
                    appendLine("\nUserspace RTL-TCP Relay: ${if (state.isRtlTcpRelayActive) "Running on port ${state.rtlTcpPort}" else "Inactive"}")
                }
                makeToolSuccessResponse(id, text)
            }

            "avf_hardware_telemetry" -> {
                val gps = AvfHardwareBridge.gpsState.value
                val kismet = AvfHardwareBridge.kismetTelemetry.value
                val text = buildString {
                    appendLine("=== BI-DIRECTIONAL AVF TELEMETRY STATUS ===")
                    appendLine("Forward GPS NMEA Bridge (Android -> AVF Kismet):")
                    appendLine("  Running: ${gps.isRunning} on port ${gps.port}")
                    appendLine("  Connected AVF Clients: ${gps.connectedClients}")
                    appendLine("  Last Coordinates: Lat ${gps.lastLatitude}, Lon ${gps.lastLongitude}, Alt ${gps.lastAltitudeMeters}m")
                    appendLine("  Sentences Broadcast: ${gps.sentencesSent}")
                    appendLine("\nReverse Kismet Telemetry (AVF Kismet -> Android UI):")
                    appendLine("  Server: ${if (kismet.isConnected) "${kismet.serverName} (${kismet.endpointUrl})" else "Disconnected / Not Running"}")
                    appendLine("  Devices Logged: ${kismet.deviceCount} | Packets: ${kismet.packetCount}")
                    appendLine("  Active Alerts: ${kismet.activeAlertsCount}")
                    if (kismet.recentAlerts.isNotEmpty()) {
                        appendLine("  Recent Alerts:")
                        kismet.recentAlerts.take(3).forEach { appendLine("    - $it") }
                    }
                }
                makeToolSuccessResponse(id, text)
            }

            "wscan_ingest_deauth" -> {
                val src = args.optString("sourceMac", "")
                val dest = args.optString("destMac", "ff:ff:ff:ff:ff:ff")
                val bssid = args.optString("bssid", src)
                val reason = args.optInt("reasonCode", 7)
                if (src.isBlank()) {
                    return makeRpcError(id, -32602, "sourceMac cannot be blank")
                }
                val frame = AttackHeuristics.DeauthFrame(
                    sourceMac = src,
                    destMac = dest,
                    bssid = bssid,
                    reasonCode = reason,
                    timestampMs = System.currentTimeMillis()
                )
                com.wscanplus.android.service.WifiScanningService.ingestDeauthFrame(frame)
                makeToolSuccessResponse(id, "Deauth frame ingested for BSSID $bssid targeting $dest (reason: $reason).")
            }

            "wscan_ingest_eapol" -> {
                val src = args.optString("sourceMac", "")
                val bssid = args.optString("bssid", "")
                val msgNum = args.optInt("messageNumber", 1)
                val replay = args.optLong("replayCounter", 1L)
                if (src.isBlank() || bssid.isBlank()) {
                    return makeRpcError(id, -32602, "sourceMac and bssid are required")
                }
                val frame = AttackHeuristics.EapolFrame(
                    sourceMac = src,
                    bssid = bssid,
                    messageNumber = msgNum,
                    replayCounter = replay,
                    nonce = ByteArray(32),
                    timestampMs = System.currentTimeMillis()
                )
                com.wscanplus.android.service.WifiScanningService.ingestEapolFrame(frame)
                makeToolSuccessResponse(id, "EAPOL handshake message $msgNum ingested for BSSID $bssid.")
            }

            "wscan_session_start" -> {
                val toolId = args.optString("toolId", "").trim()
                val sessionName = args.optString("sessionName", toolId.ifBlank { "remote-session" }).trim()
                val argsArr = args.optJSONArray("arguments")
                val argList = mutableListOf<String>()
                if (argsArr != null) {
                    for (i in 0 until argsArr.length()) {
                        argList.add(argsArr.optString(i))
                    }
                }
                if (toolId.isBlank()) {
                    return makeRpcError(id, -32602, "toolId cannot be blank")
                }
                val verifiedToken = AppPreferences.getOrCreateMcpAuthToken(context)
                val session = LinuxEnvironmentService.startToolSession(
                    context = context,
                    toolId = toolId,
                    arguments = argList,
                    sessionName = sessionName,
                    authToken = verifiedToken
                )
                if (!session.isRunning) {
                    val errCode = if (session.executionChannel == "SANDBOX_VALIDATOR") -32003 else -32000
                    makeRpcError(
                        id,
                        errCode,
                        "Failed to start guest session for '$toolId' (channel=${session.executionChannel})."
                    )
                } else {
                    makeToolSuccessResponse(
                        id,
                        "Started session ${session.sessionId} (${session.sessionName}) tool=${session.toolId} pid=${session.pid} channel=${session.executionChannel}"
                    )
                }
            }

            "wscan_session_list" -> {
                val sessions = LinuxEnvironmentService.getActiveSessions()
                val now = System.currentTimeMillis()
                val text = if (sessions.isEmpty()) {
                    "No active remote guest tool sessions."
                } else {
                    buildString {
                        appendLine("Active remote guest sessions (${sessions.size}):")
                        sessions.forEach { s ->
                            val uptimeSec = ((now - s.startTimeMs).coerceAtLeast(0L)) / 1000L
                            appendLine("- [${s.sessionId}] ${s.sessionName} | tool=${s.toolId} | pid=${s.pid ?: "unknown"} | channel=${s.executionChannel} | uptime=${uptimeSec}s")
                        }
                    }
                }
                makeToolSuccessResponse(id, text)
            }

            "wscan_session_stop" -> {
                val sessionId = args.optString("sessionId", "").trim()
                if (sessionId.isBlank()) {
                    return makeRpcError(id, -32602, "sessionId cannot be blank")
                }
                val verifiedToken = AppPreferences.getOrCreateMcpAuthToken(context)
                val stopped = LinuxEnvironmentService.stopToolSession(context, sessionId, verifiedToken)
                if (stopped) {
                    makeToolSuccessResponse(id, "Stopped remote session $sessionId.")
                } else {
                    makeRpcError(id, -32004, "Session '$sessionId' not found or failed to stop cleanly.")
                }
            }

            "wscan_wifi_diagnostics" -> {
                val report = WifiDiagnostics.collect(context)
                makeToolSuccessResponse(id, report.toJson().toString(2))
            }

            else -> makeRpcError(id, -32601, "Unknown tool: $toolName")
        }
        val latencyMs = System.currentTimeMillis() - startMs
        val isSuccess = !result.contains("\"error\":")
        recordActivity(
            clientName = clientAddress ?: "CLI Agent",
            toolName = toolName,
            latencyMs = latencyMs,
            status = if (isSuccess) "ok" else "error",
            summary = "Args: ${redactSensitiveArgs(args).take(60)}"
        )
        return result
    }

    private fun redactSensitiveArgs(args: JSONObject): String {
        val redacted = JSONObject()
        val keys = args.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.equals("token", ignoreCase = true) || k.equals("authToken", ignoreCase = true)) {
                redacted.put(k, "[REDACTED]")
            } else {
                redacted.put(k, args.opt(k))
            }
        }
        return redacted.toString()
    }

    private fun makeToolSuccessResponse(id: Any?, contentText: String): String {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", JSONObject().apply {
                put("content", JSONArray().apply {
                    put(JSONObject().apply {
                        put("type", "text")
                        put("text", contentText)
                    })
                })
            })
        }.toString()
    }

    private fun makeRpcError(id: Any?, code: Int, message: String): String {
        return JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", JSONObject().apply {
                put("code", code)
                put("message", message)
            })
        }.toString()
    }

    private fun sendResponse(
        out: OutputStreamWriter,
        statusCode: Int,
        statusText: String,
        contentType: String,
        body: String,
        requestOrigin: String? = null
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 $statusCode $statusText\r\n")
        out.write("Content-Type: $contentType; charset=utf-8\r\n")
        out.write("Content-Length: ${bytes.size}\r\n")
        val safeOrigin = requestOrigin?.trim()
        val originAllowed = !safeOrigin.isNullOrBlank() &&
            !safeOrigin.contains('\r') &&
            !safeOrigin.contains('\n') &&
            LOOPBACK_ORIGIN_REGEX.matches(safeOrigin)
        if (originAllowed) {
            out.write("Access-Control-Allow-Origin: $safeOrigin\r\n")
            out.write("Vary: Origin\r\n")
        }
        out.write("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
        out.write("Access-Control-Allow-Headers: Content-Type, Authorization, X-MCP-Token\r\n")
        out.write("Connection: close\r\n")
        out.write("\r\n")
        out.write(body)
        out.flush()
    }

    companion object {
        private const val TAG = "AgentMcpServer"
        private const val MAX_HEADER_LINE_BYTES = 8_192
        private const val MAX_TOTAL_HEADER_BYTES = 16_384
        private const val MAX_HEADER_COUNT = 64
        const val MAX_BODY_BYTES = 1_048_576
        private val LOOPBACK_ORIGIN_REGEX = Regex("""^https?://(localhost|127\.0\.0\.1)(:[0-9]{1,5})?$""")
        private val READ_ONLY_TOOLS = setOf(
            "wscan_system_status",
            "wscan_get_threats",
            "wscan_analyze_threats",
            "avf_detect_tools",
            "avf_usb_sdr_config",
            "avf_hardware_telemetry",
            "wscan_session_list",
            "wscan_wifi_diagnostics"
        )
        private val GUARDED_MUTATION_TOOLS = setOf(
            "wscan_session_start",
            "wscan_session_stop",
            "wscan_ingest_deauth",
            "wscan_ingest_eapol"
        )

        /**
         * Resolves the primary local IPv4 address of the device on Wi-Fi or LAN.
         */
        fun getLocalIpAddress(): String {
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (iface.isLoopback || !iface.isUp) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            val host = addr.hostAddress
                            if (!host.isNullOrBlank() && !host.startsWith("127.")) {
                                return host
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to resolve IP: ${e.message}")
            }
            return "127.0.0.1"
        }

        /**
         * Returns the Tailscale endpoint URL (IPv4 or bracketed IPv6) if active, or null.
         */
        fun getTailscaleEndpointUrl(context: Context, port: Int = 8080): String? {
            val ts = TailscaleDetector.detect(context)
            val ip = TailscaleDetector.getPreferredTailscaleIp(ts) ?: return null
            return "http://${TailscaleDetector.formatHostForUrl(ip)}:$port/mcp"
        }

        /**
         * Returns the loopback endpoint URL.
         */
        fun getLocalEndpointUrl(port: Int = 8080): String = "http://127.0.0.1:$port/mcp"

        /**
         * Returns the effective MCP endpoint based on remote mode setting and Tailscale presence.
         */
        fun getEffectiveEndpoint(context: Context, port: Int = 8080): String {
            val allowRemote = AppPreferences.isMcpAllowRemoteEnabled(context)
            if (allowRemote) {
                val tsUrl = getTailscaleEndpointUrl(context, port)
                if (tsUrl != null) return tsUrl
            }
            return getLocalEndpointUrl(port)
        }
    }
}
