package io.github.homoland.ohealthconnect.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.healthconnect.HealthConnectCompanionStore
import io.github.homoland.ohealthconnect.ui.ModuleUpdateChecker.UpdateCheckOutcome
import io.github.homoland.ohealthconnect.ui.ModuleUpdateChecker.UpdateCompareResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ModuleUpdateAndMetadataTest {
    @Test
    fun parseVersionHandlesStandardPrefixesPreReleaseAndInvalid() {
        val v1 = ModuleUpdateChecker.parseVersion("v2.1.10")
        assertNotNull(v1)
        assertEquals(ModuleUpdateChecker.ParsedSemVer(2, 1, 10, null), v1)

        val v2 = ModuleUpdateChecker.parseVersion("V2.1.9-rc.1+build.42")
        assertNotNull(v2)
        assertEquals(ModuleUpdateChecker.ParsedSemVer(2, 1, 9, "rc.1"), v2)

        assertNull(ModuleUpdateChecker.parseVersion(""))
        assertNull(ModuleUpdateChecker.parseVersion("  "))
        assertNull(ModuleUpdateChecker.parseVersion("2.1"))
        assertNull(ModuleUpdateChecker.parseVersion("release-2.1.0"))
    }

    @Test
    fun parsedSemVerOrdersNumericAndPreReleaseCorrectly() {
        val v212 = ModuleUpdateChecker.parseVersion("2.1.2")!!
        val v2110 = ModuleUpdateChecker.parseVersion("2.1.10")!!
        val v212Beta1 = ModuleUpdateChecker.parseVersion("2.1.2-beta.1")!!
        val v212Beta2 = ModuleUpdateChecker.parseVersion("2.1.2-beta.2")!!
        val v212Alpha = ModuleUpdateChecker.parseVersion("2.1.2-alpha")!!

        assertTrue(v2110 > v212)
        assertTrue(v212 > v212Beta2)
        assertTrue(v212Beta2 > v212Beta1)
        assertTrue(v212Beta1 > v212Alpha)
    }

    @Test
    fun compareVersionsDistinguishesReleaseUpdateAndDevBuilds() {
        assertEquals(
            UpdateCompareResult.UPDATE_AVAILABLE,
            ModuleUpdateChecker.compareVersions("2.1.1", 120, "2.2.0"),
        )
        assertEquals(
            UpdateCompareResult.UP_TO_DATE,
            ModuleUpdateChecker.compareVersions("2.2.0", 125, "2.2.0"),
        )
        assertEquals(
            UpdateCompareResult.UP_TO_DATE,
            ModuleUpdateChecker.compareVersions("2.2.0", 125, "2.1.9"),
        )
        assertEquals(
            UpdateCompareResult.DEV_BUILD_OLDER,
            ModuleUpdateChecker.compareVersions("1.0.0", 1, "2.2.0"),
        )
        assertEquals(
            UpdateCompareResult.DEV_BUILD_OLDER,
            ModuleUpdateChecker.compareVersions("1.0.0-ci.abc1234", 80, "2.2.0"),
        )
        assertEquals(
            UpdateCompareResult.UP_TO_DATE,
            ModuleUpdateChecker.compareVersions("2.2.1-dev", 18, "2.2.0"),
        )
        assertEquals(
            UpdateCompareResult.UP_TO_DATE,
            ModuleUpdateChecker.compareVersions("2.2.1-ci", 18, "2.2.0"),
        )
        assertEquals(
            UpdateCompareResult.DEV_BUILD_OLDER,
            ModuleUpdateChecker.compareVersions("2.2.1-dev", 18, "2.2.1"),
        )
        assertEquals(
            UpdateCompareResult.UNKNOWN,
            ModuleUpdateChecker.compareVersions("2.1.1", 120, "nightly"),
        )
    }

    @Test
    fun parseGitHubReleaseJsonPrefersOHealthConnectApkAndRejectsUnsafeUrls() {
        val json = """
            {
              "tag_name": "v2.2.0",
              "name": "v2.2.0",
              "html_url": "https://github.com/HomoLand/OHealthConnect/releases/tag/v2.2.0",
              "published_at": "2026-12-17T10:00:00Z",
              "body": "## 更新内容\n- **新增** 页面说明\n- 支持 `FTMS` 状态栏",
              "assets": [
                {
                  "name": "other-tool.apk",
                  "browser_download_url": "https://example.com/other-tool.apk"
                },
                {
                  "name": "OHealthConnect-2.2.0.apk",
                  "browser_download_url": "https://github.com/HomoLand/OHealthConnect/releases/download/v2.2.0/OHealthConnect-2.2.0.apk"
                }
              ]
            }
        """.trimIndent()
        val parsed = ModuleUpdateChecker.parseGitHubReleaseJson(json)
        assertNotNull(parsed)
        assertEquals("v2.2.0", parsed?.tagName)
        assertEquals("2.2.0", parsed?.versionName)
        assertEquals(
            "https://github.com/HomoLand/OHealthConnect/releases/download/v2.2.0/OHealthConnect-2.2.0.apk",
            parsed?.apkDownloadUrl,
        )

        val unsafeJson = """
            {
              "tag_name": "v2.2.0",
              "html_url": "http://insecure.example.com/release",
              "assets": []
            }
        """.trimIndent()
        assertNull(ModuleUpdateChecker.parseGitHubReleaseJson(unsafeJson))
        assertNull(ModuleUpdateChecker.parseGitHubReleaseJson("{invalid"))
    }

    @Test
    fun formatReleaseNotesCleansMarkdownAndTruncates() {
        val raw = "### Highlights\r\n- **Fix** `treadmill` bug\r\n\r\n\r\n* Keep log clean"
        val cleaned = ModuleUpdateChecker.formatReleaseNotes(raw)
        assertEquals("Highlights\n• Fix treadmill bug\n\n• Keep log clean", cleaned)

        val longText = "a".repeat(2500)
        val truncated = ModuleUpdateChecker.formatReleaseNotes(longText, maxChars = 100)
        assertEquals(100, truncated.length)
        assertTrue(truncated.endsWith("..."))
    }

    @Test
    fun hostCompatibilityClassificationAndDiagnostics() {
        assertEquals(
            HostCompatStatus.MATCHED,
            ModuleMetadata.classifyHostCompatibility("6.13.4_39b2b02_261224", BridgeConstants.VERIFIED_VERSIONS),
        )
        assertEquals(
            HostCompatStatus.MATCHED,
            ModuleMetadata.classifyHostCompatibility("6.13.3_cca23a1_261221", BridgeConstants.VERIFIED_VERSIONS),
        )
        assertEquals(
            HostCompatStatus.MATCHED,
            ModuleMetadata.classifyHostCompatibility("6.13.2_002f743_261208", BridgeConstants.VERIFIED_VERSIONS),
        )
        assertEquals(
            HostCompatStatus.MINOR_DIFF,
            ModuleMetadata.classifyHostCompatibility("6.13.5_9999999_270101", BridgeConstants.VERIFIED_VERSIONS),
        )
        assertEquals(
            HostCompatStatus.MISMATCH,
            ModuleMetadata.classifyHostCompatibility("6.14.0_0000001_270101", BridgeConstants.VERIFIED_VERSIONS),
        )
        assertEquals(
            HostCompatStatus.NOT_INSTALLED,
            ModuleMetadata.classifyHostCompatibility(null, BridgeConstants.VERIFIED_VERSIONS),
        )
        assertEquals("6.13.2-6.13.4", ModuleMetadata.formatVerifiedSummary(BridgeConstants.VERIFIED_VERSIONS))

        val diag = ModuleMetadata.buildDiagnosticText(
            moduleVersionName = "2.1.1",
            moduleVersionCode = 123,
            hostInfo = HostVersionInfo(
                installedVersionName = "6.13.4_39b2b02_261224",
                installedVersionCode = 6130400L,
                targetVersion = BridgeConstants.TARGET_VERSION,
                status = HostCompatStatus.MATCHED,
            ),
            androidRelease = "16",
            sdkInt = 36,
            deviceModel = "PMA120",
        )
        assertTrue(diag.contains("v2.1.1 (123)"))
        assertTrue(diag.contains("6.13.4_39b2b02_261224 (6130400)"))
        assertTrue(diag.contains("已验证"))
        assertTrue(diag.contains("6.13.2-6.13.4"))
        assertTrue(diag.contains("Android 16 (API 36)"))

        assertEquals("2.2.1-ci", ModuleMetadata.compactVersionName("2.2.1-ci.60655b7"))
        assertEquals("2.2.1-dev", ModuleMetadata.compactVersionName("2.2.1-dev.60655b7"))
        assertEquals("2.2.1-dev", ModuleMetadata.compactVersionName("2.2.1-dev"))
        assertEquals("2.2.0", ModuleMetadata.compactVersionName("2.2.0"))

        assertEquals(
            "v2.2.1-dev · 60655b7 · Build 18",
            ModuleMetadata.formatAboutVersionLine("2.2.1-dev", 18, "60655b7"),
        )
        assertEquals(
            "v2.2.1-ci.60655b7 · Build 18",
            ModuleMetadata.formatAboutVersionLine("2.2.1-ci.60655b7", 18, "60655b7"),
        )
        assertEquals(
            "v2.2.0 · Build 17",
            ModuleMetadata.formatAboutVersionLine("2.2.0", 17, ""),
        )

        val diagWithSha = ModuleMetadata.buildDiagnosticText(
            moduleVersionName = "2.2.1-dev",
            moduleVersionCode = 18,
            hostInfo = HostVersionInfo(
                installedVersionName = "6.13.3_cca23a1_261221",
                installedVersionCode = 6130300L,
                targetVersion = BridgeConstants.TARGET_VERSION,
                status = HostCompatStatus.MATCHED,
            ),
            gitSha = "60655b7",
            androidRelease = "16",
            sdkInt = 36,
            deviceModel = "PMA120",
        )
        assertTrue(diagWithSha.contains("v2.2.1-dev (18, 60655b7)"))
        assertEquals("2.3.0-rc.1.dev", ModuleMetadata.compactVersionName("2.3.0-rc.1.dev"))
        assertEquals("2.3.0-rc.1.dev", ModuleMetadata.compactVersionName("2.3.0-rc.1.dev.60655b7"))
        assertEquals("2.3.0-rc.1.ci", ModuleMetadata.compactVersionName("2.3.0-rc.1.ci.60655b7"))
        assertTrue(ModuleUpdateChecker.isDevOrCiBuild("2.3.0-rc.1.dev", 19))
        assertTrue(ModuleUpdateChecker.isDevOrCiBuild("2.3.0-rc.1.ci.60655b7", 19))
        assertFalse(ModuleUpdateChecker.isDevOrCiBuild("2.3.0-rc.1", 19))
    }

    @Test
    fun formatVerifiedSummaryCollapsesContiguousPatchRanges() {
        assertEquals("6.13.2-6.13.4", ModuleMetadata.formatVerifiedSummary(BridgeConstants.VERIFIED_VERSIONS))
        assertEquals("6.13.2-6.13.3", ModuleMetadata.formatVerifiedSummary(listOf("6.13.3_a", "6.13.2_b")))
        assertEquals("6.13.2", ModuleMetadata.formatVerifiedSummary(listOf("6.13.2_b")))
        assertEquals("6.13.4 / 6.13.2", ModuleMetadata.formatVerifiedSummary(listOf("6.13.4_a", "6.13.2_b")))
        assertEquals(
            "6.14.0-6.14.1 / 6.13.2-6.13.4",
            ModuleMetadata.formatVerifiedSummary(listOf("6.14.1_a", "6.14.0_b", "6.13.4_c", "6.13.3_d", "6.13.2_e")),
        )
        assertEquals("6.13.2 / custom", ModuleMetadata.formatVerifiedSummary(listOf("6.13.2_a", "6.13.2_b", "custom_1")))
        assertEquals("", ModuleMetadata.formatVerifiedSummary(emptyList()))
    }

    @Test
    fun hostCompatibilityEdgeCasesAndDiagnosticFormatting() {
        // 2-arg overload
        assertEquals(
            HostCompatStatus.MATCHED,
            ModuleMetadata.classifyHostCompatibility("6.13.3_cca23a1_261221", "6.13.3_cca23a1_261221"),
        )
        assertEquals(
            HostCompatStatus.MINOR_DIFF,
            ModuleMetadata.classifyHostCompatibility("6.13.3", "6.13.3_cca23a1_261221"),
        )
        assertEquals(
            HostCompatStatus.MINOR_DIFF,
            ModuleMetadata.classifyHostCompatibility("6.13.2", BridgeConstants.VERIFIED_VERSIONS),
        )
        assertEquals(
            HostCompatStatus.MINOR_DIFF,
            ModuleMetadata.classifyHostCompatibility("6.13.3_foo", BridgeConstants.VERIFIED_VERSIONS),
        )
        assertEquals(
            HostCompatStatus.NOT_INSTALLED,
            ModuleMetadata.classifyHostCompatibility("", BridgeConstants.VERIFIED_VERSIONS),
        )
        assertEquals(
            HostCompatStatus.NOT_INSTALLED,
            ModuleMetadata.classifyHostCompatibility("   ", BridgeConstants.VERIFIED_VERSIONS),
        )
        // Non-numeric / single-segment strings must NOT match as MINOR_DIFF.
        assertEquals(
            HostCompatStatus.MISMATCH,
            ModuleMetadata.classifyHostCompatibility("6", BridgeConstants.VERIFIED_VERSIONS),
        )
        assertEquals(
            HostCompatStatus.MISMATCH,
            ModuleMetadata.classifyHostCompatibility("foo", listOf("foo_bar")),
        )
        assertEquals(
            HostCompatStatus.MISMATCH,
            ModuleMetadata.classifyHostCompatibility("6.13.3", emptyList()),
        )

        val minorDiag = ModuleMetadata.buildDiagnosticText(
            moduleVersionName = "2.2.0",
            moduleVersionCode = 17,
            hostInfo = HostVersionInfo(
                installedVersionName = "6.13.5",
                installedVersionCode = null,
                targetVersion = BridgeConstants.TARGET_VERSION,
                status = HostCompatStatus.MINOR_DIFF,
            ),
            androidRelease = "16",
            sdkInt = 36,
            deviceModel = "PMA120",
        )
        assertTrue(minorDiag.contains("6.13.5 [同系列动态适配]"))

        val mismatchDiag = ModuleMetadata.buildDiagnosticText(
            moduleVersionName = "2.2.0",
            moduleVersionCode = 17,
            hostInfo = HostVersionInfo(
                installedVersionName = "7.0.0",
                installedVersionCode = 7000000L,
                targetVersion = BridgeConstants.TARGET_VERSION,
                status = HostCompatStatus.MISMATCH,
                verifiedVersions = emptyList(),
            ),
            androidRelease = "16",
            sdkInt = 36,
            deviceModel = "PMA120",
        )
        assertTrue(mismatchDiag.contains("7.0.0 (7000000) [跨版本动态适配]"))
        assertTrue(mismatchDiag.contains("已验证基线: ${BridgeConstants.TARGET_VERSION}"))

        val blankDiag = ModuleMetadata.buildDiagnosticText(
            moduleVersionName = "2.2.0",
            moduleVersionCode = 17,
            hostInfo = HostVersionInfo(
                installedVersionName = "   ",
                installedVersionCode = 123L,
                targetVersion = BridgeConstants.TARGET_VERSION,
                status = HostCompatStatus.NOT_INSTALLED,
            ),
            androidRelease = "16",
            sdkInt = 36,
            deviceModel = "PMA120",
        )
        assertTrue(blankDiag.contains("OPPO 健康: 未安装 [未安装]"))
    }

    @Test
    fun parseGitHubReleaseJsonHandlesJsonNullFieldsSafely() {
        val json = """
            {
              "tag_name": "v2.3.0",
              "name": null,
              "html_url": "https://github.com/HomoLand/OHealthConnect/releases/tag/v2.3.0",
              "published_at": null,
              "body": null,
              "assets": [
                {
                  "name": null,
                  "browser_download_url": null
                },
                {
                  "name": "OHealthConnect-2.3.0.apk",
                  "browser_download_url": "https://github.com/HomoLand/OHealthConnect/releases/download/v2.3.0/OHealthConnect-2.3.0.apk"
                }
              ]
            }
        """.trimIndent()
        val parsed = ModuleUpdateChecker.parseGitHubReleaseJson(json)
        assertNotNull(parsed)
        assertEquals("v2.3.0", parsed?.title)
        assertEquals("", parsed?.notes)
        assertNull(parsed?.publishedAt)
        assertEquals(
            "https://github.com/HomoLand/OHealthConnect/releases/download/v2.3.0/OHealthConnect-2.3.0.apk",
            parsed?.apkDownloadUrl,
        )
    }

    @Test
    fun parsedSemVerTreatsHyphenatedIdentifiersAsNonNumericPerSemVer() {
        val numeric = ModuleUpdateChecker.parseVersion("1.0.0-1")!!
        val hyphenated = ModuleUpdateChecker.parseVersion("1.0.0--1")!!
        val alpha = ModuleUpdateChecker.parseVersion("1.0.0-alpha")!!

        assertTrue(hyphenated > numeric)
        assertTrue(alpha > hyphenated)
    }

    @Test
    fun formatReleaseNotesHandlesSmallMaxCharsAndSurrogatePairs() {
        assertEquals("", ModuleUpdateChecker.formatReleaseNotes("hello", maxChars = 0))
        assertEquals("", ModuleUpdateChecker.formatReleaseNotes("hello", maxChars = -1))
        assertEquals("ab", ModuleUpdateChecker.formatReleaseNotes("abcdef", maxChars = 2))
        assertEquals("abc", ModuleUpdateChecker.formatReleaseNotes("abcdef", maxChars = 3))

        val emojiBody = "123456\uD83D\uDE00890"
        val truncatedAtPair = ModuleUpdateChecker.formatReleaseNotes(emojiBody, maxChars = 10)
        assertEquals("123456...", truncatedAtPair)
        assertFalse(Character.isHighSurrogate(truncatedAtPair.substringBefore("...").last()))

        val tinyEmoji = "\uD83D\uDE00abc"
        assertEquals("", ModuleUpdateChecker.formatReleaseNotes(tinyEmoji, maxChars = 1))
    }

    @Test
    fun isSafeExternalUrlRequiresHttpsAndNonBlankHost() {
        assertTrue(BridgePageUi.isSafeExternalUrl("https://github.com/HomoLand/OHealthConnect"))
        assertFalse(BridgePageUi.isSafeExternalUrl("http://github.com/HomoLand/OHealthConnect"))
        assertFalse(BridgePageUi.isSafeExternalUrl("https://"))
        assertFalse(BridgePageUi.isSafeExternalUrl("https:///releases"))
        assertFalse(BridgePageUi.isSafeExternalUrl("javascript:alert(1)"))
        assertFalse(BridgePageUi.isSafeExternalUrl("   "))
    }

    @Test
    fun cachedReleaseCommitsSynchronouslyAndInvalidatesOnAppVersionChange() {
        val (ctx, values, commits) = memoryPrefsContext()
        val release = sampleRelease("v2.2.0", "2.2.0")
        HealthConnectCompanionStore.saveCachedRelease(
            context = ctx,
            release = release,
            checkedAtMs = 1_000_000L,
            appVersionName = "2.2.0",
            appVersionCode = 17,
        )
        assertEquals(1, commits.get())
        assertNotNull(
            HealthConnectCompanionStore.loadCachedRelease(
                ctx,
                expectedAppVersionName = "2.2.0",
                expectedAppVersionCode = 17,
            ),
        )
        assertNull(
            HealthConnectCompanionStore.loadCachedRelease(
                ctx,
                expectedAppVersionName = "2.3.0",
                expectedAppVersionCode = 19,
            ),
        )
        assertTrue(values.isNotEmpty())
    }

    @Test
    fun clockSkewDoesNotFreezeAutoChecksOrBackoff() {
        val (ctx, _, _) = memoryPrefsContext()
        HealthConnectCompanionStore.saveCachedRelease(
            context = ctx,
            release = sampleRelease("v2.2.0", "2.2.0"),
            checkedAtMs = 10_000L,
            appVersionName = "2.2.0",
            appVersionCode = 17,
        )

        val fetchCalls = AtomicInteger(0)
        var outcome: UpdateCheckOutcome? = null
        ModuleUpdateChecker.checkLatestReleaseAsync(
            context = ctx,
            forceNetwork = false,
            currentVersionName = "2.2.0",
            currentVersionCode = 17,
            nowProvider = { 5_000L },
            fetcher = { _, _, _ ->
                fetchCalls.incrementAndGet()
                UpdateCheckOutcome.Success(sampleRelease("v2.3.0", "2.3.0"), UpdateCompareResult.UPDATE_AVAILABLE, false)
            },
            executorOverride = Executor { it.run() },
        ) {
            outcome = it
        }
        assertEquals(1, fetchCalls.get())
        assertEquals("2.3.0", (outcome as UpdateCheckOutcome.Success).release.versionName)

        // Attempt timestamp ahead of current wall clock must not trigger retry backoff.
        val (ctx2, _, _) = memoryPrefsContext()
        HealthConnectCompanionStore.recordUpdateAttempt(ctx2, 20_000L)
        val attemptCalls = AtomicInteger(0)
        var attemptOutcome: UpdateCheckOutcome? = null
        ModuleUpdateChecker.checkLatestReleaseAsync(
            context = ctx2,
            forceNetwork = false,
            currentVersionName = "2.2.0",
            currentVersionCode = 17,
            nowProvider = { 10_000L },
            fetcher = { _, _, _ ->
                attemptCalls.incrementAndGet()
                UpdateCheckOutcome.Error("network")
            },
            executorOverride = Executor { it.run() },
        ) {
            attemptOutcome = it
        }
        assertEquals(1, attemptCalls.get())
        assertTrue(attemptOutcome is UpdateCheckOutcome.Error)
    }

    @Test
    fun staleAppVersionBypassesCacheDuringAutoCheck() {
        val (ctx, _, _) = memoryPrefsContext()
        HealthConnectCompanionStore.saveCachedRelease(
            context = ctx,
            release = sampleRelease("v2.2.0", "2.2.0"),
            checkedAtMs = 10_000L,
            appVersionName = "2.2.0",
            appVersionCode = 17,
        )

        val fetchCalls = AtomicInteger(0)
        var outcome: UpdateCheckOutcome? = null
        ModuleUpdateChecker.checkLatestReleaseAsync(
            context = ctx,
            forceNetwork = false,
            currentVersionName = "2.3.0",
            currentVersionCode = 19,
            nowProvider = { 20_000L },
            fetcher = { _, _, _ ->
                fetchCalls.incrementAndGet()
                UpdateCheckOutcome.Success(sampleRelease("v2.3.0", "2.3.0"), UpdateCompareResult.UP_TO_DATE, false)
            },
            executorOverride = Executor { it.run() },
        ) {
            outcome = it
        }
        assertEquals(1, fetchCalls.get())
        assertFalse((outcome as UpdateCheckOutcome.Success).fromCache)
    }

    @Test
    fun inFlightCoalescingIsolatesThrowingCallbacksAndResetsOnExecutorFailure() {
        val (ctx, _, _) = memoryPrefsContext()
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val done = CountDownLatch(2)
        val fetchCount = AtomicInteger(0)
        var secondOutcome: UpdateCheckOutcome? = null

        val fetcher: ReleaseFetcher = { _, _, _ ->
            fetchCount.incrementAndGet()
            started.countDown()
            gate.await(5, TimeUnit.SECONDS)
            UpdateCheckOutcome.Success(sampleRelease("v2.3.0", "2.3.0"), UpdateCompareResult.UPDATE_AVAILABLE, false)
        }

        ModuleUpdateChecker.checkLatestReleaseAsync(
            context = ctx,
            forceNetwork = true,
            currentVersionName = "2.2.0",
            currentVersionCode = 17,
            fetcher = fetcher,
        ) {
            done.countDown()
            throw IllegalStateException("boom in first callback")
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        ModuleUpdateChecker.checkLatestReleaseAsync(
            context = ctx,
            forceNetwork = true,
            currentVersionName = "2.2.0",
            currentVersionCode = 17,
            fetcher = fetcher,
        ) { outcome ->
            secondOutcome = outcome
            done.countDown()
        }
        gate.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(1, fetchCount.get())
        assertTrue(secondOutcome is UpdateCheckOutcome.Success)

        var rejectedOutcome: UpdateCheckOutcome? = null
        ModuleUpdateChecker.checkLatestReleaseAsync(
            context = ctx,
            forceNetwork = true,
            currentVersionName = "2.2.0",
            currentVersionCode = 17,
            executorOverride = Executor { throw RejectedExecutionException("full") },
        ) {
            rejectedOutcome = it
        }
        assertTrue(rejectedOutcome is UpdateCheckOutcome.Error)

        // Verify inFlight was reset and a subsequent call still executes.
        var recoveryOutcome: UpdateCheckOutcome? = null
        ModuleUpdateChecker.checkLatestReleaseAsync(
            context = ctx,
            forceNetwork = true,
            currentVersionName = "2.2.0",
            currentVersionCode = 17,
            fetcher = { _, _, _ ->
                UpdateCheckOutcome.Success(sampleRelease("v2.3.1", "2.3.1"), UpdateCompareResult.UPDATE_AVAILABLE, false)
            },
            executorOverride = Executor { it.run() },
        ) {
            recoveryOutcome = it
        }
        assertEquals("2.3.1", (recoveryOutcome as UpdateCheckOutcome.Success).release.versionName)
    }

    @Test
    fun readBoundedUtf8AndHttpResponsesRejectOversizeCloseErrorStreamAndPropagateRateLimit() {
        val exactBytes = ByteArray(ModuleUpdateChecker.MAX_RESPONSE_BYTES) { 'a'.code.toByte() }
        val exactResult = ModuleUpdateChecker.readBoundedUtf8(ByteArrayInputStream(exactBytes))
        assertNotNull(exactResult)
        assertEquals(ModuleUpdateChecker.MAX_RESPONSE_BYTES, exactResult?.length)

        val overBytes = ByteArray(ModuleUpdateChecker.MAX_RESPONSE_BYTES + 1) { 'a'.code.toByte() }
        assertNull(ModuleUpdateChecker.readBoundedUtf8(ByteArrayInputStream(overBytes)))

        val (ctx, _, _) = memoryPrefsContext()
        val oversizedConn = fakeHttpConnection(200, input = ByteArrayInputStream(overBytes))
        val oversizedOutcome = ModuleUpdateChecker.processHttpResponse(ctx, oversizedConn, "2.2.0", 17, 1000L)
        assertTrue(oversizedOutcome is UpdateCheckOutcome.Error)
        assertEquals("版本信息过大，请前往发布页查看", (oversizedOutcome as UpdateCheckOutcome.Error).message)

        val closed403 = AtomicBoolean(false)
        val conn403 = fakeHttpConnection(403, error = trackingCloseStream(closed403))
        val outcome403 = ModuleUpdateChecker.processHttpResponse(ctx, conn403, "2.2.0", 17, 1000L)
        assertTrue(closed403.get())
        assertTrue((outcome403 as UpdateCheckOutcome.Error).rateLimited)

        val closed429 = AtomicBoolean(false)
        val conn429 = fakeHttpConnection(429, error = trackingCloseStream(closed429))
        val outcome429 = ModuleUpdateChecker.processHttpResponse(ctx, conn429, "2.2.0", 17, 1000L)
        assertTrue(closed429.get())
        assertTrue((outcome429 as UpdateCheckOutcome.Error).rateLimited)

        val closed404 = AtomicBoolean(false)
        val conn404 = fakeHttpConnection(404, error = trackingCloseStream(closed404))
        val outcome404 = ModuleUpdateChecker.processHttpResponse(ctx, conn404, "2.2.0", 17, 1000L)
        assertTrue(closed404.get())
        assertFalse((outcome404 as UpdateCheckOutcome.Error).rateLimited)

        val closed304 = AtomicBoolean(false)
        val conn304Uncached = fakeHttpConnection(304, error = trackingCloseStream(closed304))
        val outcome304Uncached = ModuleUpdateChecker.processHttpResponse(ctx, conn304Uncached, "2.2.0", 17, 1000L)
        assertTrue(closed304.get())
        assertTrue(outcome304Uncached is UpdateCheckOutcome.Error)

        HealthConnectCompanionStore.saveCachedRelease(
            ctx,
            sampleRelease("v2.3.0", "2.3.0"),
            1000L,
            appVersionName = "2.2.0",
            appVersionCode = 17,
        )
        val conn304Cached = fakeHttpConnection(304)
        val outcome304Cached = ModuleUpdateChecker.processHttpResponse(ctx, conn304Cached, "2.2.0", 17, 2000L)
        assertTrue(outcome304Cached is UpdateCheckOutcome.Success)
        assertTrue((outcome304Cached as UpdateCheckOutcome.Success).fromCache)
    }

    @Test
    fun manualUpdateCheckPreservesOutcomeAcrossRotationAndReAttach() {
        val (ctx, _, _) = memoryPrefsContext()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val fetchCalls = AtomicInteger(0)
        var oldOutcome: UpdateCheckOutcome? = null
        var newOutcome: UpdateCheckOutcome? = null
        val deliveredToNew = CountDownLatch(1)

        val oldListener: (UpdateCheckOutcome) -> Unit = { oldOutcome = it }
        val newListener: (UpdateCheckOutcome) -> Unit = {
            newOutcome = it
            deliveredToNew.countDown()
        }

        try {
            ModuleUpdateChecker.startManualUpdateCheck(
                context = ctx,
                currentVersionName = "2.2.0",
                currentVersionCode = 17,
                fetcher = { _, _, _ ->
                    fetchCalls.incrementAndGet()
                    started.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                    UpdateCheckOutcome.Success(
                        sampleRelease("v2.3.0", "2.3.0"),
                        UpdateCompareResult.UPDATE_AVAILABLE,
                        fromCache = false,
                    )
                },
                listener = oldListener,
            )

            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(ModuleUpdateChecker.isManualCheckInFlight())

            // Simulate old Activity destroying during rotation while request is in flight.
            ModuleUpdateChecker.detachManualCheckListener(oldListener)
            gate.countDown()

            // Wait briefly until the background fetch completes and buffers the pending outcome.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (ModuleUpdateChecker.isManualCheckInFlight() && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertFalse(ModuleUpdateChecker.isManualCheckInFlight())
            assertNull(oldOutcome)

            // Recreated Activity attaches its listener and receives + consumes the buffered outcome.
            ModuleUpdateChecker.attachManualCheckListener(newListener)
            assertTrue(deliveredToNew.await(5, TimeUnit.SECONDS))
            val outcome = newOutcome
            assertNotNull(outcome)
            assertTrue(ModuleUpdateChecker.consumePendingManualOutcome(outcome!!))
            assertFalse(ModuleUpdateChecker.consumePendingManualOutcome(outcome))
            assertEquals(1, fetchCalls.get())
        } finally {
            ModuleUpdateChecker.clearManualCheck(newListener)
        }
    }

    @Test
    fun manualUpdateCheckClearOnBackAllowsQuickReopenAndReArmWithoutStuckState() {
        val (ctx, _, _) = memoryPrefsContext()
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val fetchCalls = AtomicInteger(0)
        var oldOutcome: UpdateCheckOutcome? = null
        var reopenedOutcome: UpdateCheckOutcome? = null
        val reopenedDelivered = CountDownLatch(1)

        val oldListener: (UpdateCheckOutcome) -> Unit = { oldOutcome = it }
        val reopenedListener: (UpdateCheckOutcome) -> Unit = {
            reopenedOutcome = it
            reopenedDelivered.countDown()
        }

        try {
            ModuleUpdateChecker.startManualUpdateCheck(
                context = ctx,
                currentVersionName = "2.2.0",
                currentVersionCode = 17,
                fetcher = { _, _, _ ->
                    fetchCalls.incrementAndGet()
                    started.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                    UpdateCheckOutcome.Success(
                        sampleRelease("v2.3.1", "2.3.1"),
                        UpdateCompareResult.UPDATE_AVAILABLE,
                        fromCache = false,
                    )
                },
                listener = oldListener,
            )

            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(ModuleUpdateChecker.isManualCheckInFlight())

            // Simulate user pressing Back (!isChangingConfigurations) mid-flight.
            ModuleUpdateChecker.clearManualCheck(oldListener)
            assertFalse(ModuleUpdateChecker.isManualCheckInFlight())

            // Reopening passively must not auto-attach to the cancelled check or stay stuck.
            ModuleUpdateChecker.attachManualCheckListener(reopenedListener)
            assertFalse(ModuleUpdateChecker.isManualCheckInFlight())

            // Explicitly tapping "检查更新" again while the HTTP flight is still running re-arms cleanly.
            ModuleUpdateChecker.startManualUpdateCheck(
                context = ctx,
                currentVersionName = "2.2.0",
                currentVersionCode = 17,
                listener = reopenedListener,
            )
            assertTrue(ModuleUpdateChecker.isManualCheckInFlight())

            gate.countDown()
            assertTrue(reopenedDelivered.await(5, TimeUnit.SECONDS))
            assertNull(oldOutcome)
            val outcome = reopenedOutcome as UpdateCheckOutcome.Success
            assertEquals("2.3.1", outcome.release.versionName)
            assertTrue(ModuleUpdateChecker.consumePendingManualOutcome(outcome))
            assertFalse(ModuleUpdateChecker.isManualCheckInFlight())
            assertEquals(1, fetchCalls.get())

            // A cancelled check that completes while no Activity re-armed must not deliver on later open.
            val started2 = CountDownLatch(1)
            val gate2 = CountDownLatch(1)
            var staleOutcome: UpdateCheckOutcome? = null
            val listener3: (UpdateCheckOutcome) -> Unit = { staleOutcome = it }
            ModuleUpdateChecker.startManualUpdateCheck(
                context = ctx,
                currentVersionName = "2.2.0",
                currentVersionCode = 17,
                fetcher = { _, _, _ ->
                    started2.countDown()
                    gate2.await(5, TimeUnit.SECONDS)
                    UpdateCheckOutcome.Error("cancelled")
                },
                listener = oldListener,
            )
            assertTrue(started2.await(5, TimeUnit.SECONDS))
            ModuleUpdateChecker.clearManualCheck(oldListener)
            gate2.countDown()
            Thread.sleep(50)
            ModuleUpdateChecker.attachManualCheckListener(listener3)
            assertNull(staleOutcome)
            assertFalse(ModuleUpdateChecker.isManualCheckInFlight())
        } finally {
            ModuleUpdateChecker.clearManualCheck(reopenedListener)
        }
    }

    private fun sampleRelease(tag: String, version: String) = ModuleUpdateChecker.ReleaseInfo(
        tagName = tag,
        versionName = version,
        title = tag,
        notes = "notes",
        htmlUrl = "https://github.com/HomoLand/OHealthConnect/releases/tag/$tag",
        apkDownloadUrl = null,
        publishedAt = "2026-12-17T00:00:00Z",
    )

    private fun trackingCloseStream(closed: AtomicBoolean): InputStream =
        object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
            override fun close() {
                closed.set(true)
                super.close()
            }
        }

    private fun fakeHttpConnection(
        statusCode: Int,
        input: InputStream = ByteArrayInputStream(ByteArray(0)),
        error: InputStream? = null,
    ): HttpURLConnection = object : HttpURLConnection(URL("https://api.github.com/repos/HomoLand/OHealthConnect/releases/latest")) {
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun connect() {}
        override fun getResponseCode(): Int = statusCode
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream? = error
    }

    private fun memoryPrefsContext(): Triple<Context, MutableMap<String, Any?>, AtomicInteger> {
        val loader = javaClass.classLoader!!
        val values = linkedMapOf<String, Any?>()
        val commits = AtomicInteger(0)
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
            when (method.name) {
                "putString" -> {
                    values[args!![0] as String] = args[1] as? String
                    editor
                }
                "putInt" -> {
                    values[args!![0] as String] = args[1] as Int
                    editor
                }
                "putLong" -> {
                    values[args!![0] as String] = args[1] as Long
                    editor
                }
                "putBoolean" -> {
                    values[args!![0] as String] = args[1] as Boolean
                    editor
                }
                "remove" -> {
                    values.remove(args!![0] as String)
                    editor
                }
                "clear" -> {
                    values.clear()
                    editor
                }
                "commit" -> {
                    commits.incrementAndGet()
                    true
                }
                "apply" -> null
                else -> editor
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> values[args!![0] as String] as? String ?: args[1] as? String
                "getInt" -> values[args!![0] as String] as? Int ?: args[1] as Int
                "getLong" -> values[args!![0] as String] as? Long ?: args[1] as Long
                "getBoolean" -> values[args!![0] as String] as? Boolean ?: args[1] as Boolean
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
        val ctx = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
        return Triple(ctx, values, commits)
    }
}
