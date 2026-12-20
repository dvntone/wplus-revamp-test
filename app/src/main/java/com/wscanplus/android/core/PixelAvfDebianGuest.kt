package com.wscanplus.android.core

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

/**
 * PixelAvfDebianGuest – manages authenticated communication, environment identity
 * verification, and toolchain discovery for the Pixel AVF (Android Virtualization Framework)
 * Debian guest virtual machine.
 *
 * ## Architectural Boundary:
 * - Commands are strictly executed inside the Debian VM guest environment via the authenticated
 *   TCP channel (SSH on port 2222 or authenticated guest agent on port 8766).
 * - **NEVER** falls back to or substitutes the host Android shell (`/system/bin/sh`) for Debian execution.
 * - If the guest VM is not running or unreachable, operations cleanly report failure and
 *   mark [AvfGuestState.isReachable] as false.
 *
 * ## Discrete Connection States:
 * - [AvfGuestState.isInstalled]: Virtualization feature / Terminal package installed on device
 * - [AvfGuestState.isAuthorized]: AVF developer setting enabled / user permission granted
 * - [AvfGuestState.isRunning]: VM process or virtio socket active
 * - [AvfGuestState.isReachable]: Network handshake on guest port succeeds
 * - [AvfGuestState.isExecutionVerified]: Confirmed authentic Debian guest identity via `/etc/os-release`
 */
object PixelAvfDebianGuest {

    private const val TAG = "PixelAvfDebianGuest"

    const val DEFAULT_GUEST_HOST = "127.0.0.1"
    const val DEFAULT_SSH_PORT = 2222
    const val DEFAULT_AGENT_PORT = 8766

    data class AvfGuestState(
        val isInstalled: Boolean = false,
        val isAuthorized: Boolean = false,
        val isRunning: Boolean = false,
        val isReachable: Boolean = false,
        val isExecutionVerified: Boolean = false,
        val guestHost: String = DEFAULT_GUEST_HOST,
        val guestPort: Int = DEFAULT_SSH_PORT,
        val osPrettyName: String? = null,
        val osId: String? = null,
        val kernelRelease: String? = null,
        val installedTools: List<String> = emptyList(),
        val lastVerifiedTimestamp: Long = 0L,
        val statusMessage: String = "Not probed"
    )

    data class GuestExecutionResult(
        val success: Boolean,
        val exitCode: Int,
        val stdout: String,
        val stderr: String?,
        val verifiedDebianEnvironment: Boolean,
        val executionChannel: String
    )

    private val verifiedDebianEndpoints = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val safeHostRegex = Regex("^[a-zA-Z0-9._:-]+$")

    /**
     * Generates a self-contained Debian guest command that stores the auth token (chmod 600)
     * and launches the authenticated Python 3 AVF guest bridge on 127.0.0.1:8766.
     */
    fun getGuestDaemonSetupCommand(authToken: String, port: Int = DEFAULT_AGENT_PORT): String {
        val safeToken = shellSingleQuote(authToken)
        return """mkdir -p ~/.config/wscanplus && umask 077 && printf '%s\n' $safeToken > ~/.config/wscanplus/token && chmod 600 ~/.config/wscanplus/token && python3 -c '
import hmac, os, socketserver, subprocess, sys
from pathlib import Path
TOKEN = (Path.home() / ".config/wscanplus/token").read_text().strip()
if not TOKEN: sys.exit("ERROR: empty token file")
(Path.home() / ".config/wscanplus/daemon.pid").write_text(f"{os.getpid()}\n")
class H(socketserver.StreamRequestHandler):
    timeout = 20
    def handle(self):
        a = self.rfile.readline(16384).decode("utf-8","replace").strip()
        if not a.startswith("AUTH ") or not hmac.compare_digest(a[5:].strip(), TOKEN):
            self.wfile.write(b"AUTH_FAILED\n"); self.wfile.flush(); return
        self.wfile.write(b"AUTH_OK\n"); self.wfile.flush()
        c = self.rfile.readline(16384).decode("utf-8","replace").rstrip("\r\n")
        if c == "PING":
            self.wfile.write(b"PONG\n"); self.wfile.flush(); return
        if not c.startswith("EXEC ") or "\n" in c[5:] or "\r" in c[5:]:
            self.wfile.write(b"ERROR invalid frame\nEXIT_CODE:2\n"); self.wfile.flush(); return
        p = subprocess.run(["/bin/sh","-c",c[5:].strip()], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=30, text=True, errors="replace")
        for line in p.stdout.splitlines():
            self.wfile.write(((" " + line if line.startswith("EXIT_CODE:") else line) + "\n").encode())
        self.wfile.write(f"EXIT_CODE:{p.returncode}\n".encode()); self.wfile.flush()
class S(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True; daemon_threads = True
print("wscan+ AVF guest daemon listening on 127.0.0.1:$port", flush=True)
S(("127.0.0.1", $port), H).serve_forever()
'"""
    }

