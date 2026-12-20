package com.wscanplus.android.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * UpdateChecker – checks GitHub Releases for newer wscan+ builds across release channels
 * (Stable, Beta, Canary, Dev) with full SemVer + pre-release precedence, build-confirmation
 * verification, APK asset discovery, and periodic auto-check cadence helpers.
 *
 * Security & Play Policy Compliance:
 * - Strictly HTTPS against `api.github.com` (except explicit local loopback test URLs).
 * - Strictly validates `owner/repo` slug before composing API endpoints.
 * - Validates returned release and APK download URLs to `https://github.com/` or
 *   `https://objects.githubusercontent.com/`.
 * - Never requests `REQUEST_INSTALL_PACKAGES` or executes dynamic code; users open verified
 *   GitHub release pages / downloads via standard `Intent.ACTION_VIEW`.
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"

    /** Fallback version name when PackageManager is unavailable (e.g. JVM unit tests). */
    const val CURRENT_VERSION = "1.0.0"

    const val DEFAULT_API_BASE_URL = "https://api.github.com"

    private const val BUILD_CONFIRMED_ASSET = "build-confirmed.txt"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_RESPONSE_BYTES = 1_048_576 // 1 MiB cap for GitHub releases JSON

    enum class UpdateStatus {
        OFFLINE,
        ERROR,
        RATE_LIMITED,
        NO_RELEASES,
        UP_TO_DATE,
        /** Newer stable version found without CI build-confirmed.txt asset. */
        UPDATE_AVAILABLE_UNCONFIRMED,
        /** Newer eligible build available for the selected channel. */
        UPDATE_AVAILABLE,
    }

    data class ParsedVersion(
        val rawTag: String,
        val normalized: String,
        val major: Int,
        val minor: Int,
        val patch: Int,
        val releaseChannel: AppPreferences.UpdateChannel,
        val channelRank: Int,
        val preReleaseNumber: Int,
    ) : Comparable<ParsedVersion> {
        override fun compareTo(other: ParsedVersion): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            if (channelRank != other.channelRank) return channelRank.compareTo(other.channelRank)
            return preReleaseNumber.compareTo(other.preReleaseNumber)
        }
    }

    data class ReleaseCandidate(
        val tagName: String,
        val parsedVersion: ParsedVersion,
        val isPrerelease: Boolean,
        val isDraft: Boolean,
        val htmlUrl: String,
        val body: String,
        val publishedAt: String?,
        val apkDownloadUrl: String?,
        val apkAssetName: String?,
        val apkAssetSizeBytes: Long?,
        val isBuildConfirmed: Boolean,
    )

    data class UpdateResult(
        val status: UpdateStatus,
        val currentVersion: String,
        val latestVersion: String?,
        val releaseUrl: String?,
        val releaseNotes: String?,
        val selectedChannel: AppPreferences.UpdateChannel = AppPreferences.UpdateChannel.STABLE,
        val matchedChannel: AppPreferences.UpdateChannel? = null,
        val repository: String = AppPreferences.DEFAULT_UPDATE_GITHUB_REPO,
        val apkDownloadUrl: String? = null,
        val apkAssetName: String? = null,
        val apkAssetSizeBytes: Long? = null,
        val publishedAt: String? = null,
        val isBuildConfirmed: Boolean = false,
        val checkedAtMs: Long = System.currentTimeMillis(),
    )

    private val _latestResult = MutableStateFlow<UpdateResult?>(null)
    val latestResult: StateFlow<UpdateResult?> = _latestResult.asStateFlow()

    /**
     * Reads the actual installed app versionName from Android PackageManager,
     * falling back to [CURRENT_VERSION] in unit tests.
     */
    fun getInstalledVersionName(context: Context): String {
        return try {
            val info = context.packageManager?.getPackageInfo(context.packageName, 0)
            info?.versionName?.takeIf { it.isNotBlank() } ?: CURRENT_VERSION
        } catch (_: Throwable) {
            CURRENT_VERSION
        }
    }

    /**
     * Returns true when automatic periodic checks are enabled and the configured timeframe
     * has elapsed since the last check.
     */
    fun isPeriodicCheckDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val autoEnabled = AppPreferences.isFeatureEnabled(
            context,
            AppPreferences.KEY_FEATURE_AUTO_UPDATE,
            default = true
        )
        if (!autoEnabled) return false
        val interval = AppPreferences.getUpdateCheckInterval(context)
        if (interval == AppPreferences.UpdateCheckInterval.MANUAL || interval.intervalMs <= 0L) {
            return false
        }
        val lastCheck = AppPreferences.getLastUpdateCheckMs(context)
        return lastCheck <= 0L || (nowMs - lastCheck) >= interval.intervalMs
    }

    /**
     * Executes a check only if periodic auto-update is enabled and due.
     */
    suspend fun checkIfDue(context: Context): UpdateResult? {
        if (!isPeriodicCheckDue(context)) return null
        return check(context)
    }

    /**
     * Performs a GitHub Releases update check for the configured (or overridden) channel and repo.
     * Never throws; errors are surfaced cleanly in [UpdateResult].
     */
    suspend fun check(
        context: Context,
        channel: AppPreferences.UpdateChannel = AppPreferences.getUpdateChannel(context),
        repoSlug: String = AppPreferences.getUpdateGitHubRepo(context),
        currentVersionOverride: String? = null,
        apiBaseUrl: String = DEFAULT_API_BASE_URL,
        bypassConnectivityGuard: Boolean = false,
    ): UpdateResult = withContext(Dispatchers.IO) {
        val installedVersion = currentVersionOverride?.ifBlank { null } ?: getInstalledVersionName(context)
        val trimmedRepo = repoSlug.trim()

        if (!AppPreferences.isValidGitHubRepoSlug(trimmedRepo)) {
            return@withContext recordResult(
                context,
                UpdateResult(
                    status = UpdateStatus.ERROR,
                    currentVersion = installedVersion,
                    latestVersion = null,
                    releaseUrl = null,
                    releaseNotes = "Invalid GitHub repository format. Expected 'owner/repo'.",
                    selectedChannel = channel,
                    repository = trimmedRepo
                ),
                persistTimestamp = false
            )
        }

        if (!bypassConnectivityGuard && !SystemStatusChecker.hasInternetConnectivity(context)) {
            return@withContext recordResult(
                context,
                UpdateResult(
                    status = UpdateStatus.OFFLINE,
                    currentVersion = installedVersion,
                    latestVersion = null,
                    releaseUrl = null,
                    releaseNotes = null,
                    selectedChannel = channel,
                    repository = trimmedRepo
                ),
                persistTimestamp = false
            )
        }

        val cleanBase = apiBaseUrl.trimEnd('/')
        val isAllowedEndpoint = cleanBase.startsWith("https://api.github.com") ||
            cleanBase.startsWith("http://127.0.0.1:") ||
            cleanBase.startsWith("http://localhost:")
        if (!isAllowedEndpoint) {
            return@withContext recordResult(
                context,
                UpdateResult(
                    status = UpdateStatus.ERROR,
                    currentVersion = installedVersion,
                    latestVersion = null,
                    releaseUrl = null,
                    releaseNotes = "Blocked untrusted update API endpoint.",
                    selectedChannel = channel,
                    repository = trimmedRepo
                ),
                persistTimestamp = false
            )
        }

        val requestUrl = "$cleanBase/repos/$trimmedRepo/releases?per_page=30"

        return@withContext try {
            val conn = (URL(requestUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "wscanPlus-Android/$installedVersion")
            }

            val code = conn.responseCode
            when (code) {
                200 -> {
                    val payload = conn.inputStream.use { stream ->
                        readBoundedUtf8(stream, MAX_RESPONSE_BYTES)
                    }
                    val releasesJson = JSONArray(payload)
                    val evaluated = evaluateReleasesJson(
                        releasesArray = releasesJson,
                        currentVersion = installedVersion,
                        selectedChannel = channel,
                        repoSlug = trimmedRepo
                    )
                    recordResult(context, evaluated, persistTimestamp = true)
                }
                404 -> {
                    recordResult(
                        context,
                        UpdateResult(
                            status = UpdateStatus.NO_RELEASES,
                            currentVersion = installedVersion,
                            latestVersion = null,
                            releaseUrl = "https://github.com/$trimmedRepo/releases",
                            releaseNotes = "Repository '$trimmedRepo' not found or has no public releases.",
                            selectedChannel = channel,
                            repository = trimmedRepo
                        ),
                        persistTimestamp = true
                    )
                }
                403, 429 -> {
                    val remaining = conn.getHeaderField("X-RateLimit-Remaining")
                    val msg = if (remaining == "0") {
                        "GitHub API rate limit reached (60 unauthenticated requests/hour). Try again later."
                    } else {
                        "GitHub API returned HTTP $code (rate limited or private repository)."
                    }
                    recordResult(
                        context,
                        UpdateResult(
                            status = UpdateStatus.RATE_LIMITED,
                            currentVersion = installedVersion,
                            latestVersion = null,
                            releaseUrl = "https://github.com/$trimmedRepo/releases",
                            releaseNotes = msg,
                            selectedChannel = channel,
                            repository = trimmedRepo
                        ),
                        persistTimestamp = false
                    )
                }
                else -> {
                    recordResult(
                        context,
                        UpdateResult(
                            status = UpdateStatus.ERROR,
                            currentVersion = installedVersion,
                            latestVersion = null,
                            releaseUrl = "https://github.com/$trimmedRepo/releases",
                            releaseNotes = "GitHub API returned HTTP $code.",
                            selectedChannel = channel,
                            repository = trimmedRepo
                        ),
                        persistTimestamp = false
                    )
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Update check failed for $trimmedRepo", e)
            recordResult(
                context,
                UpdateResult(
                    status = UpdateStatus.ERROR,
                    currentVersion = installedVersion,
                    latestVersion = null,
                    releaseUrl = "https://github.com/$trimmedRepo/releases",
                    releaseNotes = e.message ?: "Network error while contacting GitHub",
                    selectedChannel = channel,
                    repository = trimmedRepo
                ),
                persistTimestamp = false
            )
        }
    }

    /**
     * Pure evaluation function: parses a GitHub `/releases` JSON array, filters out drafts and
     * releases outside [selectedChannel], picks the highest SemVer candidate, and compares it
     * against [currentVersion].
     */
    fun evaluateReleasesJson(
        releasesArray: JSONArray,
        currentVersion: String,
        selectedChannel: AppPreferences.UpdateChannel,
        repoSlug: String = AppPreferences.DEFAULT_UPDATE_GITHUB_REPO,
    ): UpdateResult {
        val candidates = mutableListOf<ReleaseCandidate>()
        for (i in 0 until releasesArray.length()) {
            val obj = releasesArray.optJSONObject(i) ?: continue
            val candidate = parseReleaseObject(obj) ?: continue
            if (candidate.isDraft) continue
            if (isReleaseEligibleForChannel(candidate, selectedChannel)) {
                candidates.add(candidate)
            }
        }

        if (candidates.isEmpty()) {
            return UpdateResult(
                status = UpdateStatus.NO_RELEASES,
                currentVersion = currentVersion,
                latestVersion = null,
                releaseUrl = "https://github.com/$repoSlug/releases",
                releaseNotes = "No published releases found on the ${selectedChannel.displayName} channel for $repoSlug.",
                selectedChannel = selectedChannel,
                repository = repoSlug
            )
        }

        // Pick highest SemVer, breaking ties by published_at ISO-8601 timestamp descending
        val best = candidates.maxWith(
            compareBy<ReleaseCandidate> { it.parsedVersion }
                .thenBy { it.publishedAt ?: "" }
        )

        val currentParsed = parseVersion(currentVersion, isPrereleaseHint = currentVersion.contains('-'))
        val newer = best.parsedVersion > currentParsed

        val safeReleaseUrl = sanitizeGitHubUrl(best.htmlUrl)
            ?: "https://github.com/$repoSlug/releases"
        val safeApkUrl = best.apkDownloadUrl?.let { sanitizeGitHubUrl(it) }

        if (!newer) {
            return UpdateResult(
                status = UpdateStatus.UP_TO_DATE,
                currentVersion = currentVersion,
                latestVersion = best.parsedVersion.normalized,
                releaseUrl = safeReleaseUrl,
                releaseNotes = best.body,
                selectedChannel = selectedChannel,
                matchedChannel = best.parsedVersion.releaseChannel,
                repository = repoSlug,
                apkDownloadUrl = safeApkUrl,
                apkAssetName = best.apkAssetName,
                apkAssetSizeBytes = best.apkAssetSizeBytes,
                publishedAt = best.publishedAt,
                isBuildConfirmed = best.isBuildConfirmed
            )
        }

        // Stable channel honors CI build-confirmed.txt verification when present on release workflow;
        // pre-release channels (Beta, Canary, Dev) do not emit build-confirmed.txt per android-release.yml.
        val requiresBuildConfirmed = selectedChannel == AppPreferences.UpdateChannel.STABLE &&
            best.parsedVersion.releaseChannel == AppPreferences.UpdateChannel.STABLE &&
            best.apkDownloadUrl == null

        val finalStatus = if (requiresBuildConfirmed && !best.isBuildConfirmed) {
            UpdateStatus.UPDATE_AVAILABLE_UNCONFIRMED
        } else {
            UpdateStatus.UPDATE_AVAILABLE
        }

        return UpdateResult(
            status = finalStatus,
            currentVersion = currentVersion,
            latestVersion = best.parsedVersion.normalized,
            releaseUrl = safeReleaseUrl,
            releaseNotes = best.body,
            selectedChannel = selectedChannel,
            matchedChannel = best.parsedVersion.releaseChannel,
            repository = repoSlug,
            apkDownloadUrl = safeApkUrl,
            apkAssetName = best.apkAssetName,
            apkAssetSizeBytes = best.apkAssetSizeBytes,
            publishedAt = best.publishedAt,
            isBuildConfirmed = best.isBuildConfirmed
        )
    }

    /**
     * Parses a version/tag string into a comparable [ParsedVersion].
     * Precedence aligns with `.github/workflows/android-release.yml`:
     *   bleeding (0) < dev/nightly (1) < alpha/canary (2) < beta (3) < rc (4) < stable (5)
     */
    fun parseVersion(rawTag: String, isPrereleaseHint: Boolean = false): ParsedVersion {
        val cleaned = rawTag.trim().trimStart('v', 'V')
        val match = SEMVER_REGEX.find(cleaned)
        val major = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val minor = match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
        val patch = match?.groupValues?.getOrNull(3)?.toIntOrNull() ?: 0
        val suffix = match?.groupValues?.getOrNull(4)?.lowercase().orEmpty()

        val (channel, rank) = when {
            suffix.isEmpty() && !isPrereleaseHint -> AppPreferences.UpdateChannel.STABLE to RANK_STABLE
            suffix.startsWith("rc") -> AppPreferences.UpdateChannel.BETA to RANK_RC
            suffix.startsWith("beta") -> AppPreferences.UpdateChannel.BETA to RANK_BETA
            suffix.startsWith("canary") || suffix.startsWith("alpha") -> AppPreferences.UpdateChannel.CANARY to RANK_CANARY
            suffix.startsWith("dev") || suffix.startsWith("nightly") || suffix.startsWith("snapshot") ->
                AppPreferences.UpdateChannel.DEV to RANK_DEV
            suffix.startsWith("bleeding") -> AppPreferences.UpdateChannel.DEV to RANK_BLEEDING
            isPrereleaseHint -> AppPreferences.UpdateChannel.DEV to RANK_DEV
            else -> AppPreferences.UpdateChannel.CANARY to RANK_CANARY
        }

        val preNum = TRAILING_INT_REGEX.find(suffix)?.value?.toIntOrNull() ?: 0
        val normalized = if (suffix.isNotEmpty()) "$major.$minor.$patch-$suffix" else "$major.$minor.$patch"

        return ParsedVersion(
            rawTag = rawTag,
            normalized = normalized,
            major = major,
            minor = minor,
            patch = patch,
            releaseChannel = channel,
            channelRank = rank,
            preReleaseNumber = preNum
        )
    }

    /** Returns true when [candidate] is strictly newer than [current] under SemVer + channel rules. */
    fun isNewer(candidate: String, current: String): Boolean {
        val c = parseVersion(candidate, isPrereleaseHint = candidate.contains('-'))
        val v = parseVersion(current, isPrereleaseHint = current.contains('-'))
        return c > v
    }

    /**
     * Cumulative channel eligibility:
     * - STABLE: non-prerelease stable releases only
     * - BETA: Stable + RC + Beta
     * - CANARY: Stable + RC + Beta + Canary/Alpha
     * - DEV: All non-draft releases (Stable + RC + Beta + Canary/Alpha + Dev/Bleeding/Nightly)
     */
    fun isReleaseEligibleForChannel(
        release: ReleaseCandidate,
        selectedChannel: AppPreferences.UpdateChannel
    ): Boolean {
        val rank = release.parsedVersion.channelRank
        return when (selectedChannel) {
            AppPreferences.UpdateChannel.STABLE -> !release.isPrerelease && rank == RANK_STABLE
            AppPreferences.UpdateChannel.BETA -> rank >= RANK_BETA
            AppPreferences.UpdateChannel.CANARY -> rank >= RANK_CANARY
            AppPreferences.UpdateChannel.DEV -> true
        }
    }

    /**
     * Validates that a release or asset download URL strictly points to HTTPS GitHub domains.
     */
    fun sanitizeGitHubUrl(rawUrl: String?): String? {
        val url = rawUrl?.trim() ?: return null
        if (url.isBlank()) return null
        return try {
            val parsed = URL(url)
            val host = parsed.host.lowercase()
            val allowedHost = host == "github.com" ||
                host.endsWith(".githubusercontent.com") ||
                host == "api.github.com"
            if (parsed.protocol.equals("https", ignoreCase = true) && allowedHost) url else null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseReleaseObject(json: JSONObject): ReleaseCandidate? {
        val tagName = json.optString("tag_name", "").trim()
        if (tagName.isBlank()) return null
        val isDraft = json.optBoolean("draft", false)
        val isPrerelease = json.optBoolean("prerelease", false)
        val htmlUrl = json.optString("html_url", "")
        val body = json.optString("body", "")
        val publishedAt = json.optString("published_at", "").ifBlank {
            json.optString("created_at", "").ifBlank { null }
        }

        val assets = json.optJSONArray("assets")
        var confirmed = false
        var bestApkUrl: String? = null
        var bestApkName: String? = null
        var bestApkSize: Long? = null

        if (assets != null) {
            var bestApkScore = -1
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                if (name == BUILD_CONFIRMED_ASSET) {
                    confirmed = true
                }
                if (name.endsWith(".apk", ignoreCase = true)) {
                    val downloadUrl = asset.optString("browser_download_url", "")
                    val size = asset.optLong("size", -1L).takeIf { it >= 0L }
                    val score = apkAssetPriority(name)
                    if (downloadUrl.isNotBlank() && score > bestApkScore) {
                        bestApkScore = score
                        bestApkUrl = downloadUrl
                        bestApkName = name
                        bestApkSize = size
                    }
                }
            }
        }

        val parsed = parseVersion(tagName, isPrereleaseHint = isPrerelease)
        return ReleaseCandidate(
            tagName = tagName,
            parsedVersion = parsed,
            isPrerelease = isPrerelease,
            isDraft = isDraft,
            htmlUrl = htmlUrl,
            body = body,
            publishedAt = publishedAt,
            apkDownloadUrl = bestApkUrl,
            apkAssetName = bestApkName,
            apkAssetSizeBytes = bestApkSize,
            isBuildConfirmed = confirmed
        )
    }

    private fun recordResult(
        context: Context,
        result: UpdateResult,
        persistTimestamp: Boolean
    ): UpdateResult {
        _latestResult.value = result
        if (persistTimestamp) {
            try {
                AppPreferences.setLastUpdateCheckMs(context, result.checkedAtMs)
            } catch (_: Exception) {}
        }
        return result
    }

    private fun readBoundedUtf8(stream: java.io.InputStream, maxBytes: Int): String {
        val baos = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n == -1) break
            total += n
            if (total > maxBytes) {
                throw IllegalStateException("GitHub releases response exceeded $maxBytes byte safety limit")
            }
            baos.write(buf, 0, n)
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    private fun apkAssetPriority(name: String): Int {
        val lower = name.lowercase()
        var score = 0
        if (lower.contains("universal")) score += 40
        else if (lower.contains("arm64")) score += 30
        if (lower.contains("release") && !lower.contains("debug")) score += 10
        if (lower.contains("x86")) score -= 5
        return score
    }

    private val SEMVER_REGEX = Regex("""(\d+)\.(\d+)(?:\.(\d+))?(?:-([a-zA-Z0-9._-]+))?""")
    private val TRAILING_INT_REGEX = Regex("""\d+$""")

    private const val RANK_BLEEDING = 0
    private const val RANK_DEV = 1
    private const val RANK_CANARY = 2
    private const val RANK_BETA = 3
    private const val RANK_RC = 4
    private const val RANK_STABLE = 5
}
