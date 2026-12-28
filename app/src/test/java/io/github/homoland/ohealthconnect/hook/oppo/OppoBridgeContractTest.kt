package io.github.homoland.ohealthconnect.hook.oppo

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.boohee.scale_sdk.BHScaleManager
import com.boohee.scale_sdk.data.BHScaleModel
import com.boohee.scale_sdk.device.BHDeviceModel
import com.boohee.scale_sdk.device.BHScaleType
import com.boohee.scale_sdk.user.BHUserGender
import com.heytap.device.ui.weight.scale.BindableScaleDevice
import com.heytap.device.ui.weight.scale.boohee.g0
import com.heytap.device.ui.weight.scale.boohee.z
import com.heytap.health.devicemanager.processor.bean.UserDeviceInfo
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.device.DeviceRegistry
import io.github.homoland.ohealthconnect.device.EightElectrodeImpedance
import io.github.homoland.ohealthconnect.device.EightElectrodeMetrics
import io.github.homoland.ohealthconnect.device.HistoryDeviceDriver
import io.github.homoland.ohealthconnect.device.MeasurementRecord
import io.github.homoland.ohealthconnect.device.SegmentMetrics
import io.github.homoland.ohealthconnect.device.xiaomi.AuthSource
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthconnect.store.BridgeBindingStore
import io.github.homoland.ohealthconnect.xiaomi.MiHomeBridgeClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

/** Fixtures reflect the inspected 6.13.4 / 6.13.3 signatures; this does not execute the proprietary algorithm. */
class OppoBridgeContractTest {
    class Manager {
        var manager: BHScaleManager? = null
        var initializedWith: Manager? = null
        var allowInit = true

        companion object {
            @JvmStatic fun e(m: Manager): Boolean {
                m.initializedWith = m
                if (m.allowInit && m.manager == null) m.manager = BHScaleManager()
                return m.allowInit
            }

            @JvmStatic fun n(tag: String?) {
                lastRefreshedTag = tag
            }

            var lastRefreshedTag: String? = null
        }
    }

    private val loader = javaClass.classLoader!!
    private val factory = OppoObjectFactory(loader)
    private val body = OppoBodyComposition(loader, factory)
    private val context = ContextWrapper(null)
    private val mac = "AA:BB:CC:DD:EE:FF"
    private val record = MeasurementRecord(1000, 61.05, 551)

    @Before fun reset() {
        qg.a.h().ssoid = "fixture-account-A"
        z.skip = true
        g0.received = null
    }

    @After fun cleanup() {
        qg.a.h().ssoid = "fixture-account-A"
    }

    @Test fun targetVersionMatches6134() {
        assertEquals("6.13.4_39b2b02_261224", BridgeConstants.TARGET_VERSION)
        assertEquals(
            listOf(
                "6.13.4_39b2b02_261224",
                "6.13.3_cca23a1_261221",
                "6.13.2_002f743_261208",
            ),
            BridgeConstants.VERIFIED_VERSIONS,
        )
    }

    @Test fun firstUseInitializesWithContextAndRefreshesNullUserTag() {
        Manager.lastRefreshedTag = "unset"
        val manager = Manager(); body.prepare(manager, null)
        assertSame(manager, manager.initializedWith); assertNull(Manager.lastRefreshedTag)
        val initialProfile = body.currentUserProfile(manager)
        assertFalse(initialProfile.male)
        assertEquals(165.0, initialProfile.heightCm, 0.001)
        manager.manager!!.builder.userModel.sex = BHUserGender.BHUserGenderMale
        manager.manager!!.builder.userModel.userHeight = 178.5f
        val updatedProfile = body.currentUserProfile(manager)
        assertTrue(updatedProfile.male)
        assertEquals(178.5, updatedProfile.heightCm, 0.001)
    }

    @Test fun initializationFailureStopsBeforeProfileRefresh() {
        Manager.lastRefreshedTag = "unset"
        val manager = Manager(); manager.allowInit = false
        try { body.prepare(manager, null); fail("Expected failure") } catch (_: IllegalStateException) { }
        assertEquals("unset", Manager.lastRefreshedTag)
    }