    /**
     * Performs a lightweight authenticated liveness check (`AUTH <token>` -> `AUTH_OK` -> `PING` -> `PONG`)
     * without spawning a shell inside the guest VM.
     */
    suspend fun pingGuestDaemon(
        context: Context,
        host: String = DEFAULT_GUEST_HOST,
        port: Int = DEFAULT_AGENT_PORT,
        timeoutMs: Int = 2000
    ): Boolean = withContext(Dispatchers.IO) {
        if (!safeHostRegex.matches(host)) return@withContext false
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                val authToken = AppPreferences.getOrCreateMcpAuthToken(context)
                writer.write("AUTH $authToken\n")
                writer.flush()
                val authResp = reader.readLine() ?: return@withContext false
                if (!authResp.startsWith("AUTH_OK")) return@withContext false
                writer.write("PING\n")
                writer.flush()
                val pong = reader.readLine() ?: return@withContext false
                pong.trim() == "PONG"
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Probes the AVF guest state without substituting host Android execution.
     */
    suspend fun probeGuestState(
        context: Context,
        host: String = DEFAULT_GUEST_HOST,
        port: Int = DEFAULT_SSH_PORT
    ): AvfGuestState = withContext(Dispatchers.IO) {
        val avfInfo = IntegrationsManager.getPixelAvfInfo(context)
        val isInstalled = avfInfo.isTerminalAppInstalled || avfInfo.isAvfSupported
        val isAuthorized = avfInfo.isAvfSupported

        if (!isInstalled) {
            return@withContext AvfGuestState(
                isInstalled = false,
                isAuthorized = false,
                isRunning = false,
                isReachable = false,
                isExecutionVerified = false,
                statusMessage = "AVF is not supported or Terminal package is missing."
            )
        }

        // Test network reachability on requested port or default agent port
        val requestedPortReachable = testGuestSocket(host, port, timeoutMs = 1500)
        val agentPortReachable = if (port != DEFAULT_AGENT_PORT) testGuestSocket(host, DEFAULT_AGENT_PORT, timeoutMs = 1000) else requestedPortReachable
        val isReachable = requestedPortReachable || agentPortReachable
        val activePort = if (agentPortReachable) DEFAULT_AGENT_PORT else port

        if (!isReachable) {
            verifiedDebianEndpoints.remove("$host:$activePort")
            return@withContext AvfGuestState(
                isInstalled = true,
                isAuthorized = isAuthorized,
                isRunning = false,
                isReachable = false,
                isExecutionVerified = false,
                guestHost = host,
                guestPort = port,
                statusMessage = "Pixel AVF Debian guest is unreachable at $host:$port / $DEFAULT_AGENT_PORT. Launch Linux Terminal, start the guest daemon, and forward port $DEFAULT_AGENT_PORT."
            )
        }

        // Execute authenticated identity verification probe inside the guest
        val identityResult = executeGuestCommand(context, "cat /etc/os-release && uname -r", host, activePort)

        val isDebian = identityResult.success &&
                (identityResult.stdout.contains("ID=debian") ||
                        identityResult.stdout.contains("Debian") ||
                        identityResult.stdout.contains("microdroid"))

        if (isDebian) {
            verifiedDebianEndpoints["$host:$activePort"] = true
        } else {
            verifiedDebianEndpoints.remove("$host:$activePort")
        }

        val prettyName = parseOsReleaseField(identityResult.stdout, "PRETTY_NAME")
            ?: if (isDebian) "Debian GNU/Linux (AVF Guest)" else null
        val osId = parseOsReleaseField(identityResult.stdout, "ID") ?: if (isDebian) "debian" else null
        val kernel = identityResult.stdout.lines().lastOrNull { it.isNotBlank() && !it.contains("=") }

        // Discover security tools inside the guest
        val tools = if (isDebian) {
            discoverGuestTools(context, host, activePort)
        } else {
            emptyList()
        }

        val msg = if (isDebian) {
            "Verified Debian Guest: $prettyName (Kernel: ${kernel ?: "Unknown"}, ${tools.size} tools detected via ${identityResult.executionChannel})"
        } else if (identityResult.executionChannel == "SSH_PROTOCOL_CLIENT_REQUIRED") {
            "OpenSSH service detected and reachable on $host:$port. Launch the wscan+ AVF guest daemon on port $DEFAULT_AGENT_PORT or authorize Termux SSH for command execution."
        } else {
            "Reachable on $host:$activePort, but guest OS failed Debian identity verification: ${identityResult.stderr ?: "Unknown"}"
        }

        AvfGuestState(
            isInstalled = true,
            isAuthorized = isAuthorized,
            isRunning = isReachable,
            isReachable = true,
            isExecutionVerified = isDebian,
            guestHost = host,
            guestPort = activePort,
            osPrettyName = prettyName,
            osId = osId,
            kernelRelease = kernel,
            installedTools = tools,
            lastVerifiedTimestamp = System.currentTimeMillis(),
            statusMessage = msg
        )
    }

    /**
     * Executes a command strictly in the Debian guest environment.
     * Guaranteed to never substitute Android host shell output.
     */
    suspend fun executeGuestCommand(
        context: Context,
        command: String,
        host: String = DEFAULT_GUEST_HOST,
        port: Int = DEFAULT_SSH_PORT,
        timeoutSeconds: Long = 15
    ): GuestExecutionResult = withContext(Dispatchers.IO) {
        if (!safeHostRegex.matches(host)) {
            return@withContext GuestExecutionResult(
                success = false,
                exitCode = 400,
                stdout = "",
                stderr = "Invalid guest host format: $host",
                verifiedDebianEnvironment = false,
                executionChannel = "VALIDATION"
            )
        }
        if (command.isBlank() || command.contains("\n") || command.contains("\r") || command.contains("\u0000")) {
            return@withContext GuestExecutionResult(
                success = false,
                exitCode = 400,
                stdout = "",
                stderr = "Guest command must be a non-empty single-line frame without control characters.",
                verifiedDebianEnvironment = false,
                executionChannel = "VALIDATION"
            )
        }

        // Resolve effective port: if port is 2222, but 8766 is open, use 8766 for direct agent execution
        var targetPort = port
        if (targetPort == DEFAULT_SSH_PORT && testGuestSocket(host, DEFAULT_AGENT_PORT, timeoutMs = 800)) {
            targetPort = DEFAULT_AGENT_PORT
        }
        val isSshPort = (targetPort == DEFAULT_SSH_PORT || targetPort == 22)

        // 1. Direct authenticated socket to guest VM (single connection, no redundant probe connect)
        run {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, targetPort), 1500)
                    socket.soTimeout = (timeoutSeconds * 1000).toInt()

                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                    val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)

