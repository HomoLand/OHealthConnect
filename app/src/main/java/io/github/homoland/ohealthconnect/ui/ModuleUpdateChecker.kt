package io.github.homoland.ohealthconnect.ui

import android.content.Context
import io.github.homoland.ohealthconnect.BuildConfig
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectCompanionStore
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executor
import java.util.concurrent.Executors

internal typealias ReleaseFetcher = (
    context: Context,
    currentVersionName: String,
    currentVersionCode: Int,
) -> ModuleUpdateChecker.UpdateCheckOutcome

internal object ModuleUpdateChecker {
    const val AUTO_CHECK_COOLDOWN_MS = 24L * 60 * 60 * 1000L
    const val AUTO_RETRY_BACKOFF_MS = 60L * 60 * 1000L
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000
    internal const val MAX_RESPONSE_BYTES = 262_144
    private const val DEFAULT_NETWORK_ERROR_MESSAGE = "无法连接 GitHub，请检查网络或前往发布页查看"

    private val SEMVER_REGEX = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?(?:\\+.*)?$")
    private val MULTIPLE_BLANK_LINES_REGEX = Regex("\\n{3,}")
    private val HEADING_PREFIX_REGEX = Regex("^#+\\s*")
    private val BULLET_PREFIX_REGEX = Regex("^[-*]\\s+")

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OHB-UpdateCheck").apply { isDaemon = true }
    }
    private val fetchLock = Any()
    private var inFlight = false
    private val pendingCallbacks = mutableListOf<(UpdateCheckOutcome) -> Unit>()
    private var manualCheckActive = false
    private var manualCheckInFlight = false
    private var pendingManualOutcome: UpdateCheckOutcome? = null
    private var manualOutcomeListener: ((UpdateCheckOutcome) -> Unit)? = null

    data class ParsedSemVer(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val preRelease: String? = null,
    ) : Comparable<ParsedSemVer> {
        override fun compareTo(other: ParsedSemVer): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            return comparePreRelease(preRelease, other.preRelease)
        }

        private fun comparePreRelease(a: String?, b: String?): Int {
            if (a == b) return 0
            if (a == null) return 1
            if (b == null) return -1
            val aParts = a.split('.')
            val bParts = b.split('.')
            val count = minOf(aParts.size, bParts.size)
            for (i in 0 until count) {
                val p1 = aParts[i]
                val p2 = bParts[i]
                if (p1 == p2) continue
                val n1 = if (p1.isNotEmpty() && p1.all { it.isDigit() }) p1.toBigIntegerOrNull() else null
                val n2 = if (p2.isNotEmpty() && p2.all { it.isDigit() }) p2.toBigIntegerOrNull() else null
                return when {
                    n1 != null && n2 != null -> n1.compareTo(n2)
                    n1 != null -> -1
                    n2 != null -> 1
                    else -> p1.compareTo(p2)
                }
            }
            return aParts.size.compareTo(bParts.size)
        }
    }

    enum class UpdateCompareResult {
        UPDATE_AVAILABLE,
        UP_TO_DATE,
        DEV_BUILD_OLDER,
        UNKNOWN,
    }

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val title: String,
        val notes: String,
        val htmlUrl: String,
        val apkDownloadUrl: String?,
        val publishedAt: String?,
    )

    sealed class UpdateCheckOutcome {
        data class Success(
            val release: ReleaseInfo,
            val compare: UpdateCompareResult,
            val fromCache: Boolean,
        ) : UpdateCheckOutcome()

        data class Error(
            val message: String,
            val rateLimited: Boolean = false,
        ) : UpdateCheckOutcome()
    }

    fun parseVersion(raw: String?): ParsedSemVer? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = if (trimmed.startsWith('v') || trimmed.startsWith('V')) {
            trimmed.substring(1).trim()
        } else {
            trimmed
        }
        val match = SEMVER_REGEX.matchEntire(normalized) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        val pre = match.groupValues[4].takeIf { it.isNotEmpty() }
        return ParsedSemVer(major = major, minor = minor, patch = patch, preRelease = pre)
    }

    fun isDevOrCiBuild(versionName: String, versionCode: Int): Boolean {
        val trimmed = versionName.trim()
        val pre = parseVersion(trimmed)?.preRelease?.lowercase().orEmpty()
        val preSegments = if (pre.isEmpty()) emptyList() else pre.split('.')
        return "dev" in preSegments ||
            "ci" in preSegments ||
            pre.endsWith(".dev") ||
            pre.endsWith(".ci") ||
            trimmed.contains("-dev.", ignoreCase = true) ||
            trimmed.contains("-ci.", ignoreCase = true) ||
            (trimmed == "1.0.0" && versionCode <= 1)
    }

    fun compareVersions(
        currentVersionName: String,
        currentVersionCode: Int,
        latestVersionName: String,
    ): UpdateCompareResult {
        val current = parseVersion(currentVersionName) ?: return UpdateCompareResult.UNKNOWN
        val latest = parseVersion(latestVersionName) ?: return UpdateCompareResult.UNKNOWN
        return if (latest > current) {
            if (isDevOrCiBuild(currentVersionName, currentVersionCode)) {
                UpdateCompareResult.DEV_BUILD_OLDER
            } else {
                UpdateCompareResult.UPDATE_AVAILABLE
            }
        } else {
            UpdateCompareResult.UP_TO_DATE
        }
    }

    private fun JSONObject.optNonNullString(key: String, trim: Boolean = true): String {
        if (!has(key) || isNull(key)) return ""
        val raw = optString(key, "")
        return if (trim) raw.trim() else raw
    }

    fun parseGitHubReleaseJson(jsonText: String): ReleaseInfo? {
        val obj = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val tagName = obj.optNonNullString("tag_name")
        val htmlUrl = obj.optNonNullString("html_url")
        if (tagName.isEmpty() || !BridgePageUi.isSafeExternalUrl(htmlUrl)) return null

        val title = obj.optNonNullString("name").ifEmpty { tagName }
        val body = obj.optNonNullString("body", trim = false)
        val publishedAt = obj.optNonNullString("published_at").takeIf { it.isNotEmpty() }
        val versionName = tagName.removePrefix("v").removePrefix("V").trim()
        if (versionName.isEmpty()) return null

        var fallbackApkUrl: String? = null
        var preferredApkUrl: String? = null
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val assetName = asset.optNonNullString("name")
                val downloadUrl = asset.optNonNullString("browser_download_url")
                if (!assetName.endsWith(".apk", ignoreCase = true)) continue
                if (!BridgePageUi.isSafeExternalUrl(downloadUrl)) continue
                if (assetName.startsWith("OHealthConnect-", ignoreCase = true)) {
                    preferredApkUrl = downloadUrl
                    break
                }
                if (fallbackApkUrl == null) {
                    fallbackApkUrl = downloadUrl
                }
            }
        }

        return ReleaseInfo(
            tagName = tagName,
            versionName = versionName,
            title = title,
            notes = body,
            htmlUrl = htmlUrl,
            apkDownloadUrl = preferredApkUrl ?: fallbackApkUrl,
            publishedAt = publishedAt,
        )
    }

    fun formatReleaseNotes(rawBody: String, maxChars: Int = 2000): String {
        if (maxChars <= 0) return ""
        val normalized = rawBody.replace("\r\n", "\n").replace('\r', '\n')
        val cleanedLines = normalized.lines().map { line ->
            var s = line.trimEnd()
            s = HEADING_PREFIX_REGEX.replace(s, "")
            s = BULLET_PREFIX_REGEX.replace(s, "• ")
            s = s.replace("**", "").replace("`", "")
            s
        }
        val collapsed = MULTIPLE_BLANK_LINES_REGEX.replace(cleanedLines.joinToString("\n"), "\n\n").trim()
        if (collapsed.length <= maxChars) return collapsed
        if (maxChars <= 3) {
            var end = maxChars
            if (end > 0 && Character.isHighSurrogate(collapsed[end - 1])) {
                end--
            }
            return collapsed.substring(0, end)
        }
        var end = maxChars - 3
        if (end > 0 && Character.isHighSurrogate(collapsed[end - 1])) {
            end--
        }
        return collapsed.substring(0, end).trimEnd() + "..."
    }

    fun isManualCheckInFlight(): Boolean =
        synchronized(fetchLock) { manualCheckActive && manualCheckInFlight }

    fun startManualUpdateCheck(
        context: Context,
        listener: (UpdateCheckOutcome) -> Unit,
    ) {
        startManualUpdateCheck(
            context = context,
            currentVersionName = BuildConfig.VERSION_NAME,
            currentVersionCode = BuildConfig.VERSION_CODE,
            fetcher = ::fetchLatestReleaseBlocking,
            executorOverride = executor,
            listener = listener,
        )
    }

    internal fun startManualUpdateCheck(
        context: Context,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        fetcher: ReleaseFetcher = ::fetchLatestReleaseBlocking,
        executorOverride: Executor = executor,
        listener: (UpdateCheckOutcome) -> Unit,
    ) {
        val appContext = context.applicationContext ?: context
        val alreadyRunning = synchronized(fetchLock) {
            manualCheckActive = true
            pendingManualOutcome = null
            manualOutcomeListener = listener
            if (manualCheckInFlight) {
                true
            } else {
                manualCheckInFlight = true
                false
            }
        }
        if (alreadyRunning) return

        checkLatestReleaseAsync(
            context = appContext,
            forceNetwork = true,
            currentVersionName = currentVersionName,
            currentVersionCode = currentVersionCode,
            fetcher = fetcher,
            executorOverride = executorOverride,
        ) { outcome ->
            val targetListener = synchronized(fetchLock) {
                manualCheckInFlight = false
                if (manualCheckActive) {
                    pendingManualOutcome = outcome
                    manualOutcomeListener
                } else {
                    null
                }
            }
            if (targetListener != null) {
                runCatching { targetListener(outcome) }.onFailure { err ->
                    if (err is VirtualMachineError) throw err
                }
            }
        }
    }

    fun attachManualCheckListener(listener: (UpdateCheckOutcome) -> Unit) {
        val buffered = synchronized(fetchLock) {
            if (!manualCheckActive) return
            manualOutcomeListener = listener
            pendingManualOutcome
        }
        if (buffered != null) {
            runCatching { listener(buffered) }.onFailure { err ->
                if (err is VirtualMachineError) throw err
            }
        }
    }

    fun consumePendingManualOutcome(outcome: UpdateCheckOutcome): Boolean =
        synchronized(fetchLock) {
            if (pendingManualOutcome !== outcome) return false
            pendingManualOutcome = null
            manualOutcomeListener = null
            manualCheckActive = false
            true
        }

    fun detachManualCheckListener(listener: (UpdateCheckOutcome) -> Unit) {
        synchronized(fetchLock) {
            if (manualOutcomeListener === listener) {
                manualOutcomeListener = null
            }
        }
    }

    fun clearManualCheck(listener: (UpdateCheckOutcome) -> Unit) {
        synchronized(fetchLock) {
            if (manualOutcomeListener === listener || manualOutcomeListener == null) {
                manualOutcomeListener = null
                pendingManualOutcome = null
                manualCheckActive = false
            }
        }
    }

    fun checkLatestReleaseAsync(
        context: Context,
        forceNetwork: Boolean,
        onResult: (UpdateCheckOutcome) -> Unit,
    ) {
        checkLatestReleaseAsync(
            context = context,
            forceNetwork = forceNetwork,
            currentVersionName = BuildConfig.VERSION_NAME,
            currentVersionCode = BuildConfig.VERSION_CODE,
            nowProvider = System::currentTimeMillis,
            fetcher = ::fetchLatestReleaseBlocking,
            executorOverride = executor,
            onResult = onResult,
        )
    }

    internal fun checkLatestReleaseAsync(
        context: Context,
        forceNetwork: Boolean,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        nowProvider: () -> Long = System::currentTimeMillis,
        fetcher: ReleaseFetcher = ::fetchLatestReleaseBlocking,
        executorOverride: Executor = executor,
        onResult: (UpdateCheckOutcome) -> Unit,
    ) {
        val appContext = context.applicationContext ?: context
        if (!forceNetwork) {
            val now = nowProvider()
            val cached = HealthConnectCompanionStore.loadCachedRelease(
                appContext,
                expectedAppVersionName = currentVersionName,
                expectedAppVersionCode = currentVersionCode,
            )
            val lastCheckMs = HealthConnectCompanionStore.lastUpdateCheckMs(appContext)
            if (cached != null && now >= lastCheckMs && now - lastCheckMs < AUTO_CHECK_COOLDOWN_MS) {
                val compare = compareVersions(
                    currentVersionName,
                    currentVersionCode,
                    cached.versionName,
                )
                onResult(UpdateCheckOutcome.Success(cached, compare, fromCache = true))
                return
            }
            val lastAttemptMs = HealthConnectCompanionStore.lastUpdateAttemptMs(appContext)
            if (lastAttemptMs > lastCheckMs && now >= lastAttemptMs && now - lastAttemptMs < AUTO_RETRY_BACKOFF_MS) {
                onResult(UpdateCheckOutcome.Error("跳过频繁检查"))
                return
            }
        }

        val shouldLaunch = synchronized(fetchLock) {
            pendingCallbacks.add(onResult)
            if (inFlight) {
                false
            } else {
                inFlight = true
                true
            }
        }
        if (!shouldLaunch) return

        try {
            executorOverride.execute {
                var outcome: UpdateCheckOutcome = UpdateCheckOutcome.Error(DEFAULT_NETWORK_ERROR_MESSAGE)
                try {
                    outcome = runCatching {
                        fetcher(appContext, currentVersionName, currentVersionCode)
                    }.getOrElse { err ->
                        if (err is VirtualMachineError) throw err
                        UpdateCheckOutcome.Error(DEFAULT_NETWORK_ERROR_MESSAGE)
                    }
                } finally {
                    val callbacks = synchronized(fetchLock) {
                        inFlight = false
                        val copy = pendingCallbacks.toList()
                        pendingCallbacks.clear()
                        copy
                    }
                    callbacks.forEach { cb ->
                        runCatching { cb(outcome) }.onFailure { err ->
                            if (err is VirtualMachineError) throw err
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            val callbacks = synchronized(fetchLock) {
                inFlight = false
                val copy = pendingCallbacks.toList()
                pendingCallbacks.clear()
                copy
            }
            if (t is VirtualMachineError) throw t
            val fallback = UpdateCheckOutcome.Error(DEFAULT_NETWORK_ERROR_MESSAGE)
            callbacks.forEach { cb ->
                runCatching { cb(fallback) }.onFailure { err ->
                    if (err is VirtualMachineError) throw err
                }
            }
        }
    }

    private fun fetchLatestReleaseBlocking(
        context: Context,
        currentVersionName: String,
        currentVersionCode: Int,
    ): UpdateCheckOutcome {
        val attemptMs = System.currentTimeMillis()
        HealthConnectCompanionStore.recordUpdateAttempt(context, attemptMs)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(ModuleMetadata.GITHUB_LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "OHealthConnect/$currentVersionName")
            }
            processHttpResponse(context, conn, currentVersionName, currentVersionCode, System.currentTimeMillis())
        } catch (_: Throwable) {
            UpdateCheckOutcome.Error(DEFAULT_NETWORK_ERROR_MESSAGE)
        } finally {
            conn?.disconnect()
        }
    }

    internal fun processHttpResponse(
        context: Context,
        conn: HttpURLConnection,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        nowMs: Long = System.currentTimeMillis(),
    ): UpdateCheckOutcome {
        val code = conn.responseCode
        return when (code) {
            HttpURLConnection.HTTP_OK -> {
                val body = readBoundedUtf8(conn.inputStream, MAX_RESPONSE_BYTES)
                    ?: return UpdateCheckOutcome.Error("版本信息过大，请前往发布页查看")
                val release = parseGitHubReleaseJson(body)
                    ?: return UpdateCheckOutcome.Error("无法解析版本信息，请前往发布页查看")
                HealthConnectCompanionStore.saveCachedRelease(
                    context = context,
                    release = release,
                    checkedAtMs = nowMs,
                    appVersionName = currentVersionName,
                    appVersionCode = currentVersionCode,
                )
                val compare = compareVersions(
                    currentVersionName,
                    currentVersionCode,
                    release.versionName,
                )
                UpdateCheckOutcome.Success(release, compare, fromCache = false)
            }
            HttpURLConnection.HTTP_NOT_MODIFIED -> {
                runCatching { conn.errorStream?.close() }
                val cached = HealthConnectCompanionStore.loadCachedRelease(
                    context = context,
                    expectedAppVersionName = currentVersionName,
                    expectedAppVersionCode = currentVersionCode,
                )
                if (cached != null) {
                    val compare = compareVersions(
                        currentVersionName,
                        currentVersionCode,
                        cached.versionName,
                    )
                    UpdateCheckOutcome.Success(cached, compare, fromCache = true)
                } else {
                    UpdateCheckOutcome.Error("版本信息未变更，请稍后重试")
                }
            }
            HttpURLConnection.HTTP_FORBIDDEN,
            429,
            -> {
                runCatching { conn.errorStream?.close() }
                UpdateCheckOutcome.Error("请求过于频繁，请稍后重试或前往发布页查看", rateLimited = true)
            }
            HttpURLConnection.HTTP_NOT_FOUND -> {
                runCatching { conn.errorStream?.close() }
                UpdateCheckOutcome.Error("暂未找到正式发布版本")
            }
            else -> {
                runCatching { conn.errorStream?.close() }
                UpdateCheckOutcome.Error(DEFAULT_NETWORK_ERROR_MESSAGE)
            }
        }
    }

    internal fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_RESPONSE_BYTES): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        input.use { stream ->
            while (true) {
                val remaining = (maxBytes + 1) - total
                if (remaining <= 0) break
                val read = stream.read(buf, 0, minOf(buf.size, remaining))
                if (read <= 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
