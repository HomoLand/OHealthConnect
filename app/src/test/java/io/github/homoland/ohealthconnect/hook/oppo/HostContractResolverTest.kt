package io.github.homoland.ohealthconnect.hook.oppo

import android.content.Context
import android.content.ContextWrapper
import android.view.View
import io.github.homoland.ohealthconnect.BuildConfig
import io.github.homoland.ohealthconnect.hook.ftms.FtmsScanFilterHook
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.Adler32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HostContractResolverTest {
    @After
    fun cleanup() {
        HostContractResolver.resetForTesting()
    }

    @Test
    fun cacheJsonRoundTripsAndRejectsMismatchedFingerprintOrSchema() {
        val snapshot = HostProfiles.PROFILE_6_13_2.copy(
            profileId = "dynamic",
            resolutionSource = HostResolutionSource.DYNAMIC_DEX_SCAN,
            matchedSymbols = setOf("bleClient", "treadmillManager"),
            missingSymbols = setOf("captureQrHandleMethod"),
        )
        val raw = HostProfiles.toCacheJson(snapshot, "1234:5678:2")

        val restored = HostProfiles.fromCacheJson(raw, "1234:5678:2")
        assertNotNull(restored)
        assertEquals(HostResolutionSource.DYNAMIC_CACHED, restored!!.resolutionSource)
        assertEquals("u0.b", restored.accountGateway)
        assertEquals("p", restored.accountGatewayMethod)
        assertEquals("cj.b", restored.bleClient)
        assertEquals("q0", restored.weightScaleClaimMethod)
        assertEquals("b0", restored.permCallbackDeniedMethod)
        assertEquals(setOf("bleClient", "treadmillManager"), restored.matchedSymbols)
        assertEquals(setOf("captureQrHandleMethod"), restored.missingSymbols)

        assertNull(HostProfiles.fromCacheJson(raw, "1234:9999:2"))
        assertNull(HostProfiles.fromCacheJson(raw.replace("\"schema\":2", "\"schema\":99"), "1234:5678:2"))
        assertNull(HostProfiles.fromCacheJson("{broken", "1234:5678:2"))
    }

    @Test
    fun structuralReflectionDerivesDriftedClassesAndMethodsAndGuardsAccountAddListener() {
        // Base with intentionally wrong obfuscated names to prove reflection overwrites them,
        // while keeping VERIFIED_PROFILE so accountAddListenerMethod ("f") is preserved.
        val verifiedBase = HostProfiles.DEFAULT.copy(
            resolutionSource = HostResolutionSource.VERIFIED_PROFILE,
            loginListener = "wrong.LoginListener",
            accountAddListenerMethod = "f",
            booheeBinderBindMethod = "wrongBind",
            booheeBinderSearchMethod = "wrongSearch",
            bindCallbackAdapter = "wrong.Adapter",
            bindCallbackSuccessMethod = "wrongSuccess",
            permCallbackInterface = "wrong.PermIface",
            booheeScaleBinder = ShiftedHostFixture.BooheeBinderStub::class.java.name,
            bhDeviceManager = ShiftedHostFixture.BhManagerStub::class.java.name,
            permHelper = ShiftedHostFixture.PermHelperStub::class.java.name,
        )

        val resolved = HostContractResolver.deriveByStructuralReflection(javaClass.classLoader!!, verifiedBase)
        assertEquals("xBind", resolved.booheeBinderBindMethod)
        assertEquals("xSearch", resolved.booheeBinderSearchMethod)
        assertEquals(ShiftedHostFixture.BindAdapterStub::class.java.name, resolved.bindCallbackAdapter)
        assertEquals("xSuccess", resolved.bindCallbackSuccessMethod)
        assertEquals(ShiftedHostFixture.PermCallbackStub::class.java.name, resolved.permCallbackInterface)
        // Must NOT overwrite verified 6.13.3 addLoginListener ("f") with removeLoginListener ("e").
        assertEquals("je.b", resolved.loginListener)
        assertEquals("f", resolved.accountAddListenerMethod)
        assertFalse(resolved.missingSymbols.contains("accountAddListenerMethod"))

        // Non-verified fallback profile with ambiguous IAccount (e and f) must flag missingSymbols.
        val unverifiedBase = HostProfiles.DEFAULT.copy(
            resolutionSource = HostResolutionSource.FALLBACK_DEFAULT,
            loginListener = "wrong.LoginListener",
            accountAddListenerMethod = "f",
        )
        val unverifiedResolved = HostContractResolver.deriveByStructuralReflection(javaClass.classLoader!!, unverifiedBase)
        assertEquals("je.b", unverifiedResolved.loginListener)
        assertTrue(unverifiedResolved.missingSymbols.contains("accountAddListenerMethod"))
    }

    @Test
    fun initializeUsesCacheHitHandlesCorruptCacheAndRespectsSkipDexScan() {
        val tempDir = Files.createTempDirectory("ohb-resolver-test").toFile()
        try {
            val fakeApk = File(tempDir, "host.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val cacheDir = File(tempDir, "cache").apply { mkdirs() }
            val cacheFile = File(cacheDir, "ohealthconnect_host_contract_v1.json")
            val fingerprint = "${fakeApk.length()}:${fakeApk.lastModified()}:${HostProfiles.CACHE_SCHEMA_VERSION}:${BuildConfig.VERSION_CODE}"

            // 1) Cache hit with minimal-probe-passing classes (qg.a.h + ScaleModelKeysStub in test classpath).
            val cachedSnapshot = HostProfiles.PROFILE_6_13_3.copy(
                profileId = "dynamic",
                resolutionSource = HostResolutionSource.DYNAMIC_DEX_SCAN,
                scaleModelKeys = ShiftedHostFixture.ScaleModelKeysStub::class.java.name,
                matchedSymbols = setOf("dex:accountGateway"),
                missingSymbols = setOf("dex:pairDeviceInfo"),
            )
            cacheFile.writeText(HostProfiles.toCacheJson(cachedSnapshot, fingerprint), Charsets.UTF_8)
            val emptyCl = object : ClassLoader(javaClass.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    // Force verified profile check to miss on a non-fixture class while keeping qg.a / gq.a loadable.
                    if (name == HostProfiles.PROFILE_6_13_3.couiPreferenceSection) {
                        throw ClassNotFoundException(name)
                    }
                    return super.loadClass(name, resolve)
                }
            }
            val hit = HostContractResolver.initialize(
                cl = emptyCl,
                apkPath = fakeApk.absolutePath,
                cacheDir = cacheDir,
                skipDexScan = true,
            )
            assertEquals(HostResolutionSource.DYNAMIC_CACHED, hit.resolutionSource)
            assertEquals("f", hit.accountAddListenerMethod)
            assertEquals(hit, HostContractResolver.current())

            // 2) Corrupt JSON falls back cleanly to FALLBACK_DEFAULT when skipDexScan = true.
            cacheFile.writeText("{corrupt json", Charsets.UTF_8)
            val fallback = HostContractResolver.initialize(
                cl = emptyCl,
                apkPath = fakeApk.absolutePath,
                cacheDir = cacheDir,
                skipDexScan = true,
            )
            assertEquals(HostResolutionSource.FALLBACK_DEFAULT, fallback.resolutionSource)
            assertEquals("unverified-fallback", fallback.profileId)

            // 3) Partial DEX scan missing critical keys is NOT persisted to cache.
            cacheFile.delete()
            val partialApk = File(tempDir, "partial.apk")
            ZipOutputStream(FileOutputStream(partialApk)).use { zos ->
                zos.putNextEntry(ZipEntry("classes.dex"))
                zos.write(buildSyntheticPairInfoDex(duplicate = false))
                zos.closeEntry()
            }
            val scanned = HostContractResolver.initialize(
                cl = emptyCl,
                apkPath = partialApk.absolutePath,
                cacheDir = cacheDir,
                skipDexScan = false,
            )
            assertEquals(HostResolutionSource.DYNAMIC_DEX_SCAN, scanned.resolutionSource)
            assertTrue(scanned.missingSymbols.contains("dex:accountGateway"))
            assertTrue(scanned.missingSymbols.contains("dex:scaleModelKeys"))
            assertTrue(scanned.matchedSymbols.contains("dex:pairDeviceInfo"))
            assertFalse("Partial scan missing critical keys must not be cached", cacheFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun applyDexScanRecordsUnresolvedKeysInMissingSymbols() {
        val result = HostContractResolver.applyDexScan(
            HostProfiles.DEFAULT,
            HostDexScanner.DexScanResult(
                classes = mapOf("pairDeviceInfo" to "zz.p"),
                methods = mapOf("accountAddListenerMethod" to "f"),
            ),
        )
        assertEquals("zz.p", result.pairDeviceInfo)
        assertEquals("f", result.accountAddListenerMethod)
        assertTrue(result.matchedSymbols.contains("dex:pairDeviceInfo"))
        assertTrue(result.matchedSymbols.contains("dex:accountAddListenerMethod"))
        assertTrue(result.missingSymbols.contains("dex:accountGateway"))
        assertTrue(result.missingSymbols.contains("dex:scaleModelKeys"))
        assertTrue(result.missingSymbols.contains("dex:permCallbackDeniedMethod"))
    }

    @Test
    fun structuralReflectionDerivesFtmsAndScannerChains() {
        val base = HostProfiles.DEFAULT.copy(
            resolutionSource = HostResolutionSource.FALLBACK_DEFAULT,
            treadmillManager = "wrong.TM",
            bleClient = "wrong.Client",
            bleGattChannel = "wrong.Gatt",
            bleNotifyListener = "wrong.Notify",
            bleActionCallback = "wrong.Cb",
            bleActionCallbackMethod = "wrongCbMtd",
            bleActionResult = "wrong.Res",
            treadmillExtData = "wrong.Ext",
            runDataManager = "wrong.RunMgr",
            runDataDetailMethod = "wrongDetail",
            runDataOneTimeSportMethod = "wrongSport",
            mixBluetoothScanner = "wrong.Scanner",
            bleScanCallback = "wrong.ScanCb",
            weightScaleClaimMethod = "wrongClaim",
            weightDeviceInfo = "wrong.WeightInfo",
            basicStateVmDataMethod = "wrongData",
            captureQrHandleMethod = "wrongQr",
        )
        val resolved = HostContractResolver.deriveByStructuralReflection(javaClass.classLoader!!, base)
        assertEquals(
            com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel.TreadmillManagerStub::class.java.name,
            resolved.treadmillManager,
        )
        assertEquals(
            com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel.BleClientStub::class.java.name,
            resolved.bleClient,
        )
        assertEquals(
            com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel.BleGattStub::class.java.name,
            resolved.bleGattChannel,
        )
        assertEquals(
            com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel.NotifyListenerStub::class.java.name,
            resolved.bleNotifyListener,
        )
        assertEquals(
            com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel.ActionCallbackStub::class.java.name,
            resolved.bleActionCallback,
        )
        assertEquals("xOnResult", resolved.bleActionCallbackMethod)
        assertEquals(
            com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel.ActionResultStub::class.java.name,
            resolved.bleActionResult,
        )
        assertEquals(
            com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel.ExtDataSubStub::class.java.name,
            resolved.treadmillExtData,
        )
        assertEquals(
            com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningViewModel.RunDataMgrStub::class.java.name,
            resolved.runDataManager,
        )
        assertEquals("xDetail", resolved.runDataDetailMethod)
        assertEquals("xSport", resolved.runDataOneTimeSportMethod)
        assertEquals(
            com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListViewModel.ScannerStub::class.java.name,
            resolved.mixBluetoothScanner,
        )
        assertEquals(
            com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListViewModel.ScanCbStub::class.java.name,
            resolved.bleScanCallback,
        )
        assertEquals("xClaim", resolved.weightScaleClaimMethod)
        assertEquals(
            com.heytap.device.manager.WeightScaleServiceImpl.WeightInfoStub::class.java.name,
            resolved.weightDeviceInfo,
        )
        assertEquals("xData", resolved.basicStateVmDataMethod)
        assertEquals("xHandleQr", resolved.captureQrHandleMethod)

        val expectedMatched = setOf(
            "treadmillManager",
            "bleClient",
            "bleGattChannel",
            "bleNotifyListener",
            "bleActionCallback",
            "treadmillExtData",
            "runDataManager",
            "mixBluetoothScanner",
            "bleScanCallback",
            "weightScaleClaimMethod",
            "weightDeviceInfo",
            "basicStateVmDataMethod",
            "captureQrHandleMethod",
        )
        expectedMatched.forEach { key ->
            assertTrue("Expected matched symbol: $key", key in resolved.matchedSymbols)
            assertFalse("Unexpected missing symbol: $key", key in resolved.missingSymbols)
        }

        // Missing anchors still degrade gracefully into missingSymbols without crashing.
        val missingAnchorCl = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == "com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel" ||
                    name == OppoHostContract.DEVICE_LIST_VIEW_MODEL
                ) {
                    throw ClassNotFoundException(name)
                }
                return super.loadClass(name, resolve)
            }
        }
        val degraded = HostContractResolver.deriveByStructuralReflection(missingAnchorCl, base)
        assertTrue(degraded.missingSymbols.contains("treadmillManager"))
        assertTrue(degraded.missingSymbols.contains("mixBluetoothScanner"))
    }

    @Test
    fun unseenHostDexScanWritesCacheAtomicallyAndReloadsMissingSymbols() {
        val tempDir = Files.createTempDirectory("ohb-roundtrip-test").toFile()
        try {
            val cacheDir = File(tempDir, "cache").apply { mkdirs() }
            val cacheFile = File(cacheDir, "ohealthconnect_host_contract_v1.json")
            val apk = File(tempDir, "unseen.apk")
            val keysClassName = ShiftedHostFixture.ScaleModelKeysStub::class.java.name
            ZipOutputStream(FileOutputStream(apk)).use { zos ->
                zos.putNextEntry(ZipEntry("classes.dex"))
                zos.write(buildSyntheticCriticalDex(keysClassName))
                zos.closeEntry()
            }
            val unseenCl = object : ClassLoader(javaClass.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name == HostProfiles.PROFILE_6_13_3.couiPreferenceSection) {
                        throw ClassNotFoundException(name)
                    }
                    return super.loadClass(name, resolve)
                }
            }

            // 1) First initialize runs DEX scan passing CRITICAL_DEX_KEYS and writes cache atomically.
            val first = HostContractResolver.initialize(
                cl = unseenCl,
                apkPath = apk.absolutePath,
                cacheDir = cacheDir,
                skipDexScan = false,
            )
            assertEquals(HostResolutionSource.DYNAMIC_DEX_SCAN, first.resolutionSource)
            assertEquals("qg.a", first.accountGateway)
            assertEquals("h", first.accountGatewayMethod)
            assertEquals(keysClassName, first.scaleModelKeys)
            assertTrue("Complete critical DEX scan must persist cache", cacheFile.isFile)
            assertTrue(first.missingSymbols.contains("dex:permCallbackDeniedMethod"))
            assertTrue(first.missingSymbols.contains("dex:accountAddListenerMethod"))
            assertTrue(first.missingSymbols.contains("dex:booheeBinderCancelBindMethod"))
            assertTrue(first.missingSymbols.contains("dex:booheeBinderEndSearchMethod"))

            // 2) Second initialize reloads from cache and preserves missingSymbols verbatim.
            HostContractResolver.resetForTesting()
            val reloaded = HostContractResolver.initialize(
                cl = unseenCl,
                apkPath = apk.absolutePath,
                cacheDir = cacheDir,
                skipDexScan = true,
            )
            assertEquals(HostResolutionSource.DYNAMIC_CACHED, reloaded.resolutionSource)
            assertEquals("qg.a", reloaded.accountGateway)
            assertEquals("h", reloaded.accountGatewayMethod)
            assertEquals(keysClassName, reloaded.scaleModelKeys)
            assertTrue(reloaded.missingSymbols.contains("dex:permCallbackDeniedMethod"))
            assertTrue(reloaded.missingSymbols.contains("dex:accountAddListenerMethod"))
            assertTrue(reloaded.missingSymbols.contains("dex:booheeBinderCancelBindMethod"))
            assertTrue(reloaded.missingSymbols.contains("dex:booheeBinderEndSearchMethod"))
            assertFalse(OppoAfuLifecycleHook.shouldRegisterLoginListener(reloaded))
            assertFalse(OppoAfuLifecycleHook.shouldHookBinderMethod("booheeBinderCancelBindMethod", reloaded))
            assertFalse(OppoAfuLifecycleHook.shouldHookBinderMethod("booheeBinderEndSearchMethod", reloaded))
            assertFalse(BooheeMeasureHook.isPermDeniedMethodResolved(reloaded))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dexScannerIgnoresNestedDexZipEntries() {
        val tempDir = Files.createTempDirectory("ohb-nested-dex-test").toFile()
        try {
            val apk = File(tempDir, "nested.apk")
            ZipOutputStream(FileOutputStream(apk)).use { zos ->
                zos.putNextEntry(ZipEntry("classes2/evil.dex"))
                zos.write(buildSyntheticPairInfoDex(duplicate = false, includeCtor = true))
                zos.closeEntry()
            }
            val res = HostDexScanner.scanApk(apk.absolutePath)
            assertNull("Nested classesX/*.dex entries must be ignored", res.classes["pairDeviceInfo"])
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun lifecycleAndMeasureHooksGuardMissingSymbols() {
        val clean = HostProfiles.PROFILE_6_13_3
        assertTrue(OppoAfuLifecycleHook.shouldHookBinderMethod("booheeBinderCancelBindMethod", clean))
        assertTrue(OppoAfuLifecycleHook.shouldHookBinderMethod("booheeBinderEndSearchMethod", clean))
        assertTrue(OppoAfuLifecycleHook.shouldRegisterLoginListener(clean))
        assertTrue(BooheeMeasureHook.isPermDeniedMethodResolved(clean))

        val missingCancel = clean.copy(missingSymbols = setOf("dex:booheeBinderCancelBindMethod"))
        assertFalse(OppoAfuLifecycleHook.shouldHookBinderMethod("booheeBinderCancelBindMethod", missingCancel))
        assertTrue(OppoAfuLifecycleHook.shouldHookBinderMethod("booheeBinderEndSearchMethod", missingCancel))

        val missingEnd = clean.copy(missingSymbols = setOf("booheeBinderEndSearchMethod"))
        assertFalse(OppoAfuLifecycleHook.shouldHookBinderMethod("booheeBinderEndSearchMethod", missingEnd))

        assertFalse(OppoAfuLifecycleHook.shouldRegisterLoginListener(clean.copy(missingSymbols = setOf("accountAddListenerMethod"))))
        assertFalse(OppoAfuLifecycleHook.shouldRegisterLoginListener(clean.copy(missingSymbols = setOf("dex:accountAddListenerMethod"))))
        assertFalse(OppoAfuLifecycleHook.shouldRegisterLoginListener(clean.copy(missingSymbols = setOf("loginListener"))))

        val missingPerm = clean.copy(missingSymbols = setOf("dex:permCallbackDeniedMethod"))
        assertFalse(BooheeMeasureHook.isPermDeniedMethodResolved(missingPerm))
        val grantedMtd = PermCallbackFixture::class.java.getDeclaredMethod("granted")
        assertFalse(BooheeMeasureHook.isPermGrantedMethod(grantedMtd, "denied", missingPerm))
        assertTrue(BooheeMeasureHook.isPermGrantedMethod(grantedMtd, "denied", clean))
    }

    @Test
    fun dexScannerMatchesUniquePairDeviceInfoAndRejectsAmbiguousDuplicate() {
        val uniqueDex = buildSyntheticPairInfoDex(duplicate = false, includeCtor = true)
        val resUnique = HostDexScanner.scanDexBytes(listOf(uniqueDex))
        assertEquals("zz.p", resUnique.classes["pairDeviceInfo"])

        val dupDex = buildSyntheticPairInfoDex(duplicate = true, includeCtor = true)
        val resDup = HostDexScanner.scanDexBytes(listOf(dupDex))
        assertNull("Ambiguous duplicate must be rejected", resDup.classes["pairDeviceInfo"])
    }

    @Test
    fun dexScannerHandlesNewArrayWidthConstStringJumboPayloadsAndMutf8() {
        val dex = buildSyntheticPairInfoDex(
            duplicate = false,
            includeCtor = true,
            includeRichBytecode = true,
            pairInfoString = "PairDeviceInfo{deviceName='\u00E9\u4E2D",
        )
        val res = HostDexScanner.scanDexBytes(listOf(dex))
        assertEquals("zz.p", res.classes["pairDeviceInfo"])
    }

    @Test
    fun dexScannerRejectsTruncatedAndMalformedDexSafely() {
        val badDexList = mutableListOf<ByteArray>()
        badDexList.add(ByteArray(0))
        badDexList.add("dex\n035\u0000".toByteArray(Charsets.US_ASCII))
        // Valid magic, negative/huge stringIdsSize
        badDexList.add(
            ByteArray(112).also { b ->
                "dex\n035\u0000".toByteArray(Charsets.US_ASCII).copyInto(b, 0)
                b[56] = 0xFF.toByte(); b[57] = 0xFF.toByte(); b[58] = 0xFF.toByte(); b[59] = 0x7F.toByte()
            },
        )
        // Valid magic, huge classDefsSize
        badDexList.add(
            ByteArray(112).also { b ->
                "dex\n035\u0000".toByteArray(Charsets.US_ASCII).copyInto(b, 0)
                b[96] = 0x10; b[100] = 112
            },
        )
        val res = HostDexScanner.scanDexBytes(badDexList)
        assertTrue(res.classes.isEmpty())
        assertTrue(res.methods.isEmpty())
    }

    @Test
    fun ftmsScanFilterHookPreservesOriginalListenerAndUsesWeakReference() {
        FtmsScanFilterHook.clearCachedListenersForTesting()
        val ctx = ContextWrapper(null)
        val view = RecordingView(ctx)
        val original = View.OnClickListener {}
        val ftmsLambda = View.OnClickListener {}
        view.setOnClickListener(original)

        // First FTMS bind saves original.
        assertTrue(FtmsScanFilterHook.saveOriginalClickListenerIfNeeded(view) { view.listener })
        view.setOnClickListener(ftmsLambda)
        // Repeated FTMS bind must NOT overwrite saved original with ftmsLambda.
        assertFalse(FtmsScanFilterHook.saveOriginalClickListenerIfNeeded(view) { view.listener })
        assertSame(original, FtmsScanFilterHook.cachedOriginalListenerForTesting(view))

        // Clearing weak ref and failing fallback must clear stale FTMS listener and unhook view.
        FtmsScanFilterHook.putCachedListenerRefForTesting(view, WeakReference(null))
        assertFalse(FtmsScanFilterHook.restoreOriginalClickListenerIfHooked(view) { null })
        assertFalse(FtmsScanFilterHook.isViewHookedForTesting(view))
        assertNull(view.listener)

        // Re-binding and restoring via non-null fallback installs rebuilt listener and unhooks view.
        view.setOnClickListener(ftmsLambda)
        assertTrue(FtmsScanFilterHook.saveOriginalClickListenerIfNeeded(view) { null })
        val rebuilt = View.OnClickListener {}
        assertTrue(FtmsScanFilterHook.restoreOriginalClickListenerIfHooked(view) { rebuilt })
        assertFalse(FtmsScanFilterHook.isViewHookedForTesting(view))
        assertSame(rebuilt, view.listener)
        FtmsScanFilterHook.clearCachedListenersForTesting()
    }

    private interface PermCallbackFixture {
        fun denied()
        fun granted()
        fun onExtra(arg: Int)
        fun onNonVoid(): Int
        fun defaultHook() {}
    }

    @Test
    fun booheeMeasureHookGrantedPredicateChecksSignatureAndDeniedName() {
        val cls = PermCallbackFixture::class.java
        assertFalse(BooheeMeasureHook.isPermGrantedMethod(cls.getDeclaredMethod("denied"), "denied"))
        assertTrue(BooheeMeasureHook.isPermGrantedMethod(cls.getDeclaredMethod("granted"), "denied"))
        assertFalse(BooheeMeasureHook.isPermGrantedMethod(cls.getDeclaredMethod("onExtra", Int::class.javaPrimitiveType), "denied"))
        assertFalse(BooheeMeasureHook.isPermGrantedMethod(cls.getDeclaredMethod("onNonVoid"), "denied"))
        assertFalse(BooheeMeasureHook.isPermGrantedMethod(cls.getDeclaredMethod("defaultHook"), "denied"))
    }

    @Test
    fun createNativeItemClickListenerRebindsHolderWithoutHardcodedClassOrTag() {
        val adapter = MockAdapter()
        var clickedHolder: MockHolder? = null
        adapter.onClick = { clickedHolder = it }

        val ctx = ContextWrapper(null)
        val firstView = RecordingView(ctx)
        val targetHolder = MockHolder(adapter, firstView)

        val rebuilt = FtmsScanFilterHook.createNativeItemClickListener(adapter, targetHolder, ctx)
        assertNotNull(rebuilt)
        rebuilt!!.onClick(firstView)
        assertSame(targetHolder, clickedHolder)
    }

    @Test
    fun realApksMatchVerifiedProfilesViaDexScannerWhenPresentLocally() {
        val apk6132 = File(
            """C:\Users\cxxzo\.gemini\antigravity\brain\27f390a1-9824-4e9f-8130-d673986760b6\scratch\artifacts\ohealth_6.13.2.apk""",
        )
        val apk6133 = File(
            """C:\Users\cxxzo\.gemini\antigravity\brain\27f390a1-9824-4e9f-8130-d673986760b6\scratch\ohealth_6133\base.apk""",
        )
        assumeTrue("Local APKs not available in CI", apk6132.isFile && apk6133.isFile)

        val scan6132 = HostDexScanner.scanApk(apk6132.absolutePath)
        val expected6132 = HostProfiles.PROFILE_6_13_2
        assertEquals(expected6132.accountGateway, scan6132.classes["accountGateway"])
        assertEquals(expected6132.accountGatewayMethod, scan6132.methods["accountGatewayMethod"])
        assertEquals(expected6132.accountAddListenerMethod, scan6132.methods["accountAddListenerMethod"])
        assertEquals(expected6132.scaleModelKeys, scan6132.classes["scaleModelKeys"])
        assertEquals(expected6132.couiPreferenceSection, scan6132.classes["couiPreferenceSection"])
        assertEquals(expected6132.couiPreferenceEntry, scan6132.classes["couiPreferenceEntry"])
        assertEquals(expected6132.phoneSportCastNotificationHelper, scan6132.classes["phoneSportCastNotificationHelper"])
        assertEquals(expected6132.permHelper, scan6132.classes["permHelper"])
        assertEquals(expected6132.permCallbackInterface, scan6132.classes["permCallbackInterface"])
        assertEquals(expected6132.permCallbackDeniedMethod, scan6132.methods["permCallbackDeniedMethod"])
        assertEquals(expected6132.bhDeviceManager, scan6132.classes["bhDeviceManager"])
        assertEquals(expected6132.booheeScaleBinder, scan6132.classes["booheeScaleBinder"])
        assertEquals(expected6132.booheeBinderCancelBindMethod, scan6132.methods["booheeBinderCancelBindMethod"])
        assertEquals(expected6132.booheeBinderEndSearchMethod, scan6132.methods["booheeBinderEndSearchMethod"])
        assertEquals(expected6132.booheeCapability, scan6132.classes["booheeCapability"])
        assertEquals(expected6132.booheeUnclaimedImporter, scan6132.classes["booheeUnclaimedImporter"])
        assertEquals(expected6132.booheeWeightMapper, scan6132.classes["booheeWeightMapper"])
        assertEquals(expected6132.booheeUnclaimedImportCallback, scan6132.classes["booheeUnclaimedImportCallback"])
        assertEquals(expected6132.booheeDeviceConverter, scan6132.classes["booheeDeviceConverter"])
        assertEquals(expected6132.booheeMeasureErrorMethod, scan6132.methods["booheeMeasureErrorMethod"])
        assertEquals(expected6132.keepAliveCoordinator, scan6132.classes["keepAliveCoordinator"])
        assertEquals(expected6132.weightSelectedProfile, scan6132.classes["weightSelectedProfile"])
        assertEquals(expected6132.pairDeviceInfo, scan6132.classes["pairDeviceInfo"])

        val scan6133 = HostDexScanner.scanApk(apk6133.absolutePath)
        val expected6133 = HostProfiles.PROFILE_6_13_3
        assertEquals(expected6133.accountGateway, scan6133.classes["accountGateway"])
        assertEquals(expected6133.accountGatewayMethod, scan6133.methods["accountGatewayMethod"])
        assertEquals(expected6133.accountAddListenerMethod, scan6133.methods["accountAddListenerMethod"])
        assertEquals(expected6133.scaleModelKeys, scan6133.classes["scaleModelKeys"])
        assertEquals(expected6133.couiPreferenceSection, scan6133.classes["couiPreferenceSection"])
        assertEquals(expected6133.couiPreferenceEntry, scan6133.classes["couiPreferenceEntry"])
        assertEquals(expected6133.phoneSportCastNotificationHelper, scan6133.classes["phoneSportCastNotificationHelper"])
        assertEquals(expected6133.permHelper, scan6133.classes["permHelper"])
        assertEquals(expected6133.permCallbackInterface, scan6133.classes["permCallbackInterface"])
        assertEquals(expected6133.permCallbackDeniedMethod, scan6133.methods["permCallbackDeniedMethod"])
        assertEquals(expected6133.bhDeviceManager, scan6133.classes["bhDeviceManager"])
        assertEquals(expected6133.booheeScaleBinder, scan6133.classes["booheeScaleBinder"])
        assertEquals(expected6133.booheeBinderCancelBindMethod, scan6133.methods["booheeBinderCancelBindMethod"])
        assertEquals(expected6133.booheeBinderEndSearchMethod, scan6133.methods["booheeBinderEndSearchMethod"])
        assertEquals(expected6133.booheeCapability, scan6133.classes["booheeCapability"])
        assertEquals(expected6133.booheeUnclaimedImporter, scan6133.classes["booheeUnclaimedImporter"])
        assertEquals(expected6133.booheeWeightMapper, scan6133.classes["booheeWeightMapper"])
        assertEquals(expected6133.booheeUnclaimedImportCallback, scan6133.classes["booheeUnclaimedImportCallback"])
        assertEquals(expected6133.booheeDeviceConverter, scan6133.classes["booheeDeviceConverter"])
        assertEquals(expected6133.booheeMeasureErrorMethod, scan6133.methods["booheeMeasureErrorMethod"])
        assertEquals(expected6133.keepAliveCoordinator, scan6133.classes["keepAliveCoordinator"])
        assertEquals(expected6133.weightSelectedProfile, scan6133.classes["weightSelectedProfile"])
        assertEquals(expected6133.pairDeviceInfo, scan6133.classes["pairDeviceInfo"])
    }

    private class MockAdapter {
        var onClick: ((MockHolder) -> Unit)? = null
    }

    private class RecordingView(context: Context) : View(context) {
        var listener: OnClickListener? = null
        override fun setOnClickListener(l: OnClickListener?) {
            listener = l
        }
    }

    private class HolderClickListener(var holder: MockHolder, private val adapter: MockAdapter) : View.OnClickListener {
        override fun onClick(v: View?) {
            adapter.onClick?.invoke(holder)
        }
    }

    private class MockHolder(private val adapter: MockAdapter, view: View) {
        init {
            view.setOnClickListener(HolderClickListener(this, adapter))
        }
    }

    private object ShiftedHostFixture {
        object ScaleModelKeysStub {
            @JvmField val BODY_FAT_MODELS_BOOHEE = emptyArray<String>()
            @JvmField val BODY_FAT_DEVICE_MAC = "body_fat_device_mac"
            @JvmField val BODY_FAT_SCALE_VENDOR = "body_fat_scale_vendor"
        }

        interface PermCallbackStub {
            fun d0()
            fun g0()
        }

        class PermHelperStub {
            @JvmField var a: android.app.Activity? = null
            @JvmField var c: PermCallbackStub? = null
            fun g() {}
        }

        class BindAdapterStub {
            fun xSuccess(device: com.heytap.device.ui.weight.scale.BindableScaleDevice) {}
        }

        class BhManagerStub {
            @JvmField var f: BindAdapterStub? = null
        }

        class BooheeBinderStub {
            fun xBind(
                device: com.heytap.device.ui.weight.scale.BindableScaleDevice,
                onOk: Any,
                onFail: Any,
            ) {}

            fun xSearch(
                onDevice: Any,
                onTimeout: () -> Unit,
                onErr: Any,
            ) {}
        }
    }

    /**
     * Minimal valid DEX builder containing `qg.a.h(): IAccount` and the given `scaleModelKeys` class
     * so `HostDexScanner.scanApk` satisfies `CRITICAL_DEX_KEYS` while leaving non-critical keys missing.
     */
    private fun buildSyntheticCriticalDex(scaleKeysClassName: String): ByteArray {
        val scaleKeysDesc = "L${scaleKeysClassName.replace('.', '/')};"
        val strings = listOf(
            "BODY_FAT_DEVICE_MAC",
            "BODY_FAT_MODELS_BOOHEE",
            "BODY_FAT_SCALE_VENDOR",
            "Lcom/heytap/health/account/IAccount;",
            "Ljava/lang/Object;",
            "Ljava/lang/String;",
            "Lqg/a;",
            scaleKeysDesc,
            "[Ljava/lang/String;",
            "h",
        ).distinct().sorted()
        fun sIdx(s: String) = strings.indexOf(s)

        val types = listOf(
            "Lcom/heytap/health/account/IAccount;",
            "Ljava/lang/Object;",
            "Ljava/lang/String;",
            "Lqg/a;",
            scaleKeysDesc,
            "[Ljava/lang/String;",
        )
        fun tIdx(t: String) = types.indexOf(t)

        val protos = listOf(
            Triple("()Lcom/heytap/health/account/IAccount;", tIdx("Lcom/heytap/health/account/IAccount;"), emptyList<Int>()),
        )
        val fields = listOf(
            Triple(tIdx(scaleKeysDesc), tIdx("Ljava/lang/String;"), sIdx("BODY_FAT_DEVICE_MAC")),
            Triple(tIdx(scaleKeysDesc), tIdx("[Ljava/lang/String;"), sIdx("BODY_FAT_MODELS_BOOHEE")),
            Triple(tIdx(scaleKeysDesc), tIdx("Ljava/lang/String;"), sIdx("BODY_FAT_SCALE_VENDOR")),
        )
        val methods = listOf(
            Triple(tIdx("Lqg/a;"), 0, sIdx("h")),
        )

        val out = ByteArrayOutputStream()
        fun pad4() {
            while (out.size() % 4 != 0) out.write(0)
        }
        fun writeU16(v: Int) {
            out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
        }
        fun writeU32(v: Int) {
            out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF)
        }
        fun writeUleb(value: Int) {
            var v = value
            do {
                var b = v and 0x7F
                v = v ushr 7
                if (v != 0) b = b or 0x80
                out.write(b)
            } while (v != 0)
        }

        repeat(112) { out.write(0) }
        val stringIdsOff = out.size()
        repeat(strings.size * 4) { out.write(0) }
        val typeIdsOff = out.size()
        types.forEach { writeU32(sIdx(it)) }
        val protoIdsOff = out.size()
        repeat(protos.size * 12) { out.write(0) }
        val fieldIdsOff = out.size()
        fields.forEach { (cls, typ, name) -> writeU16(cls); writeU16(typ); writeU32(name) }
        val methodIdsOff = out.size()
        methods.forEach { (cls, proto, name) -> writeU16(cls); writeU16(proto); writeU32(name) }
        val classDefsOff = out.size()
        repeat(2 * 32) { out.write(0) }

        val stringDataOffs = IntArray(strings.size)
        strings.forEachIndexed { i, s ->
            stringDataOffs[i] = out.size()
            writeUleb(s.length)
            out.write(s.toByteArray(Charsets.US_ASCII))
            out.write(0)
        }
        pad4()

        // class_data for qg.a (1 static method: h() -> IAccount)
        val gwDataOff = out.size()
        writeUleb(0); writeUleb(0); writeUleb(1); writeUleb(0)
        writeUleb(0); writeUleb(0x0009); writeUleb(0)

        // class_data for scaleModelKeys (3 static fields)
        val keysDataOff = out.size()
        writeUleb(3); writeUleb(0); writeUleb(0); writeUleb(0)
        writeUleb(0); writeUleb(0x0019)
        writeUleb(1); writeUleb(0x0019)
        writeUleb(1); writeUleb(0x0019)

        val bytes = out.toByteArray()
        fun putU32(pos: Int, v: Int) {
            bytes[pos] = (v and 0xFF).toByte()
            bytes[pos + 1] = ((v ushr 8) and 0xFF).toByte()
            bytes[pos + 2] = ((v ushr 16) and 0xFF).toByte()
            bytes[pos + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        stringDataOffs.forEachIndexed { i, off -> putU32(stringIdsOff + i * 4, off) }
        protos.forEachIndexed { i, (_, ret, _) ->
            val pOff = protoIdsOff + i * 12
            putU32(pOff, 0); putU32(pOff + 4, ret); putU32(pOff + 8, 0)
        }
        val d0 = classDefsOff
        putU32(d0, tIdx("Lqg/a;")); putU32(d0 + 4, 1); putU32(d0 + 8, tIdx("Ljava/lang/Object;")); putU32(d0 + 24, gwDataOff)
        val d1 = classDefsOff + 32
        putU32(d1, tIdx(scaleKeysDesc)); putU32(d1 + 4, 1); putU32(d1 + 8, tIdx("Ljava/lang/Object;")); putU32(d1 + 24, keysDataOff)
        "dex\n035\u0000".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        putU32(32, bytes.size); putU32(36, 112); putU32(40, 0x12345678)
        putU32(56, strings.size); putU32(60, stringIdsOff)
        putU32(64, types.size); putU32(68, typeIdsOff)
        putU32(72, protos.size); putU32(76, protoIdsOff)
        putU32(80, fields.size); putU32(84, fieldIdsOff)
        putU32(88, methods.size); putU32(92, methodIdsOff)
        putU32(96, 2); putU32(100, classDefsOff)
        MessageDigest.getInstance("SHA-1").digest(bytes.copyOfRange(32, bytes.size)).copyInto(bytes, 12)
        val adler = Adler32().apply { update(bytes, 12, bytes.size - 12) }.value.toInt()
        putU32(8, adler)
        return bytes
    }

    /**
     * Minimal valid DEX builder containing one (or two duplicate) `PairDeviceInfo` classes
     * with `<init>()V` in direct_methods (matching real javac/kotlinc output) and `toString()`
     * optionally exercising `new-array` (`0x23`), `packed-switch-payload`, `sparse-switch-payload`,
     * `fill-array-data-payload`, `const-string/jumbo` (`0x1B`), and 2-/3-byte MUTF-8 decoding.
     */
    private fun buildSyntheticPairInfoDex(
        duplicate: Boolean,
        includeCtor: Boolean = true,
        includeRichBytecode: Boolean = false,
        pairInfoString: String = "PairDeviceInfo{deviceName='",
    ): ByteArray {
        val strings = listOf(
            "<init>",
            "I",
            "Ljava/lang/Object;",
            "Ljava/lang/String;",
            "Lzz/p;",
            "Lzz/q;",
            "PairDeviceInfo{deviceName='",
            pairInfoString,
            "V",
            "Z",
            "a",
            "b",
            "c",
            "equals",
            "hashCode",
            "toString",
        ).distinct().sorted()
        fun sIdx(s: String) = strings.indexOf(s)

        val types = listOf("I", "Ljava/lang/Object;", "Ljava/lang/String;", "Lzz/p;", "Lzz/q;", "V", "Z")
        fun tIdx(t: String) = types.indexOf(t)

        val protos = listOf(
            Triple("()I", tIdx("I"), emptyList()),
            Triple("()Ljava/lang/String;", tIdx("Ljava/lang/String;"), emptyList()),
            Triple("()V", tIdx("V"), emptyList()),
            Triple("(Ljava/lang/Object;)Z", tIdx("Z"), listOf(tIdx("Ljava/lang/Object;"))),
        )
        val fields = listOf(
            Triple(tIdx("Lzz/p;"), tIdx("Ljava/lang/String;"), sIdx("a")),
            Triple(tIdx("Lzz/p;"), tIdx("Ljava/lang/String;"), sIdx("b")),
            Triple(tIdx("Lzz/p;"), tIdx("I"), sIdx("c")),
            Triple(tIdx("Lzz/q;"), tIdx("Ljava/lang/String;"), sIdx("a")),
            Triple(tIdx("Lzz/q;"), tIdx("Ljava/lang/String;"), sIdx("b")),
            Triple(tIdx("Lzz/q;"), tIdx("I"), sIdx("c")),
        )
        val methods = listOf(
            Triple(tIdx("Lzz/p;"), 2, sIdx("<init>")),
            Triple(tIdx("Lzz/p;"), 3, sIdx("equals")),
            Triple(tIdx("Lzz/p;"), 0, sIdx("hashCode")),
            Triple(tIdx("Lzz/p;"), 1, sIdx("toString")),
            Triple(tIdx("Lzz/q;"), 2, sIdx("<init>")),
            Triple(tIdx("Lzz/q;"), 3, sIdx("equals")),
            Triple(tIdx("Lzz/q;"), 0, sIdx("hashCode")),
            Triple(tIdx("Lzz/q;"), 1, sIdx("toString")),
        )

        val out = ByteArrayOutputStream()
        fun pad4() {
            while (out.size() % 4 != 0) out.write(0)
        }
        fun writeU16(v: Int) {
            out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
        }
        fun writeU32(v: Int) {
            out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF)
        }
        fun writeUleb(value: Int) {
            var v = value
            do {
                var b = v and 0x7F
                v = v ushr 7
                if (v != 0) b = b or 0x80
                out.write(b)
            } while (v != 0)
        }
        fun writeMutf8(s: String) {
            for (ch in s) {
                val c = ch.code
                when {
                    c in 1..0x7F -> out.write(c)
                    c == 0 || c in 0x80..0x7FF -> {
                        out.write(0xC0 or (c shr 6))
                        out.write(0x80 or (c and 0x3F))
                    }
                    else -> {
                        out.write(0xE0 or (c shr 12))
                        out.write(0x80 or ((c shr 6) and 0x3F))
                        out.write(0x80 or (c and 0x3F))
                    }
                }
            }
        }

        // Placeholder header (112 bytes)
        repeat(112) { out.write(0) }

        val stringIdsOff = out.size()
        repeat(strings.size * 4) { out.write(0) }
        val typeIdsOff = out.size()
        types.forEach { writeU32(sIdx(it)) }
        val protoIdsOff = out.size()
        repeat(protos.size * 12) { out.write(0) }
        val fieldIdsOff = out.size()
        fields.forEach { (cls, typ, name) -> writeU16(cls); writeU16(typ); writeU32(name) }
        val methodIdsOff = out.size()
        methods.forEach { (cls, proto, name) -> writeU16(cls); writeU16(proto); writeU32(name) }
        val classCount = if (duplicate) 2 else 1
        val classDefsOff = out.size()
        repeat(classCount * 32) { out.write(0) }

        // String data
        val stringDataOffs = IntArray(strings.size)
        strings.forEachIndexed { i, s ->
            stringDataOffs[i] = out.size()
            writeUleb(s.length)
            writeMutf8(s)
            out.write(0)
        }
        pad4()

        // Type list for (Ljava/lang/Object;)Z
        val paramListOff = out.size()
        writeU32(1)
        writeU16(tIdx("Ljava/lang/Object;"))
        pad4()

        // Code item for toString()
        val insns = ArrayList<Int>()
        if (includeRichBytecode) {
            // new-array v0, v0, type@0 (format 22c, EXACTLY 2 code units)
            insns.add(0x0023); insns.add(0)
            // packed-switch-payload (sz=1 -> 1*2 + 4 = 6 units)
            insns.add(0x0100); insns.add(1); insns.add(0); insns.add(0); insns.add(0); insns.add(0)
            // sparse-switch-payload (sz=1 -> 1*4 + 2 = 6 units)
            insns.add(0x0200); insns.add(1); insns.add(0); insns.add(0); insns.add(0); insns.add(0)
            // fill-array-data-payload (elemWidth=2, sz=2 -> (4+1)/2 + 4 = 6 units)
            insns.add(0x0300); insns.add(2); insns.add(2); insns.add(0); insns.add(0x1234); insns.add(0x5678)
            // const-string/jumbo v0, pairInfoString (3 code units)
            val strId = sIdx(pairInfoString)
            insns.add(0x001B); insns.add(strId and 0xFFFF); insns.add((strId ushr 16) and 0xFFFF)
            insns.add(0x0011) // return-object v0
        } else {
            // const-string v0, pairInfoString; return-object v0
            insns.add(0x001A); insns.add(sIdx(pairInfoString)); insns.add(0x0011)
        }
        val codeOff = out.size()
        writeU16(1) // registers_size
        writeU16(1) // ins_size
        writeU16(0) // outs_size
        writeU16(0) // tries_size
        writeU32(0) // debug_info_off
        writeU32(insns.size) // insns_size
        insns.forEach(::writeU16)
        pad4()

        // Class data items
        val classDataOffs = IntArray(classCount)
        for (c in 0 until classCount) {
            classDataOffs[c] = out.size()
            writeUleb(0) // static fields
            writeUleb(3) // instance fields
            writeUleb(if (includeCtor) 1 else 0) // direct methods
            writeUleb(3) // virtual methods
            val fBase = c * 3
            writeUleb(fBase); writeUleb(1)
            writeUleb(1); writeUleb(1)
            writeUleb(1); writeUleb(1)
            val mBase = c * 4
            if (includeCtor) {
                writeUleb(mBase); writeUleb(0x10001); writeUleb(0) // <init>
            }
            writeUleb(mBase + 1); writeUleb(1); writeUleb(0) // equals
            writeUleb(1); writeUleb(1); writeUleb(0)         // hashCode
            writeUleb(1); writeUleb(1); writeUleb(codeOff)   // toString
        }

        val bytes = out.toByteArray()
        fun putU32(pos: Int, v: Int) {
            bytes[pos] = (v and 0xFF).toByte()
            bytes[pos + 1] = ((v ushr 8) and 0xFF).toByte()
            bytes[pos + 2] = ((v ushr 16) and 0xFF).toByte()
            bytes[pos + 3] = ((v ushr 24) and 0xFF).toByte()
        }

        // Fill string_ids
        stringDataOffs.forEachIndexed { i, off -> putU32(stringIdsOff + i * 4, off) }
        // Fill proto_ids
        protos.forEachIndexed { i, (_, ret, params) ->
            val pOff = protoIdsOff + i * 12
            putU32(pOff, 0)
            putU32(pOff + 4, ret)
            putU32(pOff + 8, if (params.isEmpty()) 0 else paramListOff)
        }
        // Fill class_defs
        for (c in 0 until classCount) {
            val dOff = classDefsOff + c * 32
            putU32(dOff, if (c == 0) tIdx("Lzz/p;") else tIdx("Lzz/q;"))
            putU32(dOff + 4, 1) // public
            putU32(dOff + 8, tIdx("Ljava/lang/Object;"))
            putU32(dOff + 24, classDataOffs[c])
        }
        // Header magic & fields
        "dex\n035\u0000".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        putU32(32, bytes.size)
        putU32(36, 112)
        putU32(40, 0x12345678)
        putU32(56, strings.size); putU32(60, stringIdsOff)
        putU32(64, types.size); putU32(68, typeIdsOff)
        putU32(72, protos.size); putU32(76, protoIdsOff)
        putU32(80, fields.size); putU32(84, fieldIdsOff)
        putU32(88, methods.size); putU32(92, methodIdsOff)
        putU32(96, classCount); putU32(100, classDefsOff)
        val sha = MessageDigest.getInstance("SHA-1").digest(bytes.copyOfRange(32, bytes.size))
        sha.copyInto(bytes, 12)
        val adler = Adler32().apply { update(bytes, 12, bytes.size - 12) }.value.toInt()
        putU32(8, adler)
        return bytes
    }
}