                    // Only sniff OpenSSH server-first banner on standard SSH ports
                    if (isSshPort) {
                        socket.soTimeout = 1500
                        val banner = try { reader.readLine() ?: "" } catch (_: Exception) { "" }
                        socket.soTimeout = (timeoutSeconds * 1000).toInt()

                        if (banner.startsWith("SSH-")) {
                            Log.d(TAG, "OpenSSH service banner detected on $targetPort: $banner")
                            val termuxStatus = TermuxBridge.getTermuxStatus(context)
                            if (termuxStatus.isInstalled && termuxStatus.isPermissionGranted) {
                                // Strictly single-quote both host and remote command to prevent local Termux shell expansion
                                val safeHost = shellSingleQuote(host)
                                val safeCmd = shellSingleQuote(command)
                                val sshCmd = "ssh -p $targetPort -o StrictHostKeyChecking=no -o BatchMode=yes $safeHost $safeCmd"
                                val termuxRes = TermuxBridge.executeCommand(context, sshCmd, timeoutSeconds = timeoutSeconds)
                                val isVerified = verifiedDebianEndpoints["$host:$targetPort"] == true ||
                                        termuxRes.stdout.contains("ID=debian") ||
                                        termuxRes.stdout.contains("Debian") ||
                                        termuxRes.stdout.contains("microdroid")
                                return@withContext GuestExecutionResult(
                                    success = termuxRes.success,
                                    exitCode = termuxRes.exitCode,
                                    stdout = termuxRes.stdout,
                                    stderr = termuxRes.stderr,
                                    verifiedDebianEnvironment = termuxRes.success && isVerified,
                                    executionChannel = "TERMUX_SSH_TO_AVF"
                                )
                            } else {
                                return@withContext GuestExecutionResult(
                                    success = false,
                                    exitCode = -1,
                                    stdout = "",
                                    stderr = "OpenSSH daemon detected on $host:$targetPort ($banner). Direct plaintext socket commands cannot negotiate SSH-2.0. Launch the wscan+ AVF guest daemon on port $DEFAULT_AGENT_PORT or authorize Termux SSH.",
                                    verifiedDebianEnvironment = false,
                                    executionChannel = "SSH_PROTOCOL_CLIENT_REQUIRED"
                                )
                            }
                        }
                    }

