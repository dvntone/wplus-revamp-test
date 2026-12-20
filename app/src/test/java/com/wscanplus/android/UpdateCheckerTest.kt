package com.wscanplus.android.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class UpdateCheckerTest {

    private lateinit var mockContext: Context
    private val mainStorage = ConcurrentHashMap<String, Any?>()
    private val featureStorage = ConcurrentHashMap<String, Any?>()

    @Before
    fun setup() {
        mainStorage.clear()
        featureStorage.clear()

        val mainPrefs = buildMockPrefs(mainStorage)
        val featurePrefs = buildMockPrefs(featureStorage)

        mockContext = object : android.content.ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                if (name == AppPreferences.PREFS_FEATURES) featurePrefs else mainPrefs

            override fun getApplicationContext(): Context = this
        }
    }

    private fun buildMockPrefs(storage: ConcurrentHashMap<String, Any?>): SharedPreferences {
        var editorProxy: SharedPreferences.Editor? = null
        editorProxy = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)
        ) { _, method, args ->
            when (method.name) {
                "putString" -> {
                    storage[args[0] as String] = args[1]
                    editorProxy
                }
                "putLong" -> {
                    storage[args[0] as String] = args[1]
                    editorProxy
                }
                "putBoolean" -> {
                    storage[args[0] as String] = args[1]
                    editorProxy
                }
                "remove" -> {
                    storage.remove(args[0] as String)
                    editorProxy
                }
                "apply", "commit" -> true
                else -> null
            }
        } as SharedPreferences.Editor

        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getString" -> (storage[args[0] as String] as? String) ?: (args[1] as? String)
                "getLong" -> (storage[args[0] as String] as? Long) ?: (args[1] as Long)
                "getBoolean" -> (storage[args[0] as String] as? Boolean) ?: (args[1] as Boolean)
                "edit" -> editorProxy
                else -> null
            }
        } as SharedPreferences
    }

    private fun sampleReleasesJson(): JSONArray = JSONArray(
        """
        [
          {
            "tag_name": "v1.5.0-draft.1",
            "draft": true,
            "prerelease": true,
            "html_url": "https://github.com/dvntone/wplus-revamp-test/releases/tag/v1.5.0-draft.1",
            "body": "Draft build must always be ignored",
            "published_at": "2026-12-10T10:00:00Z",
            "assets": []
          },
          {
            "tag_name": "v1.4.0-dev.3",
            "draft": false,
            "prerelease": true,
            "html_url": "https://github.com/dvntone/wplus-revamp-test/releases/tag/v1.4.0-dev.3",
            "body": "Latest dev snapshot",
            "published_at": "2026-12-09T10:00:00Z",
            "assets": [
              {
                "name": "wscanplus-1.4.0-dev.3-arm64-v8a.apk",
                "size": 18234567,
                "browser_download_url": "https://github.com/dvntone/wplus-revamp-test/releases/download/v1.4.0-dev.3/wscanplus-1.4.0-dev.3-arm64-v8a.apk"
              }
            ]
          },
          {
            "tag_name": "v1.3.0-canary.2",
            "draft": false,
            "prerelease": true,
            "html_url": "https://github.com/dvntone/wplus-revamp-test/releases/tag/v1.3.0-canary.2",
            "body": "Canary preview build",
            "published_at": "2026-12-08T10:00:00Z",
            "assets": [
              {
                "name": "wscanplus-1.3.0-canary.2-universal.apk",
                "size": 21000000,
                "browser_download_url": "https://github.com/dvntone/wplus-revamp-test/releases/download/v1.3.0-canary.2/wscanplus-1.3.0-canary.2-universal.apk"
              }
            ]
          },
          {
            "tag_name": "v1.2.0-beta.4",
            "draft": false,
            "prerelease": true,
            "html_url": "https://github.com/dvntone/wplus-revamp-test/releases/tag/v1.2.0-beta.4",
            "body": "Beta channel release",
            "published_at": "2026-12-07T10:00:00Z",
            "assets": [
              {
                "name": "wscanplus-1.2.0-beta.4-x86_64.apk",
                "size": 19000000,
                "browser_download_url": "https://github.com/dvntone/wplus-revamp-test/releases/download/v1.2.0-beta.4/wscanplus-1.2.0-beta.4-x86_64.apk"
              },
              {
                "name": "wscanplus-1.2.0-beta.4-arm64-v8a-release.apk",
                "size": 18500000,
                "browser_download_url": "https://github.com/dvntone/wplus-revamp-test/releases/download/v1.2.0-beta.4/wscanplus-1.2.0-beta.4-arm64-v8a-release.apk"
              }
            ]
          },
          {
            "tag_name": "v1.1.0",
            "draft": false,
            "prerelease": false,
            "html_url": "https://github.com/dvntone/wplus-revamp-test/releases/tag/v1.1.0",
            "body": "Stable production release",
            "published_at": "2026-12-06T10:00:00Z",
            "assets": [
              {
                "name": "build-confirmed.txt",
                "size": 42,
                "browser_download_url": "https://github.com/dvntone/wplus-revamp-test/releases/download/v1.1.0/build-confirmed.txt"
              },
              {
                "name": "wscanplus-1.1.0-release.apk",
                "size": 17500000,
                "browser_download_url": "https://github.com/dvntone/wplus-revamp-test/releases/download/v1.1.0/wscanplus-1.1.0-release.apk"
              }
            ]
          }
        ]
        """.trimIndent()
    )

    @Test
    fun `parseVersion and isNewer follow exact SemVer and prerelease channel precedence`() {
        val ordered = listOf(
            "1.0.0-bleeding.1",
            "1.0.0-dev.1",
            "1.0.0-dev.10",
            "1.0.0-alpha.1",
            "1.0.0-canary.2",
            "1.0.0-beta.2",
            "1.0.0-beta.10",
            "1.0.0-rc.1",
            "1.0.0",
            "1.0.1-dev.1",
            "1.1.0-beta.1",
            "1.1.0"
        )
        for (i in 0 until ordered.size - 1) {
            assertTrue(
                "Expected ${ordered[i + 1]} > ${ordered[i]}",
                UpdateChecker.isNewer(ordered[i + 1], ordered[i])
            )
            assertFalse(
                "Expected ${ordered[i]} not newer than ${ordered[i + 1]}",
                UpdateChecker.isNewer(ordered[i], ordered[i + 1])
            )
        }
        assertFalse("Equal versions must not be considered newer", UpdateChecker.isNewer("v1.2.0-beta.3", "1.2.0-beta.3"))
    }

    @Test
    fun `evaluateReleasesJson filters accurately across Stable Beta Canary and Dev channels`() {
        val releases = sampleReleasesJson()

        val stable = UpdateChecker.evaluateReleasesJson(
            releases, "1.0.0", AppPreferences.UpdateChannel.STABLE, "dvntone/wplus-revamp-test"
        )
        assertEquals(UpdateChecker.UpdateStatus.UPDATE_AVAILABLE, stable.status)
        assertEquals("1.1.0", stable.latestVersion)
        assertEquals(AppPreferences.UpdateChannel.STABLE, stable.matchedChannel)
        assertTrue(stable.isBuildConfirmed)
        assertEquals("wscanplus-1.1.0-release.apk", stable.apkAssetName)

        val beta = UpdateChecker.evaluateReleasesJson(
            releases, "1.0.0", AppPreferences.UpdateChannel.BETA, "dvntone/wplus-revamp-test"
        )
        assertEquals(UpdateChecker.UpdateStatus.UPDATE_AVAILABLE, beta.status)
        assertEquals("1.2.0-beta.4", beta.latestVersion)
        assertEquals(AppPreferences.UpdateChannel.BETA, beta.matchedChannel)
        assertEquals("wscanplus-1.2.0-beta.4-arm64-v8a-release.apk", beta.apkAssetName)

        val canary = UpdateChecker.evaluateReleasesJson(
            releases, "1.0.0", AppPreferences.UpdateChannel.CANARY, "dvntone/wplus-revamp-test"
        )
        assertEquals(UpdateChecker.UpdateStatus.UPDATE_AVAILABLE, canary.status)
        assertEquals("1.3.0-canary.2", canary.latestVersion)
        assertEquals(AppPreferences.UpdateChannel.CANARY, canary.matchedChannel)
        assertEquals("wscanplus-1.3.0-canary.2-universal.apk", canary.apkAssetName)

        val dev = UpdateChecker.evaluateReleasesJson(
            releases, "1.0.0", AppPreferences.UpdateChannel.DEV, "dvntone/wplus-revamp-test"
        )
        assertEquals(UpdateChecker.UpdateStatus.UPDATE_AVAILABLE, dev.status)
        assertEquals("1.4.0-dev.3", dev.latestVersion)
        assertEquals(AppPreferences.UpdateChannel.DEV, dev.matchedChannel)
        assertEquals("wscanplus-1.4.0-dev.3-arm64-v8a.apk", dev.apkAssetName)
    }

    @Test
    fun `evaluateReleasesJson returns UP_TO_DATE when installed version matches or exceeds release`() {
        val result = UpdateChecker.evaluateReleasesJson(
            sampleReleasesJson(), "1.1.0", AppPreferences.UpdateChannel.STABLE, "dvntone/wplus-revamp-test"
        )
        assertEquals(UpdateChecker.UpdateStatus.UP_TO_DATE, result.status)
        assertEquals("1.1.0", result.latestVersion)
    }

    @Test
    fun `evaluateReleasesJson flags unconfirmed stable release when no apk and no build-confirmed asset`() {
        val unconfirmedJson = JSONArray(
            """
            [
              {
                "tag_name": "v2.0.0",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/dvntone/wplus-revamp-test/releases/tag/v2.0.0",
                "body": "Building...",
                "assets": []
              }
            ]
            """.trimIndent()
        )
        val result = UpdateChecker.evaluateReleasesJson(
            unconfirmedJson, "1.0.0", AppPreferences.UpdateChannel.STABLE, "dvntone/wplus-revamp-test"
        )
        assertEquals(UpdateChecker.UpdateStatus.UPDATE_AVAILABLE_UNCONFIRMED, result.status)
        assertEquals("2.0.0", result.latestVersion)
        assertFalse(result.isBuildConfirmed)
    }

    @Test
    fun `sanitizeGitHubUrl blocks non-HTTPS and non-GitHub hosts`() {
        assertNotNull(UpdateChecker.sanitizeGitHubUrl("https://github.com/dvntone/wplus-revamp-test/releases/tag/v1.0.0"))
        assertNotNull(UpdateChecker.sanitizeGitHubUrl("https://objects.githubusercontent.com/github-production-release-asset/test.apk"))
        assertNull(UpdateChecker.sanitizeGitHubUrl("http://github.com/dvntone/wplus-revamp-test/releases"))
        assertNull(UpdateChecker.sanitizeGitHubUrl("https://evil.example.com/payload.apk"))
        assertNull(UpdateChecker.sanitizeGitHubUrl("javascript:alert(1)"))
    }

    @Test
    fun `repo slug validation rejects path traversal and malformed inputs`() {
        assertTrue(AppPreferences.isValidGitHubRepoSlug("dvntone/wplus-revamp-test"))
        assertTrue(AppPreferences.isValidGitHubRepoSlug("termux/termux-app"))
        assertFalse(AppPreferences.isValidGitHubRepoSlug("dvntone/../other"))
        assertFalse(AppPreferences.isValidGitHubRepoSlug("https://github.com/dvntone/wplus-revamp-test"))
        assertFalse(AppPreferences.isValidGitHubRepoSlug("no-slash-repo"))
        assertFalse(AppPreferences.isValidGitHubRepoSlug(""))
    }

    @Test
    fun `isPeriodicCheckDue enforces auto-update toggle and configured timeframe`() {
        val now = 1_750_000_000_000L

        // Default: auto-update enabled, DAILY (24h), never checked -> due
        assertTrue(UpdateChecker.isPeriodicCheckDue(mockContext, now))

        // Checked 2 hours ago with 6h interval -> not due; 7 hours ago -> due
        AppPreferences.setUpdateCheckInterval(mockContext, AppPreferences.UpdateCheckInterval.EVERY_6_HOURS)
        AppPreferences.setLastUpdateCheckMs(mockContext, now - 2 * 3_600_000L)
        assertFalse(UpdateChecker.isPeriodicCheckDue(mockContext, now))

        AppPreferences.setLastUpdateCheckMs(mockContext, now - 7 * 3_600_000L)
        assertTrue(UpdateChecker.isPeriodicCheckDue(mockContext, now))

        // Manual interval -> never auto-due
        AppPreferences.setUpdateCheckInterval(mockContext, AppPreferences.UpdateCheckInterval.MANUAL)
        assertFalse(UpdateChecker.isPeriodicCheckDue(mockContext, now))

        // Auto-update feature toggle OFF -> never auto-due even with 6h interval
        AppPreferences.setUpdateCheckInterval(mockContext, AppPreferences.UpdateCheckInterval.EVERY_6_HOURS)
        featureStorage[AppPreferences.KEY_FEATURE_AUTO_UPDATE] = false
        assertFalse(UpdateChecker.isPeriodicCheckDue(mockContext, now))
    }

    @Test
    fun `loopback HTTP server verifies end-to-end check across channels empty list and rate limits`() = runBlocking {
        // 1. Success response with multi-channel releases
        val (port1, reqPathRef, serverThread1) = startSingleResponseServer(
            statusLine = "HTTP/1.1 200 OK",
            body = sampleReleasesJson().toString()
        )
        val canaryResult = UpdateChecker.check(
            context = mockContext,
            channel = AppPreferences.UpdateChannel.CANARY,
            repoSlug = "dvntone/wplus-revamp-test",
            currentVersionOverride = "1.0.0",
            apiBaseUrl = "http://127.0.0.1:$port1",
            bypassConnectivityGuard = true
        )
        serverThread1.join(3000)

        assertEquals("/repos/dvntone/wplus-revamp-test/releases?per_page=30", reqPathRef.get())
        assertEquals(UpdateChecker.UpdateStatus.UPDATE_AVAILABLE, canaryResult.status)
        assertEquals("1.3.0-canary.2", canaryResult.latestVersion)
        assertTrue("Timestamp should persist on 200 OK", AppPreferences.getLastUpdateCheckMs(mockContext) > 0L)

        // 2. Empty releases array [] -> NO_RELEASES (not crash)
        val (port2, _, serverThread2) = startSingleResponseServer(
            statusLine = "HTTP/1.1 200 OK",
            body = "[]"
        )
        val emptyResult = UpdateChecker.check(
            context = mockContext,
            channel = AppPreferences.UpdateChannel.DEV,
            repoSlug = "dvntone/wplus-revamp-test",
            currentVersionOverride = "1.0.0",
            apiBaseUrl = "http://127.0.0.1:$port2",
            bypassConnectivityGuard = true
        )
        serverThread2.join(3000)
        assertEquals(UpdateChecker.UpdateStatus.NO_RELEASES, emptyResult.status)

        // 3. HTTP 403 with X-RateLimit-Remaining: 0 -> RATE_LIMITED
        val (port3, _, serverThread3) = startSingleResponseServer(
            statusLine = "HTTP/1.1 403 Forbidden",
            extraHeaders = "X-RateLimit-Remaining: 0\r\n",
            body = """{"message":"API rate limit exceeded"}"""
        )
        val rateLimited = UpdateChecker.check(
            context = mockContext,
            channel = AppPreferences.UpdateChannel.STABLE,
            repoSlug = "dvntone/wplus-revamp-test",
            currentVersionOverride = "1.0.0",
            apiBaseUrl = "http://127.0.0.1:$port3",
            bypassConnectivityGuard = true
        )
        serverThread3.join(3000)
        assertEquals(UpdateChecker.UpdateStatus.RATE_LIMITED, rateLimited.status)

        // 4. Untrusted API endpoint is blocked without making a network request
        val blocked = UpdateChecker.check(
            context = mockContext,
            channel = AppPreferences.UpdateChannel.STABLE,
            repoSlug = "dvntone/wplus-revamp-test",
            currentVersionOverride = "1.0.0",
            apiBaseUrl = "https://untrusted.example.com",
            bypassConnectivityGuard = true
        )
        assertEquals(UpdateChecker.UpdateStatus.ERROR, blocked.status)
        assertTrue(blocked.releaseNotes?.contains("untrusted", ignoreCase = true) == true)
    }

    @Test
    fun `live GitHub API verification against user repo and public APK release repo`() = runBlocking {
        val runLive = System.getProperty("wscan.liveGitHubTest") == "true" ||
            System.getenv("WSCAN_LIVE_GITHUB_TEST") == "true"
        Assume.assumeTrue(
            "Run with WSCAN_LIVE_GITHUB_TEST=true to execute live HTTPS checks against api.github.com",
            runLive
        )

        // 1. User's active test repository: dvntone/wplus-revamp-test (currently 0 releases -> clean NO_RELEASES or UPDATE_AVAILABLE/UP_TO_DATE if user publishes one)
        val userRepoResult = UpdateChecker.check(
            context = mockContext,
            channel = AppPreferences.UpdateChannel.DEV,
            repoSlug = AppPreferences.DEFAULT_UPDATE_GITHUB_REPO,
            currentVersionOverride = "1.0.0",
            apiBaseUrl = UpdateChecker.DEFAULT_API_BASE_URL,
            bypassConnectivityGuard = true
        )
        assertNotEquals(
            "Live check against ${AppPreferences.DEFAULT_UPDATE_GITHUB_REPO} must not fail with ERROR: ${userRepoResult.releaseNotes}",
            UpdateChecker.UpdateStatus.ERROR,
            userRepoResult.status
        )
        assertTrue(
            "Expected NO_RELEASES, UP_TO_DATE, or UPDATE_AVAILABLE on live user repo, got ${userRepoResult.status}",
            userRepoResult.status in setOf(
                UpdateChecker.UpdateStatus.NO_RELEASES,
                UpdateChecker.UpdateStatus.UP_TO_DATE,
                UpdateChecker.UpdateStatus.UPDATE_AVAILABLE,
                UpdateChecker.UpdateStatus.UPDATE_AVAILABLE_UNCONFIRMED
            )
        )

        // 2. Public GitHub Android repo with both Stable and Beta pre-release APKs (termux/termux-app)
        val liveStable = UpdateChecker.check(
            context = mockContext,
            channel = AppPreferences.UpdateChannel.STABLE,
            repoSlug = "termux/termux-app",
            currentVersionOverride = "0.100.0",
            apiBaseUrl = UpdateChecker.DEFAULT_API_BASE_URL,
            bypassConnectivityGuard = true
        )
        assertEquals(
            "Expected UPDATE_AVAILABLE for live Stable check on termux/termux-app (${liveStable.releaseNotes})",
            UpdateChecker.UpdateStatus.UPDATE_AVAILABLE,
            liveStable.status
        )
        assertNotNull("Expected parsed stable version", liveStable.latestVersion)
        assertFalse("Stable channel must not select a prerelease tag", liveStable.latestVersion!!.contains("-beta"))
        assertNotNull("Expected verified GitHub .apk download URL", liveStable.apkDownloadUrl)
        assertTrue(liveStable.apkDownloadUrl!!.startsWith("https://github.com/"))

        val liveBeta = UpdateChecker.check(
            context = mockContext,
            channel = AppPreferences.UpdateChannel.BETA,
            repoSlug = "termux/termux-app",
            currentVersionOverride = "0.100.0",
            apiBaseUrl = UpdateChecker.DEFAULT_API_BASE_URL,
            bypassConnectivityGuard = true
        )
        assertEquals(
            "Expected UPDATE_AVAILABLE for live Beta check on termux/termux-app (${liveBeta.releaseNotes})",
            UpdateChecker.UpdateStatus.UPDATE_AVAILABLE,
            liveBeta.status
        )
        assertNotNull("Expected parsed beta/newer version", liveBeta.latestVersion)
        assertNotNull("Expected verified GitHub .apk download URL on Beta channel", liveBeta.apkDownloadUrl)
        assertTrue(
            "Beta channel version (${liveBeta.latestVersion}) should be >= Stable (${liveStable.latestVersion})",
            UpdateChecker.parseVersion(liveBeta.latestVersion!!) >= UpdateChecker.parseVersion(liveStable.latestVersion!!)
        )
    }

    private fun startSingleResponseServer(
        statusLine: String,
        extraHeaders: String = "",
        body: String
    ): Triple<Int, AtomicReference<String>, Thread> {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val pathRef = AtomicReference<String>("")
        val ready = CountDownLatch(1)

        val thread = Thread {
            try {
                ready.countDown()
                server.soTimeout = 5000
                server.accept().use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                    val reqLine = reader.readLine().orEmpty()
                    val parts = reqLine.split(" ")
                    if (parts.size >= 2) pathRef.set(parts[1])
                    while (true) {
                        val line = reader.readLine()
                        if (line.isNullOrEmpty()) break
                    }
                    val bodyBytes = body.toByteArray(Charsets.UTF_8)
                    val response = buildString {
                        append("$statusLine\r\n")
                        append("Content-Type: application/json; charset=utf-8\r\n")
                        append("Content-Length: ${bodyBytes.size}\r\n")
                        append(extraHeaders)
                        append("Connection: close\r\n\r\n")
                    }
                    client.getOutputStream().apply {
                        write(response.toByteArray(Charsets.UTF_8))
                        write(bodyBytes)
                        flush()
                    }
                }
            } finally {
                try { server.close() } catch (_: Exception) {}
            }
        }
        thread.isDaemon = true
        thread.start()
        ready.await(2, TimeUnit.SECONDS)
        return Triple(port, pathRef, thread)
    }
}
