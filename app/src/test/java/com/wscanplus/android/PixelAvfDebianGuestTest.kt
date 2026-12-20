package com.wscanplus.android.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

class PixelAvfDebianGuestTest {

    private lateinit var mockContext: Context

    @Before
    fun setup() {
        val mockEditor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "putString" -> null
                "apply", "commit" -> true
                else -> null
            }
        } as SharedPreferences.Editor

        val mockPrefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getString" -> "fake_token_for_avf_testing_123"
                "edit" -> mockEditor
                else -> null
            }
        } as SharedPreferences

        mockContext = object : android.content.ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = mockPrefs
            override fun getApplicationContext(): Context = this
        }
    }

    @Test
    fun `default port constants isolate SSH from AVF guest agent daemon`() {
        assertEquals("Standard OpenSSH port", 2222, PixelAvfDebianGuest.DEFAULT_SSH_PORT)
        assertEquals("Dedicated AVF guest agent port", 8766, PixelAvfDebianGuest.DEFAULT_AGENT_PORT)
        assertEquals("127.0.0.1", PixelAvfDebianGuest.DEFAULT_GUEST_HOST)
    }

    @Test
    fun `AvfGuestState default constructor enforces strict isolation`() {
        val state = PixelAvfDebianGuest.AvfGuestState()
        assertFalse(state.isInstalled)
        assertFalse(state.isAuthorized)
        assertFalse(state.isRunning)
        assertFalse(state.isReachable)
        assertFalse(state.isExecutionVerified)
        assertEquals("127.0.0.1", state.guestHost)
        assertEquals(2222, state.guestPort)
        assertNull(state.osPrettyName)
        assertNull(state.osId)
        assertTrue(state.installedTools.isEmpty())
        assertEquals("Not probed", state.statusMessage)
    }

    @Test
    fun `GuestExecutionResult records channel and verifies debian identity flag`() {
        val res = PixelAvfDebianGuest.GuestExecutionResult(
            success = true,
            exitCode = 0,
            stdout = "Linux pixel-avf 6.6.0-debian #1 SMP PREEMPT",
            stderr = null,
            verifiedDebianEnvironment = true,
            executionChannel = "AVF_GUEST_AGENT"
        )
        assertTrue(res.success)
        assertEquals(0, res.exitCode)
        assertTrue(res.verifiedDebianEnvironment)
        assertEquals("AVF_GUEST_AGENT", res.executionChannel)
        assertNull(res.stderr)
    }

    @Test
    fun `executeGuestCommand fails safely when guest VM is unreachable without substituting host shell`() = runBlocking {
        // Probe an unreachable port on localhost (e.g. 59999)
        val result = PixelAvfDebianGuest.executeGuestCommand(
            context = mockContext,
            command = "cat /etc/os-release",
            host = "127.0.0.1",
            port = 59999,
            timeoutSeconds = 1
        )

        assertFalse("Unreachable guest command must not succeed", result.success)
        assertEquals(-1, result.exitCode)
        assertFalse("Unreachable guest must never be marked verified Debian", result.verifiedDebianEnvironment)
        assertEquals("NONE", result.executionChannel)
        assertNotNull(result.stderr)
        assertTrue(
            "Host shell output must not be substituted",
            result.stderr!!.contains("Android host shell was not substituted")
        )
    }

    @Test
    fun `executeGuestCommand rejects multiline command injection and invalid hostnames`() = runBlocking {
        val multilineRes = PixelAvfDebianGuest.executeGuestCommand(
            context = mockContext,
            command = "id\nEXEC whoami",
            host = "127.0.0.1",
            port = 8766
        )
        assertFalse(multilineRes.success)
        assertEquals(400, multilineRes.exitCode)
        assertEquals("VALIDATION", multilineRes.executionChannel)

        val badHostRes = PixelAvfDebianGuest.executeGuestCommand(
            context = mockContext,
            command = "id",
            host = "127.0.0.1; id",
            port = 8766
        )
        assertFalse(badHostRes.success)
        assertEquals(400, badHostRes.exitCode)
        assertEquals("VALIDATION", badHostRes.executionChannel)
    }

    @Test
    fun `executeGuestCommand succeeds against authenticated loopback Debian guest daemon`() = runBlocking {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            val worker = Thread {
                server.accept().use { sock ->
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(sock.getInputStream()))
                    val writer = java.io.PrintWriter(sock.getOutputStream(), true)
                    val authLine = reader.readLine()
                    if (authLine == "AUTH fake_token_for_avf_testing_123") {
                        writer.println("AUTH_OK")
                        val execLine = reader.readLine()
                        if (execLine != null && execLine.startsWith("EXEC ")) {
                            writer.println("PRETTY_NAME=\"Debian GNU/Linux 13 (trixie)\"")
                            writer.println("ID=debian")
                            writer.println("EXIT_CODE:0")
                        }
                    } else {
                        writer.println("AUTH_FAILED")
                    }
                }
            }
            worker.start()

            val res = PixelAvfDebianGuest.executeGuestCommand(
                context = mockContext,
                command = "cat /etc/os-release",
                host = "127.0.0.1",
                port = port,
                timeoutSeconds = 3
            )
            worker.join(3000)

            assertTrue("Authenticated Debian daemon response must succeed", res.success)
            assertEquals(0, res.exitCode)
            assertTrue("Debian identity in stdout must mark verifiedDebianEnvironment", res.verifiedDebianEnvironment)
            assertEquals("AVF_GUEST_AGENT", res.executionChannel)
            assertTrue(res.stdout.contains("ID=debian"))
        }
    }

    @Test
    fun `executeGuestCommand fails closed on AUTH_FAILED and missing EXIT_CODE trailer`() = runBlocking {
        // 1. AUTH_FAILED -> 401
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            val worker = Thread {
                server.accept().use { sock ->
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(sock.getInputStream()))
                    val writer = java.io.PrintWriter(sock.getOutputStream(), true)
                    reader.readLine()
                    writer.println("AUTH_FAILED")
                }
            }
            worker.start()

            val res = PixelAvfDebianGuest.executeGuestCommand(
                context = mockContext,
                command = "id",
                host = "127.0.0.1",
                port = port,
                timeoutSeconds = 3
            )
            worker.join(3000)

            assertFalse(res.success)
            assertEquals(401, res.exitCode)
            assertFalse(res.verifiedDebianEnvironment)
        }

        // 2. Abrupt EOF without EXIT_CODE: must NOT report success=true / exitCode=0
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            val worker = Thread {
                server.accept().use { sock ->
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(sock.getInputStream()))
                    val writer = java.io.PrintWriter(sock.getOutputStream(), true)
                    reader.readLine()
                    writer.println("AUTH_OK")
                    reader.readLine()
                    writer.println("partial output before disconnect")
                    // Close without EXIT_CODE:
                }
            }
            worker.start()

            val res = PixelAvfDebianGuest.executeGuestCommand(
                context = mockContext,
                command = "id",
                host = "127.0.0.1",
                port = port,
                timeoutSeconds = 3
            )
            worker.join(3000)

            assertFalse("Truncated response without EXIT_CODE must fail", res.success)
            assertEquals(-1, res.exitCode)
            assertFalse(res.verifiedDebianEnvironment)
        }
    }

    @Test
    fun `getGuestDaemonSetupCommand creates restricted token file, PID file, PING handler, and binds localhost port 8766`() {
        val cmd = PixelAvfDebianGuest.getGuestDaemonSetupCommand("deadbeef12345678")
        assertTrue(cmd.contains("umask 077"))
        assertTrue(cmd.contains("chmod 600"))
        assertTrue(cmd.contains("daemon.pid"))
        assertTrue(cmd.contains("PING"))
        assertTrue(cmd.contains("PONG"))
        assertTrue(cmd.contains("127.0.0.1"))
        assertTrue(cmd.contains("8766"))
    }

    @Test
    fun `pingGuestDaemon verifies authenticated PING PONG handshake and fails closed on AUTH_FAILED`() = runBlocking {
        // 1. Valid AUTH_OK + PING -> PONG
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            val worker = Thread {
                server.accept().use { sock ->
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(sock.getInputStream()))
                    val writer = java.io.PrintWriter(sock.getOutputStream(), true)
                    if (reader.readLine() == "AUTH fake_token_for_avf_testing_123") {
                        writer.println("AUTH_OK")
                        if (reader.readLine() == "PING") {
                            writer.println("PONG")
                        }
                    } else {
                        writer.println("AUTH_FAILED")
                    }
                }
            }
            worker.start()

            val ok = PixelAvfDebianGuest.pingGuestDaemon(mockContext, "127.0.0.1", port, timeoutMs = 2000)
            worker.join(2000)
            assertTrue("Authenticated PING->PONG must return true", ok)
        }

        // 2. Rejected auth must return false
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val port = server.localPort
            val worker = Thread {
                server.accept().use { sock ->
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(sock.getInputStream()))
                    val writer = java.io.PrintWriter(sock.getOutputStream(), true)
                    reader.readLine()
                    writer.println("AUTH_FAILED")
                }
            }
            worker.start()

            val ok = PixelAvfDebianGuest.pingGuestDaemon(mockContext, "127.0.0.1", port, timeoutMs = 2000)
            worker.join(2000)
            assertFalse("Failed auth ping must return false", ok)
        }
    }
}