                    // Authenticated AVF Guest Agent Protocol on DEFAULT_AGENT_PORT (8766) or custom agent port
                    val authToken = AppPreferences.getOrCreateMcpAuthToken(context)
                    writer.write("AUTH $authToken\n")
                    writer.flush()

                    // Strict AUTH_OK handshake requirement
                    socket.soTimeout = 2000
                    val handshakeLine = try { reader.readLine() } catch (_: Exception) { null }
                    socket.soTimeout = (timeoutSeconds * 1000).toInt()

                    if (handshakeLine == null) {
                        return@withContext GuestExecutionResult(
                            success = false,
                            exitCode = -1,
                            stdout = "",
                            stderr = "AVF Guest Daemon on $host:$targetPort closed connection during authentication handshake.",
                            verifiedDebianEnvironment = false,
                            executionChannel = "AVF_GUEST_AGENT"
                        )
                    }

                    if (handshakeLine.startsWith("AUTH_FAILED") || !handshakeLine.startsWith("AUTH_OK")) {
                        return@withContext GuestExecutionResult(
                            success = false,
                            exitCode = 401,
                            stdout = "",
                            stderr = "AVF Guest Daemon rejected authentication handshake: $handshakeLine",
                            verifiedDebianEnvironment = false,
                            executionChannel = "AVF_GUEST_AGENT"
                        )
                    }

                    // Send command via authenticated protocol frame
                    writer.write("EXEC $command\n")
                    writer.flush()

                    val output = StringBuilder()
                    var line: String?
                    var exitCode = -1
                    var sawExitCode = false
                    while (reader.readLine().also { line = it } != null) {
                        val current = line!!
                        if (current.startsWith("EXIT_CODE:")) {
                            exitCode = current.substringAfter("EXIT_CODE:").trim().toIntOrNull() ?: -1
                            sawExitCode = true
                            break
                        }
                        output.appendLine(current)
                    }

                    if (!sawExitCode) {
                        return@withContext GuestExecutionResult(
                            success = false,
                            exitCode = -1,
                            stdout = output.toString().trim(),
                            stderr = "AVF Guest Daemon closed connection without sending EXIT_CODE trailer.",
                            verifiedDebianEnvironment = false,
                            executionChannel = "AVF_GUEST_AGENT"
                        )
                    }