    @Test fun calculationCannotWriteToBooheeTransport() {
        val manager = Manager(); body.prepare(manager, null)
        val model = body.buildScaleModel(manager, mac, record) as BHScaleModel
        assertEquals(61.05f, model.weight, 0.001f); assertEquals(551f, model.bodyResistance, 0f)
        assertEquals(1000L, model.second); assertTrue(model.isLockData); assertFalse(model.isHistory)
        assertFalse(model.deviceModel.isConnectScale); assertEquals(0, manager.manager!!.transportWrites)
        val bindable = factory.createBindable(mac) as BindableScaleDevice
        assertTrue(bindable.isConnectScale); assertFalse((bindable.rawRef as BHDeviceModel).isConnectScale)
    }

    @Test fun algorithmFailureIsReportedInsteadOfSilentRawResult() {
        val manager = Manager(); body.prepare(manager, null); manager.manager!!.failCalculation = true
        try { body.buildScaleModel(manager, mac, record); fail("Expected failure") }
        catch (error: IllegalStateException) { assertEquals("algorithm failed", error.message) }
    }

    @Test fun overlayDoesNotNeedExistingDeviceTemplate() {
        val item = factory.createWeightDevice(mac, true) as hq.a
        assertEquals(mac, item.id); assertEquals(mac, item.mac); assertEquals(100, item.deviceType)
        assertTrue(item.connectScale); assertTrue(item.m)
    }

    class MethodFieldCollisionFixture {
        @JvmField var u: String? = "AA:BB:CC:DD:EE:FF"
        fun u() {}
    }

    @Test fun readFieldStringReadsFieldWithoutInvokingVoidMethodCollision() {
        val fixture = MethodFieldCollisionFixture()
        assertEquals("AA:BB:CC:DD:EE:FF", OppoReflect.read(fixture, "u"))
        assertEquals("AA:BB:CC:DD:EE:FF", OppoReflect.readFieldString(fixture, "u"))
    }

    @Test fun historyUsesNativeUnclaimedImporterAndHistoryFlag() {
        val manager = Manager(); body.prepare(manager, null); body.importHistory(manager, mac, record)
        val model = g0.received!!
        assertTrue(model.isHistory); assertEquals(551f, model.bodyResistance, 0f)
        assertEquals(0, manager.manager!!.transportWrites)
    }

    @Test fun staleTicketIsInvalidAfterAccountSwitch() {
        qg.a.h().ssoid = "fixture-account-A"
        val ticket = OppoAfuRuntime.Ticket(OppoAccount.key(loader))
        assertTrue(ticket.valid(loader))
        qg.a.h().ssoid = "fixture-account-B"
        assertFalse(ticket.valid(loader)); assertFalse(ticket.active)
    }

    @Test fun scanErrorCallbackReceivesTheOriginalThrowable() {
        val expected = IllegalStateException("Bluetooth disabled")
        var received: Throwable? = null
        val callback: (Throwable) -> Unit = { received = it }
        OppoReflect.call(callback, "invoke", expected)
        assertSame(expected, received)
    }

    @Test fun ticketCancellationRunsScanCleanupAndRejectsLateCallbacks() {
        val ticket = OppoAfuRuntime.Ticket(OppoAccount.key(loader)); var cancelled = 0
        ticket.cancelScan = { cancelled++ }; ticket.cancel(); ticket.cancel()
        assertEquals(1, cancelled); assertFalse(ticket.valid(loader))
    }

    @Test fun xiaomiRoutingRetainsModelAndHeartRateWithoutBooheeTransportWrites() {
        val manager = Manager(); body.prepare(manager, null)
        val device = XiaomiModels.S400
        val bindable = factory.createBindable(mac, device) as BindableScaleDevice
        assertEquals(device, bindable.model)
        val scale = body.buildScaleModel(manager, mac, record.copy(heartRateBpm = 80), deviceModel = device) as BHScaleModel
        assertEquals(80, scale.heartRate)
        assertEquals(0, manager.manager!!.transportWrites)
        val weightOnly = body.buildScaleModel(manager, mac, MeasurementRecord(1001, 62.0, null), deviceModel = device) as BHScaleModel
        assertEquals(0, weightOnly.heartRate)
        assertEquals(0f, weightOnly.bodyResistance, 0f)
    }

