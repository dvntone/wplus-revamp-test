package com.wscanplus.android.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

class AgentMcpServerTest {

    private lateinit var mockContext: Context
    private lateinit var mockPrefs: SharedPreferences
    private lateinit var mockEditor: SharedPreferences.Editor
    private lateinit var server: AgentMcpServer
    private val prefsStore = mutableMapOf<String, Any>()
    private val testToken = "test_auth_token_1234567890abcdef"

    @Before
    fun setup() {
        prefsStore.clear()
        prefsStore[AppPreferences.KEY_MCP_AUTH_TOKEN] = testToken
        prefsStore[AppPreferences.KEY_MCP_PERMISSION_MODE] = AppPreferences.McpPermissionMode.FULL.id

        mockEditor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)
        ) { _, method, args ->
            when (method.name) {
                "putString" -> {
                    val key = args?.getOrNull(0) as? String
                    val value = args?.getOrNull(1) as? String
                    if (key != null && value != null) prefsStore[key] = value
                    mockEditor
                }
                "putBoolean" -> {
                    val key = args?.getOrNull(0) as? String
                    val value = args?.getOrNull(1) as? Boolean
                    if (key != null && value != null) prefsStore[key] = value
                    mockEditor
                }
                "remove" -> {
                    val key = args?.getOrNull(0) as? String
                    if (key != null) prefsStore.remove(key)
                    mockEditor
                }
                "apply", "commit" -> true
                else -> mockEditor
            }
        } as SharedPreferences.Editor

        mockPrefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getString" -> {
                    val key = args?.getOrNull(0) as? String
                    val def = args?.getOrNull(1) as? String
                    (prefsStore[key] as? String) ?: def
                }
                "getBoolean" -> {
                    val key = args?.getOrNull(0) as? String
                    val def = (args?.getOrNull(1) as? Boolean) ?: false
                    (prefsStore[key] as? Boolean) ?: def
                }
                "edit" -> mockEditor
                else -> null
            }
        } as SharedPreferences

        mockContext = object : android.content.ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = mockPrefs
            override fun getApplicationContext(): Context = this
        }

        server = AgentMcpServer(mockContext, port = 8089)
    }

    @Test
    fun `validateToken returns false for null, blank, or invalid tokens`() {
        assertFalse("Null token must be rejected", server.validateToken(null))
        assertFalse("Empty token must be rejected", server.validateToken(""))
        assertFalse("Whitespace token must be rejected", server.validateToken("   "))
        assertFalse("Mismatched token must be rejected", server.validateToken("wrong_token_abc"))
        assertFalse("Bearer with wrong token must be rejected", server.validateToken("Bearer wrong_token_abc"))
    }

    @Test
    fun `validateToken returns true for exact match and Bearer prefix`() {
        assertTrue("Exact token must match", server.validateToken(testToken))
        assertTrue("Bearer prefix must match", server.validateToken("Bearer $testToken"))
        assertTrue("bearer lowercase prefix must match", server.validateToken("bearer $testToken"))
        assertTrue("Token with surrounding spaces must match", server.validateToken("  $testToken  "))
    }

    @Test
    fun `MCP initialize and ping do not require command execution token`() = runBlocking {
        val initReq = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "initialize")
        }.toString()

        val initResp = JSONObject(server.handleMcpRequest(initReq, isRequestAuthorized = false))
        assertEquals("2.0", initResp.getString("jsonrpc"))
        assertTrue(initResp.has("result"))
        assertEquals("wscanplus-avf-agent", initResp.getJSONObject("result").getJSONObject("serverInfo").getString("name"))

        val pingReq = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 2)
            put("method", "ping")
        }.toString()

        val pingResp = JSONObject(server.handleMcpRequest(pingReq, isRequestAuthorized = false))
        assertEquals("ok", pingResp.getJSONObject("result").getString("status"))
    }

    @Test
    fun `MCP tools list publishes avf_run_command with mandatory token documentation`() = runBlocking {
        val listReq = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 3)
            put("method", "tools/list")
        }.toString()

        val resp = JSONObject(server.handleMcpRequest(listReq, isRequestAuthorized = false))
        val tools = resp.getJSONObject("result").getJSONArray("tools")
        var foundAvfTool = false
        for (i in 0 until tools.length()) {
            val tool = tools.getJSONObject(i)
            if (tool.getString("name") == "avf_run_command") {
                foundAvfTool = true
                val properties = tool.getJSONObject("inputSchema").getJSONObject("properties")
                assertTrue("avf_run_command schema must specify token parameter", properties.has("token"))
                assertTrue("avf_run_command schema must specify command parameter", properties.has("command"))
            }
        }
        assertTrue("avf_run_command must be present in tools list", foundAvfTool)
    }

    @Test
    fun `MCP tools call avf_run_command rejects unauthenticated invocation with code -32001`() = runBlocking {
        val unauthReq = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 4)
            put("method", "tools/call")
            put("params", JSONObject().apply {
                put("name", "avf_run_command")
                put("arguments", JSONObject().apply {
                    put("command", "id")
                })
            })
        }.toString()

        val respStr = server.handleMcpRequest(unauthReq, isRequestAuthorized = false)
        val resp = JSONObject(respStr)
        assertTrue("Response must contain error object", resp.has("error"))
        val error = resp.getJSONObject("error")
        assertEquals(-32001, error.getInt("code"))
        assertTrue("Error message must indicate unauthorized", error.getString("message").contains("Unauthorized", ignoreCase = true))
    }

    @Test
    fun `MCP tools call avf_run_command rejects invalid token in arguments`() = runBlocking {
        val invalidTokenReq = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 5)
            put("method", "tools/call")
            put("params", JSONObject().apply {
                put("name", "avf_run_command")
                put("arguments", JSONObject().apply {
                    put("command", "uname -a")
                    put("token", "invalid_bogus_token")
                })
            })
        }.toString()

        val respStr = server.handleMcpRequest(invalidTokenReq, isRequestAuthorized = false)
        val resp = JSONObject(respStr)
        assertTrue(resp.has("error"))
        assertEquals(-32001, resp.getJSONObject("error").getInt("code"))
    }

    @Test
    fun `MCP tools call avf_run_command accepts valid token in arguments and executes`() = runBlocking {
        val validTokenReq = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 6)
            put("method", "tools/call")
            put("params", JSONObject().apply {
                put("name", "avf_run_command")
                put("arguments", JSONObject().apply {
                    put("command", "echo test")
                    put("backend", "PIXEL_AVF")
                    put("token", testToken)
                })
            })
        }.toString()

        val respStr = server.handleMcpRequest(validTokenReq, isRequestAuthorized = false)
        val resp = JSONObject(respStr)
        // Since token is valid, it proceeds to execution (should not return auth error -32001)
        if (resp.has("error")) {
            val code = resp.getJSONObject("error").getInt("code")
            assertNotEquals("Auth error -32001 should not be returned when token is valid", -32001, code)
        } else {
            assertTrue("Success response must contain result content", resp.has("result"))
        }
    }

    @Test
    fun `MCP tools call avf_run_command succeeds when request was authorized at transport layer`() = runBlocking {
        val req = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 7)
            put("method", "tools/call")
            put("params", JSONObject().apply {
                put("name", "avf_run_command")
                put("arguments", JSONObject().apply {
                    put("command", "uptime")
                    put("backend", "PIXEL_AVF")
                })
            })
        }.toString()

        val respStr = server.handleMcpRequest(req, isRequestAuthorized = true)
        val resp = JSONObject(respStr)
        // Transport-authorized request must bypass auth gate
        if (resp.has("error")) {
            val code = resp.getJSONObject("error").getInt("code")
            assertNotEquals("Auth error -32001 should not be returned when session is authorized", -32001, code)
        } else {
            assertTrue(resp.has("result"))
        }
    }

    @Test
    fun `agentActivities initializes empty without fabricated mock telemetry`() {
        assertTrue("MCP activity feed must start empty per zero simulated telemetry policy", server.agentActivities.value.isEmpty())
        
        server.recordActivity("test-client", "test-tool", 42L, "ok", "Real probe executed")
        assertEquals(1, server.agentActivities.value.size)
        val activity = server.agentActivities.value.first()
        assertEquals("test-client", activity.clientName)
        assertEquals("test-tool", activity.toolName)
        assertEquals(42L, activity.latencyMs)
        assertEquals("ok", activity.status)
        assertEquals("Real probe executed", activity.summary)
    }

    @Test
    fun `TailscaleDetector correctly identifies CGNAT 100 64 0 0 slash 10 address range`() {
        val tsIp1 = java.net.InetAddress.getByName("100.64.0.1")
        val tsIp2 = java.net.InetAddress.getByName("100.115.92.14")
        val tsIp3 = java.net.InetAddress.getByName("100.127.255.254")

        val lanIp = java.net.InetAddress.getByName("192.168.1.100")
        val privateIp = java.net.InetAddress.getByName("10.0.0.5")
        val wanIp = java.net.InetAddress.getByName("8.8.8.8")
        val loopback = java.net.InetAddress.getByName("127.0.0.1")

        assertTrue("100.64.0.1 must be recognized as Tailscale", TailscaleDetector.isTailscaleIpv4(tsIp1))
        assertTrue("100.115.92.14 must be recognized as Tailscale", TailscaleDetector.isTailscaleIpv4(tsIp2))
        assertTrue("100.127.255.254 must be recognized as Tailscale", TailscaleDetector.isTailscaleIpv4(tsIp3))

        assertFalse("192.168.1.100 must not be recognized as Tailscale", TailscaleDetector.isTailscaleIpv4(lanIp))
        assertFalse("10.0.0.5 must not be recognized as Tailscale", TailscaleDetector.isTailscaleIpv4(privateIp))
        assertFalse("8.8.8.8 must not be recognized as Tailscale", TailscaleDetector.isTailscaleIpv4(wanIp))
        assertFalse("127.0.0.1 must not be recognized as Tailscale", TailscaleDetector.isTailscaleIpv4(loopback))
    }

    @Test
    fun `isAuthorizedClientAddress strictly enforces local versus remote access policies`() {
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        val tailscalePeer = java.net.InetAddress.getByName("100.80.45.12")
        val lanUntrusted = java.net.InetAddress.getByName("192.168.1.55")
        val wanUntrusted = java.net.InetAddress.getByName("142.250.190.46")

        // In Local-Only Mode (allowRemote = false):
        assertTrue("Loopback must always be authorized", TailscaleDetector.isAuthorizedClientAddress(loopback, allowRemote = false))
        assertFalse("Tailscale peer must be blocked when remote mode is disabled", TailscaleDetector.isAuthorizedClientAddress(tailscalePeer, allowRemote = false))
        assertFalse("LAN peer must be blocked in local-only mode", TailscaleDetector.isAuthorizedClientAddress(lanUntrusted, allowRemote = false))
        assertFalse("WAN peer must be blocked in local-only mode", TailscaleDetector.isAuthorizedClientAddress(wanUntrusted, allowRemote = false))

        // In Remote Tailscale Mode (allowRemote = true):
        assertTrue("Loopback must remain authorized in remote mode", TailscaleDetector.isAuthorizedClientAddress(loopback, allowRemote = true))
        assertTrue("Tailscale peer must be authorized in remote mode", TailscaleDetector.isAuthorizedClientAddress(tailscalePeer, allowRemote = true))
        assertFalse("LAN peer must be rejected even when remote mode is enabled", TailscaleDetector.isAuthorizedClientAddress(lanUntrusted, allowRemote = true))
        assertFalse("WAN peer must be rejected even when remote mode is enabled", TailscaleDetector.isAuthorizedClientAddress(wanUntrusted, allowRemote = true))
    }

    @Test
    fun `TailscaleDetector correctly identifies IPv6 ULA range and formats URL host`() {
        val tsV6 = java.net.InetAddress.getByName("fd7a:115c:a1e0::1")
        val otherV6 = java.net.InetAddress.getByName("2001:4860:4860::8888")

        assertTrue("fd7a:115c:a1e0::1 must be recognized as Tailscale IPv6", TailscaleDetector.isTailscaleIpv6(tsV6))
        assertFalse("Public IPv6 must not be recognized as Tailscale", TailscaleDetector.isTailscaleIpv6(otherV6))
        assertTrue(TailscaleDetector.isAuthorizedClientAddress(tsV6, allowRemote = true))
        assertFalse(TailscaleDetector.isAuthorizedClientAddress(tsV6, allowRemote = false))
        assertFalse(TailscaleDetector.isAuthorizedClientAddress(otherV6, allowRemote = true))

        assertEquals("100.64.0.1", TailscaleDetector.formatHostForUrl("100.64.0.1"))
        assertEquals("[fd7a:115c:a1e0::1]", TailscaleDetector.formatHostForUrl("fd7a:115c:a1e0::1"))
    }

    @Test
    fun `all MCP tools call operations require authentication including status and ingest tools`() = runBlocking {
        val toolNames = listOf(
            "wscan_system_status",
            "wscan_get_threats",
            "wscan_ingest_deauth",
            "wscan_ingest_eapol"
        )
        for (toolName in toolNames) {
            val req = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", 10)
                put("method", "tools/call")
                put("params", JSONObject().apply {
                    put("name", toolName)
                    put("arguments", JSONObject())
                })
            }.toString()

            val unauthResp = JSONObject(server.handleMcpRequest(req, isRequestAuthorized = false))
            assertTrue("Unauthenticated $toolName must return error", unauthResp.has("error"))
            assertEquals(-32001, unauthResp.getJSONObject("error").getInt("code"))
        }

        // Transport-authorized request succeeds for status tool
        val statusReq = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 11)
            put("method", "tools/call")
            put("params", JSONObject().apply {
                put("name", "wscan_system_status")
                put("arguments", JSONObject())
            })
        }.toString()
        val authResp = JSONObject(server.handleMcpRequest(statusReq, isRequestAuthorized = true))
        assertFalse("Authorized wscan_system_status must succeed", authResp.has("error"))
        assertTrue(authResp.has("result"))
    }

    @Test
    fun `server start accurately tracks local and remote listener configurations`() {
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        val localServer = AgentMcpServer(mockContext, port = freePort)
        try {
            val localStarted = localServer.start(allowRemote = false)
            assertTrue("Server must bind free ephemeral port", localStarted)
            assertFalse("Remote mode must be inactive in local-only start", localServer.isRemoteModeActive)
            assertEquals("127.0.0.1", localServer.activeBoundAddress)
            localServer.stop()
            assertFalse(localServer.isServerRunning())
        } finally {
            localServer.stop()
        }
    }

    @Test
    fun `live HTTP socket enforces Bearer auth, rejects query-string token, caps oversized body, and blocks untrusted CORS`() {
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        val liveServer = AgentMcpServer(mockContext, port = freePort)
        try {
            assertTrue("Server must start in remote mode on ephemeral port", liveServer.start(allowRemote = true))

            // 1. /health returns 200 and does NOT reflect untrusted Origin even in remote mode
            val healthResp = sendRawHttp(
                freePort,
                "GET /health HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nOrigin: https://evil.example\r\nConnection: close\r\n\r\n"
            )
            assertTrue("GET /health must return 200", healthResp.startsWith("HTTP/1.1 200 OK"))
            assertFalse("Untrusted Origin must NEVER be reflected in CORS header", healthResp.contains("evil.example"))
            assertFalse("Access-Control-Allow-Origin must be omitted for untrusted origin", healthResp.contains("Access-Control-Allow-Origin"))

            // 2. Loopback Origin is permitted for local browser tools
            val loopbackCorsResp = sendRawHttp(
                freePort,
                "GET /health HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nOrigin: http://127.0.0.1:3000\r\nConnection: close\r\n\r\n"
            )
            assertTrue("Loopback Origin should be reflected", loopbackCorsResp.contains("Access-Control-Allow-Origin: http://127.0.0.1:3000"))

            // 3. Query-string ?token= must be ignored (returns 401)
            val queryTokenResp = sendRawHttp(
                freePort,
                "GET /api/threats?token=$testToken HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nConnection: close\r\n\r\n"
            )
            assertTrue("Query-string token must be rejected with 401", queryTokenResp.startsWith("HTTP/1.1 401"))

            // 4. Oversized Content-Length returns 413 Payload Too Large
            val oversizedResp = sendRawHttp(
                freePort,
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nAuthorization: Bearer $testToken\r\nContent-Length: 2000000\r\nConnection: close\r\n\r\n"
            )
            assertTrue("Oversized payload must be rejected with 413", oversizedResp.startsWith("HTTP/1.1 413"))

            // 5. Authenticated /mcp tools/call succeeds with Bearer header; unauthenticated returns -32001
            val mcpBody = """{"jsonrpc":"2.0","id":42,"method":"tools/call","params":{"name":"wscan_system_status","arguments":{}}}"""
            val mcpBytes = mcpBody.toByteArray(Charsets.UTF_8)

            val unauthMcp = sendRawHttp(
                freePort,
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nContent-Type: application/json\r\nContent-Length: ${mcpBytes.size}\r\nConnection: close\r\n\r\n$mcpBody"
            )
            assertTrue("Unauthenticated /mcp tools/call must return -32001", unauthMcp.contains("-32001"))

            val authMcp = sendRawHttp(
                freePort,
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nAuthorization: Bearer $testToken\r\nContent-Type: application/json\r\nContent-Length: ${mcpBytes.size}\r\nConnection: close\r\n\r\n$mcpBody"
            )
            assertTrue("Authenticated /mcp must return 200 OK", authMcp.startsWith("HTTP/1.1 200 OK"))
            assertTrue("Authenticated /mcp must return result payload", authMcp.contains("\"result\""))
            assertFalse("Authenticated /mcp must not return -32001", authMcp.contains("-32001"))

            // 6. /status must require authentication (401 unauthenticated, 200 authenticated)
            val unauthStatus = sendRawHttp(
                freePort,
                "GET /status HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nConnection: close\r\n\r\n"
            )
            assertTrue("Unauthenticated /status must return 401", unauthStatus.startsWith("HTTP/1.1 401"))

            val authStatus = sendRawHttp(
                freePort,
                "GET /status HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nAuthorization: Bearer $testToken\r\nConnection: close\r\n\r\n"
            )
            assertTrue("Authenticated /status must return 200 OK", authStatus.startsWith("HTTP/1.1 200 OK"))
        } finally {
            liveServer.stop()
        }
    }

    @Test
    fun `agentActivities redacts inline token arguments and never exposes secrets`() = runBlocking {
        val req = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 77)
            put("method", "tools/call")
            put("params", JSONObject().apply {
                put("name", "wscan_system_status")
                put("arguments", JSONObject().apply {
                    put("token", testToken)
                })
            })
        }.toString()

        server.handleMcpRequest(req, isRequestAuthorized = false, clientAddress = "100.64.0.9")
        val latest = server.agentActivities.value.firstOrNull()
        assertNotNull("Activity entry must be recorded", latest)
        assertFalse("Activity summary must NEVER contain raw auth token", latest!!.summary.contains(testToken))
        assertTrue("Activity summary must redact token field", latest.summary.contains("[REDACTED]"))
        assertEquals("100.64.0.9", server.lastAuthenticatedClient)
    }

    @Test
    fun `executeDiagnostic enforces allowRoot and allowHostShellFallback policies`() = runBlocking {
        val rootBlocked = IntegrationsManager.executeDiagnostic(
            context = mockContext,
            backend = IntegrationsManager.ExecutionBackend.ROOT,
            command = "id",
            allowRoot = false,
            allowHostShellFallback = false
        )
        assertFalse(rootBlocked.success)
        assertEquals(403, rootBlocked.exitCode)

        val hostShellBlocked = IntegrationsManager.executeDiagnostic(
            context = mockContext,
            backend = IntegrationsManager.ExecutionBackend.ADB_SHELL,
            command = "id",
            allowRoot = false,
            allowHostShellFallback = false
        )
        assertFalse(hostShellBlocked.success)
        assertEquals(403, hostShellBlocked.exitCode)
    }

    @Test
    fun `McpPermissionMode enforces READ_ONLY, GUARDED, and FULL policies on MCP tools and REST endpoints`() = runBlocking {
        // 1. READ_ONLY: allows read tools, blocks execution, session start/stop, and frame ingest
        AppPreferences.setMcpPermissionMode(mockContext, AppPreferences.McpPermissionMode.READ_ONLY)
        val readOnlyStatus = JSONObject(server.executeToolCall(1, "wscan_session_list", JSONObject(), isRequestAuthorized = true))
        assertTrue("wscan_session_list must succeed in READ_ONLY", readOnlyStatus.has("result"))

        val readOnlyDiag = JSONObject(server.executeToolCall(2, "wscan_wifi_diagnostics", JSONObject(), isRequestAuthorized = true))
        assertTrue("wscan_wifi_diagnostics must succeed in READ_ONLY", readOnlyDiag.has("result"))

        val readOnlyExec = JSONObject(server.executeToolCall(3, "avf_run_command", JSONObject().put("command", "id"), isRequestAuthorized = true))
        assertEquals(-32003, readOnlyExec.getJSONObject("error").getInt("code"))

        val readOnlyStartSession = JSONObject(server.executeToolCall(4, "wscan_session_start", JSONObject().put("toolId", "tcpdump"), isRequestAuthorized = true))
        assertEquals(-32003, readOnlyStartSession.getJSONObject("error").getInt("code"))

        // 2. GUARDED: blocks raw shell avf_run_command, allows session tools (still allowlist-checked)
        AppPreferences.setMcpPermissionMode(mockContext, AppPreferences.McpPermissionMode.GUARDED)
        val guardedExec = JSONObject(server.executeToolCall(5, "avf_run_command", JSONObject().put("command", "id"), isRequestAuthorized = true))
        assertEquals("GUARDED mode must block raw shell avf_run_command", -32003, guardedExec.getJSONObject("error").getInt("code"))

        val guardedDisallowedTool = JSONObject(server.executeToolCall(6, "wscan_session_start", JSONObject().put("toolId", "rm"), isRequestAuthorized = true))
        assertEquals("Non-allowlisted binary must be blocked by sandbox validator", -32003, guardedDisallowedTool.getJSONObject("error").getInt("code"))

        // 3. Live REST socket checks for /api/sessions, /api/wifi/diagnostics, and /api/terminal mode gate
        val freePort = java.net.ServerSocket(0).use { it.localPort }
        val liveServer = AgentMcpServer(mockContext, port = freePort)
        try {
            assertTrue(liveServer.start(allowRemote = false))

            val sessionsResp = sendRawHttp(
                freePort,
                "GET /api/sessions HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nAuthorization: Bearer $testToken\r\nConnection: close\r\n\r\n"
            )
            assertTrue("GET /api/sessions must return 200 OK", sessionsResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue("Response must report permissionMode guarded", sessionsResp.contains("\"permissionMode\":\"guarded\""))

            val diagResp = sendRawHttp(
                freePort,
                "GET /api/wifi/diagnostics HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nAuthorization: Bearer $testToken\r\nConnection: close\r\n\r\n"
            )
            assertTrue("GET /api/wifi/diagnostics must return 200 OK", diagResp.startsWith("HTTP/1.1 200 OK"))
            assertTrue("Diagnostics JSON must contain readiness field", diagResp.contains("\"readiness\""))

            val termBody = """{"command":"uname -a"}"""
            val termResp = sendRawHttp(
                freePort,
                "POST /api/terminal HTTP/1.1\r\nHost: 127.0.0.1:$freePort\r\nAuthorization: Bearer $testToken\r\nContent-Type: application/json\r\nContent-Length: ${termBody.length}\r\nConnection: close\r\n\r\n$termBody"
            )
            assertTrue("POST /api/terminal must return 403 Forbidden in GUARDED mode", termResp.startsWith("HTTP/1.1 403"))
        } finally {
            liveServer.stop()
        }
    }

    @Test
    fun `token rotation immediately revokes old token and clears lastAuthenticatedClient`() = runBlocking {
        assertTrue(server.validateToken(testToken))
        server.executeToolCall(1, "wscan_session_list", JSONObject(), isRequestAuthorized = true, clientAddress = "100.64.1.2")
        assertEquals("100.64.1.2", server.lastAuthenticatedClient)

        val rotated = AppPreferences.rotateMcpAuthToken(mockContext)
        server.clearAuthenticatedClient()

        assertNotEquals("Rotated token must differ from previous token", testToken, rotated)
        assertFalse("Old token must be rejected immediately after rotation", server.validateToken(testToken))
        assertTrue("New rotated token must be accepted", server.validateToken(rotated))
        assertNull("lastAuthenticatedClient must clear on revocation", server.lastAuthenticatedClient)
    }

    @Test
    fun `MCP tools list exposes remote session lifecycle and wifi diagnostics tools`() = runBlocking {
        val listReq = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 99)
            put("method", "tools/list")
        }.toString()
        val resp = JSONObject(server.handleMcpRequest(listReq, isRequestAuthorized = false))
        val tools = resp.getJSONObject("result").getJSONArray("tools")
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.toSet()
        assertTrue(names.contains("wscan_session_start"))
        assertTrue(names.contains("wscan_session_list"))
        assertTrue(names.contains("wscan_session_stop"))
        assertTrue(names.contains("wscan_wifi_diagnostics"))
    }

    private fun sendRawHttp(port: Int, rawRequest: String): String {
        return java.net.Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write(rawRequest.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            socket.getInputStream().bufferedReader(Charsets.UTF_8).readText()
        }
    }
}