                    val outStr = output.toString().trim()
                    val isDebianOutput = outStr.contains("ID=debian") ||
                            outStr.contains("Debian") ||
                            outStr.contains("microdroid")
                    if (exitCode == 0 && isDebianOutput) {
                        verifiedDebianEndpoints["$host:$targetPort"] = true
                    }
                    val verified = verifiedDebianEndpoints["$host:$targetPort"] == true || isDebianOutput

                    return@withContext GuestExecutionResult(
                        success = exitCode == 0,
                        exitCode = exitCode,
                        stdout = outStr,
                        stderr = if (exitCode == 0) null else outStr.ifBlank { "Command exited with code $exitCode" },
                        verifiedDebianEnvironment = exitCode == 0 && verified,
                        executionChannel = "AVF_GUEST_AGENT"
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Guest socket execution failed on port $targetPort: ${e.message}")
            }
        }

        // 2. Direct AVF system helper binaries (andlinux-run / vm_client) if provided by Android OS
        val vmHelpers = listOf(
            "/system/bin/andlinux-run",
            "/apex/com.android.virt/bin/vm_client",
            "/system/bin/vm"
        )
        val validHelper = vmHelpers.firstOrNull { File(it).exists() }

        if (validHelper != null) {
            val res = execProcess(arrayOf(validHelper, "--", "sh", "-c", command), timeoutSeconds)
            val outStr = res.output ?: ""
            val isVerified = outStr.contains("ID=debian") || outStr.contains("Debian") || outStr.contains("microdroid")
            return@withContext GuestExecutionResult(
                success = res.success,
                exitCode = res.exitCode,
                stdout = outStr,
                stderr = res.error,
                verifiedDebianEnvironment = res.success && isVerified,
                executionChannel = "AVF_SYSTEM_HELPER"
            )
        }

        // Host shell fallback is explicitly FORBIDDEN:
        // Never substitute Android shell output for Debian execution.
        GuestExecutionResult(
            success = false,
            exitCode = -1,
            stdout = "",
            stderr = "Pixel AVF Debian guest is unreachable at $host:$port and no system VM helper was found. Android host shell was not substituted.",
            verifiedDebianEnvironment = false,
            executionChannel = "NONE"
        )
    }

    private fun shellSingleQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * Discover security tools actually installed inside the Debian guest.
     */
    suspend fun discoverGuestTools(
        context: Context,
        host: String = DEFAULT_GUEST_HOST,
        port: Int = DEFAULT_SSH_PORT
    ): List<String> = withContext(Dispatchers.IO) {
        val checkCmd = "which kismet tshark tcpdump aircrack-ng airmon-ng airodump-ng rtl_tcp iw 2>/dev/null"
        val res = executeGuestCommand(context, checkCmd, host, port, timeoutSeconds = 10)
        if (!res.success || res.stdout.isBlank()) return@withContext emptyList()

        res.stdout.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() && it.startsWith("/") }
            .map { it.substringAfterLast("/") }
            .distinct()
    }

    private fun testGuestSocket(host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun parseOsReleaseField(osReleaseText: String, fieldName: String): String? {
        val prefix = "$fieldName="
        return osReleaseText.lines()
            .firstOrNull { it.startsWith(prefix) }
            ?.substringAfter(prefix)
            ?.trim('"', '\'')
    }

    private data class ProcessResult(val success: Boolean, val exitCode: Int, val output: String?, val error: String?)

    private fun execProcess(cmd: Array<String>, timeoutSeconds: Long): ProcessResult {
        return try {
            val proc = ProcessBuilder(*cmd).start()
            val stdout = proc.inputStream.bufferedReader().readText().trim()
            val stderr = proc.errorStream.bufferedReader().readText().trim()
            val exited = proc.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
            if (!exited) {
                proc.destroy()
                return ProcessResult(false, -1, stdout, "Process timed out after ${timeoutSeconds}s")
            }
            ProcessResult(proc.exitValue() == 0, proc.exitValue(), stdout, stderr.ifBlank { null })
        } catch (e: Exception) {
            ProcessResult(false, -1, null, e.message)
        }
    }
}