    @Test fun s800PrecomputedEightElectrodeMapsMetricsAndSegmentsWithoutTransportWrites() {
        val manager = Manager(); body.prepare(manager, null)
        val eight = EightElectrodeMetrics(
            bmi = 20.8,
            bodyFatPercent = 16.5,
            fatMassKg = 10.4,
            muscleMassKg = 49.8,
            muscleRate = 78.9,
            skeletalMuscleMassKg = 28.6,
            smi = 7.2,
            waterPercent = 61.8,
            waterMassKg = 39.0,
            proteinPercent = 16.3,
            boneMassKg = 2.9,
            boneRate = 4.6,
            visceralFat = 4.0,
            bmr = 1508,
            metabolicAge = 35,
            bodyScore = 79.0,
            waistHipRatio = 0.8,
            fatFreeMassKg = 52.7,
            bodyType = 4,
            leftArm = SegmentMetrics(2.6, 80.0, 1.1, 181.3),
            rightArm = SegmentMetrics(2.7, 83.1, 1.1, 181.3),
            trunk = SegmentMetrics(23.6, 91.1, 8.8, 206.3),
            leftLeg = SegmentMetrics(8.7, 96.3, 2.7, 155.3),
            rightLeg = SegmentMetrics(8.7, 96.3, 2.7, 155.3),
        )
        val s800Record = MeasurementRecord(1700000000L, 63.15, null, heartRateBpm = 76, eightElectrode = eight)
        val scale = body.buildScaleModel(manager, mac, s800Record, deviceModel = XiaomiModels.S800) as BHScaleModel
        assertEquals(0, manager.manager!!.transportWrites)
        assertEquals(BHScaleType.BHScaleType_eight_bodyFat, scale.deviceModel.deviceType)
        assertFalse(scale.deviceModel.isConnectScale)
        assertEquals("eight_electrode", scale.weight_source)
        assertEquals(16.5f, scale.bodyfat, 0.01f)
        assertEquals(28.6, scale.skeletal_muscle_mass, 0.01)
        assertEquals(76, scale.heartRate)
        assertEquals(7.2, scale.ext_info.smi!!, 0.01)
        assertEquals(2.6, scale.ext_info.left_arm_muscle_mass!!, 0.01)
        assertEquals(1.1, scale.ext_info.left_arm_bodyfat_mass!!, 0.01)
        assertEquals(23.6, scale.ext_info.trunk_muscle_mass!!, 0.01)
        assertEquals(8.7, scale.ext_info.right_leg_muscle_mass!!, 0.01)
    }

    @Test fun rawTenImpedanceEightElectrodePopulatesElectrodeData() {
        val manager = Manager(); body.prepare(manager, null)
        val imp = EightElectrodeImpedance(610.0, 320.0, 315.0, 290.0, 285.0, 510.0, 270.0, 265.0, 240.0, 235.0)
        val rawRecord = MeasurementRecord(1700000100L, 65.0, null, eightImpedance = imp)
        val scale = body.buildScaleModel(manager, mac, rawRecord, deviceModel = XiaomiModels.S800) as BHScaleModel
        assertNotNull(scale.electrodeData)
        assertEquals(610.0, scale.electrodeData.impedanceBody20k, 0.01)
        assertEquals(235.0, scale.electrodeData.impedanceFootR100k, 0.01)
        assertEquals(BHScaleType.BHScaleType_eight_bodyFat, scale.deviceModel.deviceType)
    }

    @Test fun ms3001UsesEightElectrodeTypeAndWeightDevice() {
        assertTrue(XiaomiModels.isEightElectrode(XiaomiModels.MS3001))
        val bh = factory.createBhDevice(mac, XiaomiModels.MS3001) as BHDeviceModel
        assertEquals(BHScaleType.BHScaleType_eight_bodyFat, bh.deviceType)
        assertFalse(bh.isConnectScale)
        val item = factory.createWeightDevice(mac, false, XiaomiModels.MS3001) as hq.a
        assertEquals(XiaomiModels.MS3001, item.model)
        assertEquals("小米", item.manufacturer)
        assertFalse(item.m)
    }

    private fun memoryPrefsContext(): Context {
        val values = mutableMapOf<String, Set<String>>()
        lateinit var prefs: SharedPreferences
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
            when (method.name) {
                "putStringSet" -> {
                    @Suppress("UNCHECKED_CAST")
                    values[args!![0] as String] = (args[1] as Set<String>).toSet()
                    editor
                }
                "apply" -> null
                "commit" -> true
                else -> editor
            }
        } as SharedPreferences.Editor
        prefs = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getStringSet" -> values[args!![0]] ?: args[1]
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
        return object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int) = prefs
        }
    }

    @Test fun userDeviceInfoFactoryPopulatesDeviceTabContractFields() {
        val info = factory.createUserDeviceInfo(mac, XiaomiModels.MS3001) as UserDeviceInfo
        assertEquals(100, info.deviceType)
        assertEquals(XiaomiModels.MS3001, info.model)
        assertEquals(mac, info.mac)
        assertEquals(mac, info.deviceUniqueId)
        assertEquals(XiaomiModels.names[XiaomiModels.MS3001], info.deviceName)
        assertEquals(XiaomiModels.names[XiaomiModels.MS3001], info.deviceMarketName)
        assertEquals(XiaomiModels.names[XiaomiModels.MS3001], info.name)
        assertEquals("小米", info.manufacturer)
    }

    @Test fun deviceTabOverlayInjectsBoundScalesDeduplicatesAndSyncsCloud() {
        val memContext = memoryPrefsContext()
        val account = "account-tab"
        BridgeBindingStore.add(memContext, account, mac, XiaomiModels.MS3001)

        // 1. Empty original list -> injects bound MS3001
        val injectedEmpty = BooheeDeviceOverlayHook.overlayUserDevices(loader, memContext, account, emptyList<Any>())
        assertEquals(1, injectedEmpty.size)
        val injected = injectedEmpty[0] as UserDeviceInfo
        assertEquals(XiaomiModels.MS3001, injected.model)
        assertEquals(mac, injected.mac)
        assertEquals(100, injected.deviceType)

        // 2. Preserves non-scale device alongside injected scale
        val watch = UserDeviceInfo().apply {
            deviceType = 1
            model = "OWW251"
            mac = "11:22:33:44:55:66"
            deviceUniqueId = "11:22:33:44:55:66"
            deviceName = "OPPO Watch"
        }
        val withWatch = BooheeDeviceOverlayHook.overlayUserDevices(loader, memContext, account, listOf(watch))
        assertEquals(2, withWatch.size)
        assertSame(watch, withWatch[0])
        assertEquals(XiaomiModels.MS3001, (withWatch[1] as UserDeviceInfo).model)

        // 3. Deduplicates when original already contains matching lowercase mac or deviceUniqueId
        val existingByUid = UserDeviceInfo().apply {
            deviceType = 100
            model = XiaomiModels.MS3001
            deviceUniqueId = this@OppoBridgeContractTest.mac.lowercase()
        }
        val deduped = BooheeDeviceOverlayHook.overlayUserDevices(loader, memContext, account, listOf(watch, existingByUid))
        assertEquals(2, deduped.size)

        // 4. Syncs cloud-returned bridged UserDeviceInfo into BridgeBindingStore
        val s400Mac = "12:34:56:78:9A:BC"
        val cloudBridged = UserDeviceInfo().apply {
            deviceType = 100
            model = XiaomiModels.S400
            mac = s400Mac.lowercase()
            deviceUniqueId = s400Mac.lowercase()
        }
        val synced = BooheeDeviceOverlayHook.overlayUserDevices(loader, memContext, account, listOf(cloudBridged))
        assertEquals(2, synced.size)
        assertEquals(XiaomiModels.S400, BridgeBindingStore.model(memContext, account, s400Mac))
    }

    @Test fun claimHookPreservesBridgedAndEightElectrodeRecordsOnly() {
        assertTrue(BooheeClaimHook.shouldPreservePrecomputedClaim(isBoundDevice = true, bodyCompositionDetail = null))
        assertTrue(
            BooheeClaimHook.shouldPreservePrecomputedClaim(
                isBoundDevice = false,
                bodyCompositionDetail = """{"recalcRaw":{"deviceModel":{"productModel":"${XiaomiModels.MS3001}"}}}""",
            ),
        )
        assertTrue(
            BooheeClaimHook.shouldPreservePrecomputedClaim(
                isBoundDevice = false,
                bodyCompositionDetail = """{"recalcRaw":{"deviceModel":{"productModel":"${XiaomiModels.S800}"}}}""",
            ),
        )
        assertTrue(
            BooheeClaimHook.shouldPreservePrecomputedClaim(
                isBoundDevice = false,
                bodyCompositionDetail = """{"weight_source":"eight_electrode"}""",
            ),
        )
        assertFalse(
            BooheeClaimHook.shouldPreservePrecomputedClaim(
                isBoundDevice = false,
                bodyCompositionDetail = """{"recalcRaw":{"deviceModel":{"productModel":"CF597"}},"weight_source":"boohee"}""",
            ),
        )
        assertFalse(BooheeClaimHook.shouldPreservePrecomputedClaim(isBoundDevice = false, bodyCompositionDetail = ""))
    }

    @Test fun providerUnavailableErrorClassifierDetectsBlockedProvider() {
        assertTrue(MiHomeBridgeClient.isProviderUnavailableError(IllegalArgumentException("Unknown authority io.github.homoland.ohealthconnect.mihome")))
        assertTrue(MiHomeBridgeClient.isProviderUnavailableError(IllegalStateException("请安装并启用桥接模块")))
        assertFalse(MiHomeBridgeClient.isProviderUnavailableError(IllegalStateException("normal timeout")))
    }

    @Test fun allSupportedXiaomiModelsHaveDisplayNamesIconsAndExpectedSources() {
        assertEquals(7, XiaomiModels.specs.size)
        for (spec in XiaomiModels.specs) {
            assertTrue(spec.displayName.isNotBlank())
            assertTrue(spec.subtitle.contains("，"))
            assertFalse(spec.subtitle.contains("·"))
            assertTrue(spec.subtitle.length <= 24)
            assertFalse(spec.subtitle.contains("解密算法一致"))
            assertFalse(spec.subtitle.contains("上秤自启"))
            assertTrue(spec.iconUrl?.startsWith("https://cdn.cnbj1.fds.api.mi-img.com/iotweb-product-center/") == true)
            assertFalse(spec.iconUrl!!.contains("?"))
            assertTrue(
                "Expected ${spec.model} to implement HistoryDeviceDriver for foreground auto-measure",
                DeviceRegistry.byModel(spec.model) is HistoryDeviceDriver,
            )
        }
        val ms3001 = XiaomiModels.spec(XiaomiModels.MS3001)!!
        assertNotNull(ms3001.bigIconUrl)
        assertTrue(ms3001.bigIconUrl!!.startsWith("https://cdn.cnbj1.fds.api.mi-img.com/"))
        assertFalse(ms3001.bigIconUrl!!.contains("?"))
        assertNotEquals(ms3001.iconUrl, ms3001.bigIconUrl)
        assertTrue(XiaomiModels.supportsSource(XiaomiModels.S400, AuthSource.MI_FITNESS))
        assertTrue(XiaomiModels.supportsSource(XiaomiModels.S400, AuthSource.MI_HOME))
        assertTrue(XiaomiModels.supportsSource(XiaomiModels.S800, AuthSource.MI_HOME))
        assertTrue(XiaomiModels.supportsSource(XiaomiModels.S800, AuthSource.MI_FITNESS))
        assertTrue(XiaomiModels.supportsSource(XiaomiModels.MS3001, AuthSource.MI_FITNESS))
        assertTrue(XiaomiModels.supportsSource(XiaomiModels.MS3001, AuthSource.MI_HOME))
    }

    @Test fun scaleDisplayHookResolvesBridgedNamesAndPreservesCustomNames() {
        assertEquals(
            XiaomiModels.names[XiaomiModels.MS3001],
            ScaleDisplayHook.resolveDisplayName(null, mac, null) { XiaomiModels.MS3001 },
        )
        assertEquals(
            XiaomiModels.names[XiaomiModels.S800],
            ScaleDisplayHook.resolveDisplayName("薄荷健康体脂秤", "11:22:33:44:55:66", null) { XiaomiModels.S800 },
        )
        assertEquals(
            XiaomiModels.names[XiaomiModels.S400],
            ScaleDisplayHook.resolveDisplayName(XiaomiModels.S400, mac, null) { null },
        )
        assertEquals(
            XiaomiModels.names[XiaomiModels.MS3001],
            ScaleDisplayHook.resolveDisplayName(
                "",
                null,
                """{"recalcRaw":{"deviceModel":{"productModel":"${XiaomiModels.MS3001}"}}}""",
            ) { null },
        )
        assertNull(
            ScaleDisplayHook.resolveDisplayName("客厅定制体脂秤", mac, null) { XiaomiModels.MS3001 },
        )
        assertEquals(
            XiaomiModels.names[XiaomiModels.MS3001],
            (factory.createBhDevice(mac, XiaomiModels.MS3001) as BHDeviceModel).deviceName,
        )
    }

    @Test fun autoMeasureLauncherRespectsForegroundAndCooldownGuards() {
        assertTrue(AutoMeasureLauncher.shouldAutoLaunch(true, false, false, 50_000L, 0L, 0L))
        assertFalse(AutoMeasureLauncher.shouldAutoLaunch(false, false, false, 50_000L, 0L, 0L))
        assertFalse(AutoMeasureLauncher.shouldAutoLaunch(true, true, false, 50_000L, 0L, 0L))
        assertFalse(AutoMeasureLauncher.shouldAutoLaunch(true, false, true, 50_000L, 0L, 0L))
        // 10_000L auto-launch cooldown
        assertFalse(AutoMeasureLauncher.shouldAutoLaunch(true, false, false, 50_000L, 40_001L, 0L))
        assertTrue(AutoMeasureLauncher.shouldAutoLaunch(true, false, false, 50_000L, 40_000L, 0L))
        // 5_000L measure-closed cooldown
        assertFalse(AutoMeasureLauncher.shouldAutoLaunch(true, false, false, 50_000L, 0L, 45_001L))
        assertTrue(AutoMeasureLauncher.shouldAutoLaunch(true, false, false, 50_000L, 0L, 45_000L))
    }

    @Test fun s400ProModelOrderAndZeroWeightNewUserProfileWork() {
        assertEquals(
            XiaomiModels.S400_PRO,
            ScaleDisplayHook.extractModelFromDetail("""{"deviceModel":"XIAOMI-S400-PRO","weight":"62.5"}"""),
        )
        assertEquals(
            XiaomiModels.S400,
            ScaleDisplayHook.extractModelFromDetail("""{"deviceModel":"XIAOMI-S400","weight":"62.5"}"""),
        )

        val manager = Manager(); body.prepare(manager, null)
        val userModel = manager.manager!!.builder.userModel
        userModel.age = 0
        userModel.weight = 0f
        userModel.userHeight = 0f
        assertFalse(body.hasHydratedUserProfile(manager))
        val coldProfile = body.currentUserProfile(manager)
        assertEquals(28, coldProfile.age)
        assertEquals(65.0, coldProfile.targetKg, 0.001)
        assertEquals(170.0, coldProfile.heightCm, 0.001)

        userModel.age = 29
        userModel.userHeight = 172.0f
        assertTrue(body.hasHydratedUserProfile(manager))
        val profile = body.currentUserProfile(manager)
        assertEquals(29, profile.age)
        assertEquals(65.0, profile.targetKg, 0.001)
        assertEquals(172.0, profile.heightCm, 0.001)
    }

    @Test fun replaceGenericBooheeTextReplacesWelcomePromptAndIsIdempotent() {
        val ms3001Welcome = ScaleDisplayHook.replaceGenericBooheeText(
            text = "欢迎使用薄荷健康体脂秤",
            actualDisplayName = "小米八电极体脂秤",
        )
        assertEquals("欢迎使用小米八电极体脂秤", ms3001Welcome)
        assertNull(ScaleDisplayHook.replaceGenericBooheeText(ms3001Welcome, "小米八电极体脂秤"))

        assertEquals(
            "歡迎使用米家八电极体脂秤 S800",
            ScaleDisplayHook.replaceGenericBooheeText("歡迎使用薄荷健康體脂磅", "米家八电极体脂秤 S800"),
        )

        val b1Welcome = ScaleDisplayHook.replaceGenericBooheeText(
            text = "欢迎使用薄荷健康体脂秤",
            actualDisplayName = "薄荷健康 B1 智能体脂秤",
        )
        assertEquals("欢迎使用薄荷健康 B1 智能体脂秤", b1Welcome)
        assertNull(ScaleDisplayHook.replaceGenericBooheeText(b1Welcome, "薄荷健康 B1 智能体脂秤"))

        assertNull(ScaleDisplayHook.replaceGenericBooheeText("设置完成", "小米八电极体脂秤"))
        assertNull(ScaleDisplayHook.replaceGenericBooheeText("欢迎使用薄荷健康体脂秤", "薄荷健康体脂秤"))

        assertEquals(
            "欢迎使用小米八电极体脂秤",
            ScaleDisplayHook.replaceGenericBooheeText(
                text = "欢迎使用小米体脂秤 S400",
                actualDisplayName = "小米八电极体脂秤",
                extraTokens = listOf("小米体脂秤 S400"),
            ),
        )
        assertEquals(
            "欢迎使用米家体脂秤 S400 Pro",
            ScaleDisplayHook.replaceGenericBooheeText(
                text = "欢迎使用米家体脂秤 S400",
                actualDisplayName = "米家体脂秤 S400 Pro",
                extraTokens = listOf("米家体脂秤 S400 Pro", "米家体脂秤 S400"),
            ),
        )
        assertEquals(
            "欢迎使用米家体脂秤 S400",
            ScaleDisplayHook.replaceGenericBooheeText(
                text = "欢迎使用米家体脂秤 S400 Pro",
                actualDisplayName = "米家体脂秤 S400",
                extraTokens = listOf("米家体脂秤 S400 Pro"),
            ),
        )
        assertNull(
            ScaleDisplayHook.replaceGenericBooheeText(
                text = "米家体脂秤 S400 Pro 已连接",
                actualDisplayName = "米家体脂秤 S400 Pro",
                extraTokens = listOf("米家体脂秤 S400"),
            ),
        )
    }

    @Test fun booheeDeviceOverlayHook_unbindTombstoneIsAccountScopedExpiresAndClearsOnRebind() {
        val t0 = 1_000_000L
        val accA = "acc-a"
        val accB = "acc-b"
        BooheeDeviceOverlayHook.markUnbound(accA, "AA:BB:CC:DD:EE:01", t0)
        assertTrue(BooheeDeviceOverlayHook.isRecentlyUnbound(accA, "aa:bb:cc:dd:ee:01", t0 + 59_999L))
        assertFalse(BooheeDeviceOverlayHook.isRecentlyUnbound(accB, "aa:bb:cc:dd:ee:01", t0 + 59_999L))
        assertFalse(BooheeDeviceOverlayHook.isRecentlyUnbound(accA, "aa:bb:cc:dd:ee:01", t0 + 60_000L))

        BooheeDeviceOverlayHook.markUnbound(accA, "AA:BB:CC:DD:EE:02", t0)
        assertTrue(BooheeDeviceOverlayHook.isRecentlyUnbound(accA, "aa:bb:cc:dd:ee:02", t0 + 1_000L))
        BooheeDeviceOverlayHook.clearUnbound(accA, "AA:BB:CC:DD:EE:02")
        assertFalse(BooheeDeviceOverlayHook.isRecentlyUnbound(accA, "aa:bb:cc:dd:ee:02", t0 + 1_000L))
    }

    @Test fun scaleDisplayAndClaimAndAutoMeasureHelpersHandleEdgeCases() {
        assertTrue(ScaleDisplayHook.needsDisplayNameReplacement("Boohee Health Smart Bodyfat Scale"))
        assertEquals(
            "Welcome to 小米体脂秤 S400",
            ScaleDisplayHook.replaceGenericBooheeText(
                text = "Welcome to Boohee Health Smart Bodyfat Scale",
                actualDisplayName = "小米体脂秤 S400",
            ),
        )
        assertTrue(ScaleDisplayHook.isStaleNativeIconTarget("url#120", 2L, 1L))
        assertTrue(ScaleDisplayHook.isStaleNativeIconTarget(null, 2L, 1L))
        assertFalse(ScaleDisplayHook.isStaleNativeIconTarget(null, 2L, 2L))

        assertEquals("20.00", BooheeClaimHook.recomputeClaimBmi("60000", "1732"))
        assertNull(BooheeClaimHook.recomputeClaimBmi("0", "1750"))
        assertNull(BooheeClaimHook.recomputeClaimBmi("60000", "0"))

        assertTrue(AutoMeasureLauncher.hasBridgedScaleIntentExtras(mac, XiaomiModels.MS3001, "boohee"))
        assertTrue(AutoMeasureLauncher.hasBridgedScaleIntentExtras(mac, null, null))
        assertFalse(AutoMeasureLauncher.hasBridgedScaleIntentExtras(null, null, "lifesense"))

        // #65 #1: g0.k ms->sec normalization
        assertEquals(1_700_000_000L, BooheeClaimHook.normalizeEpochSeconds(1_700_000_000_000L))
        assertEquals(1_700_000_000L, BooheeClaimHook.normalizeEpochSeconds(1_700_000_000L))

        // #65 #4: native bound/clicked model must not fall back to Xiaomi intentModel
        val nativeResolved = ScaleDisplayHook.resolveBindScaleModel("3102", null, XiaomiModels.MS3001)
        assertEquals("3102", nativeResolved)
        assertNull(ScaleDisplayHook.displayNameForModel(nativeResolved))
        val clickedNative = ScaleDisplayHook.resolveBindScaleModel(null, "3501", XiaomiModels.MS3001)
        assertEquals("3501", clickedNative)
        assertNull(ScaleDisplayHook.displayNameForModel(clickedNative))
        assertEquals(
            XiaomiModels.MS3001,
            ScaleDisplayHook.resolveBindScaleModel(null, null, XiaomiModels.MS3001),
        )

        // #65 #2: resetMeasureViewModelForRecreate clears stale LiveData/Disposables/flags
        class FakeLiveData(var current: Any? = "stale") {
            fun setValue(v: Any?) {
                current = v
            }
        }
        class FakeDisposable(var disposed: Boolean = false) {
            fun dispose() {
                disposed = true
            }
        }
        val fakeO = FakeDisposable()
        val fakeN = FakeDisposable()
        val fakeVm = object {
            @JvmField var l: Any? = FakeLiveData("locked-weight")
            @JvmField var m: Any? = FakeLiveData("error")
            @JvmField var o: Any? = fakeO
            @JvmField var n: Any? = fakeN
            @JvmField var q: Boolean = true
            @JvmField var r: Boolean = true
            @JvmField var s: Boolean = true
            @JvmField var w: Any? = "old-scale-model"
            @JvmField var x: Double = 65.5
            @JvmField var z: Any? = "old-body-fat"
        }
        AutoMeasureLauncher.resetMeasureViewModelForRecreate(fakeVm)
        assertNull((fakeVm.l as FakeLiveData).current)
        assertNull((fakeVm.m as FakeLiveData).current)
        assertTrue(fakeO.disposed)
        assertTrue(fakeN.disposed)
        assertNull(fakeVm.o)
        assertNull(fakeVm.n)
        assertFalse(fakeVm.q)
        assertFalse(fakeVm.r)
        assertFalse(fakeVm.s)
        assertNull(fakeVm.w)
        assertEquals(0.0, fakeVm.x, 0.0001)
        assertNull(fakeVm.z)
    }
}
