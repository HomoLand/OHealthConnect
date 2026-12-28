package io.github.homoland.ohealthconnect.hook.oppo

import org.json.JSONArray
import org.json.JSONObject

internal enum class HostResolutionSource {
    VERIFIED_PROFILE,
    DYNAMIC_CACHED,
    DYNAMIC_DEX_SCAN,
    FALLBACK_DEFAULT,
}

/**
 * Version-scoped mapping of obfuscated host classes and methods.
 * Un-obfuscated / R8-kept symbols remain constants on [OppoHostContract].
 */
internal data class HostContractSnapshot(
    val profileId: String,
    val resolutionSource: HostResolutionSource,
    val matchedSymbols: Set<String> = emptySet(),
    val missingSymbols: Set<String> = emptySet(),
    // Dynamic class names (defaulting to verified 6.13.4 / 6.13.3 values)
    val bhDeviceManager: String = "com.heytap.device.ui.weight.scale.boohee.h",
    val booheeScaleBinder: String = "com.heytap.device.ui.weight.scale.boohee.y",
    val booheeCapability: String = "com.heytap.device.ui.weight.scale.boohee.z",
    val booheeUnclaimedImporter: String = "com.heytap.device.ui.weight.scale.boohee.g0",
    val booheeWeightMapper: String = "com.heytap.device.ui.weight.scale.boohee.i0",
    val booheeUnclaimedImportCallback: String = "com.heytap.device.ui.weight.scale.boohee.f0",
    val booheeDeviceConverter: String = "com.heytap.device.ui.weight.scale.boohee.k",
    val keepAliveCoordinator: String = "com.heytap.device.ui.weight.scale.w",
    val scaleModelKeys: String = "gq.a",
    val weightDeviceInfo: String = "hq.a",
    val bindCallbackAdapter: String = "n11.c",
    val accountGateway: String = "qg.a",
    val loginListener: String = "je.b",
    val couiPreferenceSection: String = "com.heytap.sporthealth.blib.compose.composable.l",
    val couiPreferenceEntry: String = "com.heytap.sporthealth.blib.compose.composable.i",
    val permHelper: String = "com.heytap.health.devicemanager.util.g",
    val permCallbackInterface: String = "com.heytap.health.devicemanager.util.f",
    val weightSelectedProfile: String = "com.heytap.device.ui.weight.utils.i0",
    val pairDeviceInfo: String = "bk0.e",
    val mixBluetoothScanner: String = "com.heytap.health.devicemanager.bluetooth.l",
    val bleScanCallback: String = "com.heytap.health.devicemanager.bluetooth.d",
    val treadmillManager: String = "com.heytap.sports.move.treadmill.manager.k",
    val phoneSportCastNotificationHelper: String = "com.heytap.sports.cast.phone.p0",
    val treadmillExtData: String = "pr.d",
    val runDataManager: String = "com.heytap.sports.move.treadmill.manager.d",
    val bleClient: String = "vi.b",
    val bleGattChannel: String = "vi.d",
    val bleActionCallback: String = "wi.a",
    val bleActionResult: String = "wi.b",
    val bleNotifyListener: String = "wi.d",
    // Dynamic method names (defaulting to verified 6.13.4 / 6.13.3 values)
    val accountGatewayMethod: String = "h",
    val accountAddListenerMethod: String = "f",
    val booheeBinderBindMethod: String = "d",
    val booheeBinderSearchMethod: String = "c",
    val booheeBinderCancelBindMethod: String = "a",
    val booheeBinderEndSearchMethod: String = "b",
    val bindCallbackSuccessMethod: String = "G0",
    val booheeMeasureErrorMethod: String = "u",
    val permCallbackDeniedMethod: String = "C0",
    val weightScaleClaimMethod: String = "u0",
    val basicStateVmDataMethod: String = "y",
    val captureQrHandleMethod: String = "d2",
    val runDataDetailMethod: String = "a",
    val runDataOneTimeSportMethod: String = "b",
    val bleActionCallbackMethod: String = "b",
)

internal object HostProfiles {
    const val CACHE_SCHEMA_VERSION = 2

    val PROFILE_6_13_4 = HostContractSnapshot(
        profileId = "6.13.4_39b2b02_261224",
        resolutionSource = HostResolutionSource.VERIFIED_PROFILE,
    )

    val PROFILE_6_13_3 = HostContractSnapshot(
        profileId = "6.13.3_cca23a1_261221",
        resolutionSource = HostResolutionSource.VERIFIED_PROFILE,
    )

    val PROFILE_6_13_2 = HostContractSnapshot(
        profileId = "6.13.2_002f743_261208",
        resolutionSource = HostResolutionSource.VERIFIED_PROFILE,
        bhDeviceManager = "com.heytap.device.ui.weight.scale.boohee.h",
        booheeScaleBinder = "com.heytap.device.ui.weight.scale.boohee.y",
        booheeCapability = "com.heytap.device.ui.weight.scale.boohee.z",
        booheeUnclaimedImporter = "com.heytap.device.ui.weight.scale.boohee.g0",
        booheeWeightMapper = "com.heytap.device.ui.weight.scale.boohee.i0",
        booheeUnclaimedImportCallback = "com.heytap.device.ui.weight.scale.boohee.f0",
        booheeDeviceConverter = "com.heytap.device.ui.weight.scale.boohee.k",
        keepAliveCoordinator = "com.heytap.device.ui.weight.scale.w",
        scaleModelKeys = "nq.a",
        weightDeviceInfo = "oq.a",
        bindCallbackAdapter = "com.platform.account.third.api.b",
        accountGateway = "u0.b",
        loginListener = "qe.b",
        couiPreferenceSection = "com.heytap.sporthealth.blib.compose.composable.k",
        couiPreferenceEntry = "com.heytap.sporthealth.blib.compose.composable.h",
        permHelper = "com.heytap.health.devicemanager.util.g",
        permCallbackInterface = "com.heytap.health.devicemanager.util.f",
        weightSelectedProfile = "com.heytap.device.ui.weight.utils.h0",
        pairDeviceInfo = "ik0.e",
        mixBluetoothScanner = "com.heytap.health.devicemanager.bluetooth.k",
        bleScanCallback = "com.heytap.health.devicemanager.bluetooth.c",
        treadmillManager = "com.heytap.sports.move.treadmill.manager.l",
        phoneSportCastNotificationHelper = "com.heytap.sports.cast.phone.r0",
        treadmillExtData = "wr.d",
        runDataManager = "com.heytap.sports.move.treadmill.manager.e",
        bleClient = "cj.b",
        bleGattChannel = "cj.d",
        bleActionCallback = "dj.a",
        bleActionResult = "dj.b",
        bleNotifyListener = "dj.d",
        accountGatewayMethod = "p",
        accountAddListenerMethod = "e",
        booheeBinderBindMethod = "a",
        booheeBinderSearchMethod = "d",
        booheeBinderCancelBindMethod = "b",
        booheeBinderEndSearchMethod = "c",
        bindCallbackSuccessMethod = "N0",
        booheeMeasureErrorMethod = "z",
        permCallbackDeniedMethod = "b0",
        weightScaleClaimMethod = "q0",
        basicStateVmDataMethod = "z",
        captureQrHandleMethod = "o4",
        runDataDetailMethod = "a",
        runDataOneTimeSportMethod = "b",
        bleActionCallbackMethod = "b",
    )

    /** Newest verified profile first so exact matches prefer the latest baseline. */
    val VERIFIED: List<HostContractSnapshot> = listOf(
        PROFILE_6_13_4,
        PROFILE_6_13_3,
        PROFILE_6_13_2,
    )

    val DEFAULT: HostContractSnapshot = PROFILE_6_13_4

    fun toCacheJson(snapshot: HostContractSnapshot, apkFingerprint: String): String {
        val json = JSONObject()
        json.put("schema", CACHE_SCHEMA_VERSION)
        json.put("fingerprint", apkFingerprint)
        json.put("profileId", snapshot.profileId)
        val matchedArr = JSONArray()
        snapshot.matchedSymbols.sorted().forEach(matchedArr::put)
        json.put("matchedSymbols", matchedArr)
        val missingArr = JSONArray()
        snapshot.missingSymbols.sorted().forEach(missingArr::put)
        json.put("missingSymbols", missingArr)

        val classes = JSONObject()
        classes.put("bhDeviceManager", snapshot.bhDeviceManager)
        classes.put("booheeScaleBinder", snapshot.booheeScaleBinder)
        classes.put("booheeCapability", snapshot.booheeCapability)
        classes.put("booheeUnclaimedImporter", snapshot.booheeUnclaimedImporter)
        classes.put("booheeWeightMapper", snapshot.booheeWeightMapper)
        classes.put("booheeUnclaimedImportCallback", snapshot.booheeUnclaimedImportCallback)
        classes.put("booheeDeviceConverter", snapshot.booheeDeviceConverter)
        classes.put("keepAliveCoordinator", snapshot.keepAliveCoordinator)
        classes.put("scaleModelKeys", snapshot.scaleModelKeys)
        classes.put("weightDeviceInfo", snapshot.weightDeviceInfo)
        classes.put("bindCallbackAdapter", snapshot.bindCallbackAdapter)
        classes.put("accountGateway", snapshot.accountGateway)
        classes.put("loginListener", snapshot.loginListener)
        classes.put("couiPreferenceSection", snapshot.couiPreferenceSection)
        classes.put("couiPreferenceEntry", snapshot.couiPreferenceEntry)
        classes.put("permHelper", snapshot.permHelper)
        classes.put("permCallbackInterface", snapshot.permCallbackInterface)
        classes.put("weightSelectedProfile", snapshot.weightSelectedProfile)
        classes.put("pairDeviceInfo", snapshot.pairDeviceInfo)
        classes.put("mixBluetoothScanner", snapshot.mixBluetoothScanner)
        classes.put("bleScanCallback", snapshot.bleScanCallback)
        classes.put("treadmillManager", snapshot.treadmillManager)
        classes.put("phoneSportCastNotificationHelper", snapshot.phoneSportCastNotificationHelper)
        classes.put("treadmillExtData", snapshot.treadmillExtData)
        classes.put("runDataManager", snapshot.runDataManager)
        classes.put("bleClient", snapshot.bleClient)
        classes.put("bleGattChannel", snapshot.bleGattChannel)
        classes.put("bleActionCallback", snapshot.bleActionCallback)
        classes.put("bleActionResult", snapshot.bleActionResult)
        classes.put("bleNotifyListener", snapshot.bleNotifyListener)
        json.put("classes", classes)

        val methods = JSONObject()
        methods.put("accountGatewayMethod", snapshot.accountGatewayMethod)
        methods.put("accountAddListenerMethod", snapshot.accountAddListenerMethod)
        methods.put("booheeBinderBindMethod", snapshot.booheeBinderBindMethod)
        methods.put("booheeBinderSearchMethod", snapshot.booheeBinderSearchMethod)
        methods.put("booheeBinderCancelBindMethod", snapshot.booheeBinderCancelBindMethod)
        methods.put("booheeBinderEndSearchMethod", snapshot.booheeBinderEndSearchMethod)
        methods.put("bindCallbackSuccessMethod", snapshot.bindCallbackSuccessMethod)
        methods.put("booheeMeasureErrorMethod", snapshot.booheeMeasureErrorMethod)
        methods.put("permCallbackDeniedMethod", snapshot.permCallbackDeniedMethod)
        methods.put("weightScaleClaimMethod", snapshot.weightScaleClaimMethod)
        methods.put("basicStateVmDataMethod", snapshot.basicStateVmDataMethod)
        methods.put("captureQrHandleMethod", snapshot.captureQrHandleMethod)
        methods.put("runDataDetailMethod", snapshot.runDataDetailMethod)
        methods.put("runDataOneTimeSportMethod", snapshot.runDataOneTimeSportMethod)
        methods.put("bleActionCallbackMethod", snapshot.bleActionCallbackMethod)
        json.put("methods", methods)

        return json.toString()
    }

    fun fromCacheJson(raw: String, expectedFingerprint: String): HostContractSnapshot? = try {
        if (raw.isBlank() || expectedFingerprint.isBlank()) null
        else {
            val json = JSONObject(raw)
            if (json.optInt("schema", -1) != CACHE_SCHEMA_VERSION) null
            else if (json.optString("fingerprint", "") != expectedFingerprint) null
            else {
                val classes = json.optJSONObject("classes")
                val methods = json.optJSONObject("methods")
                if (classes == null || methods == null) null
                else {
                    val base = DEFAULT
                    fun cls(key: String, fallback: String): String =
                        classes.optString(key, "").takeIf { it.isNotBlank() } ?: fallback
                    fun mtd(key: String, fallback: String): String =
                        methods.optString(key, "").takeIf { it.isNotBlank() } ?: fallback
                    fun strSet(key: String): Set<String> {
                        val arr = json.optJSONArray(key) ?: return emptySet()
                        return buildSet(arr.length()) {
                            for (i in 0 until arr.length()) {
                                arr.optString(i, "").takeIf { it.isNotBlank() }?.let(::add)
                            }
                        }
                    }
                    HostContractSnapshot(
                        profileId = json.optString("profileId", "").takeIf { it.isNotBlank() } ?: "dynamic",
                        resolutionSource = HostResolutionSource.DYNAMIC_CACHED,
                        matchedSymbols = strSet("matchedSymbols"),
                        missingSymbols = strSet("missingSymbols"),
                        bhDeviceManager = cls("bhDeviceManager", base.bhDeviceManager),
                        booheeScaleBinder = cls("booheeScaleBinder", base.booheeScaleBinder),
                        booheeCapability = cls("booheeCapability", base.booheeCapability),
                        booheeUnclaimedImporter = cls("booheeUnclaimedImporter", base.booheeUnclaimedImporter),
                        booheeWeightMapper = cls("booheeWeightMapper", base.booheeWeightMapper),
                        booheeUnclaimedImportCallback = cls("booheeUnclaimedImportCallback", base.booheeUnclaimedImportCallback),
                        booheeDeviceConverter = cls("booheeDeviceConverter", base.booheeDeviceConverter),
                        keepAliveCoordinator = cls("keepAliveCoordinator", base.keepAliveCoordinator),
                        scaleModelKeys = cls("scaleModelKeys", base.scaleModelKeys),
                        weightDeviceInfo = cls("weightDeviceInfo", base.weightDeviceInfo),
                        bindCallbackAdapter = cls("bindCallbackAdapter", base.bindCallbackAdapter),
                        accountGateway = cls("accountGateway", base.accountGateway),
                        loginListener = cls("loginListener", base.loginListener),
                        couiPreferenceSection = cls("couiPreferenceSection", base.couiPreferenceSection),
                        couiPreferenceEntry = cls("couiPreferenceEntry", base.couiPreferenceEntry),
                        permHelper = cls("permHelper", base.permHelper),
                        permCallbackInterface = cls("permCallbackInterface", base.permCallbackInterface),
                        weightSelectedProfile = cls("weightSelectedProfile", base.weightSelectedProfile),
                        pairDeviceInfo = cls("pairDeviceInfo", base.pairDeviceInfo),
                        mixBluetoothScanner = cls("mixBluetoothScanner", base.mixBluetoothScanner),
                        bleScanCallback = cls("bleScanCallback", base.bleScanCallback),
                        treadmillManager = cls("treadmillManager", base.treadmillManager),
                        phoneSportCastNotificationHelper = cls("phoneSportCastNotificationHelper", base.phoneSportCastNotificationHelper),
                        treadmillExtData = cls("treadmillExtData", base.treadmillExtData),
                        runDataManager = cls("runDataManager", base.runDataManager),
                        bleClient = cls("bleClient", base.bleClient),
                        bleGattChannel = cls("bleGattChannel", base.bleGattChannel),
                        bleActionCallback = cls("bleActionCallback", base.bleActionCallback),
                        bleActionResult = cls("bleActionResult", base.bleActionResult),
                        bleNotifyListener = cls("bleNotifyListener", base.bleNotifyListener),
                        accountGatewayMethod = mtd("accountGatewayMethod", base.accountGatewayMethod),
                        accountAddListenerMethod = mtd("accountAddListenerMethod", base.accountAddListenerMethod),
                        booheeBinderBindMethod = mtd("booheeBinderBindMethod", base.booheeBinderBindMethod),
                        booheeBinderSearchMethod = mtd("booheeBinderSearchMethod", base.booheeBinderSearchMethod),
                        booheeBinderCancelBindMethod = mtd("booheeBinderCancelBindMethod", base.booheeBinderCancelBindMethod),
                        booheeBinderEndSearchMethod = mtd("booheeBinderEndSearchMethod", base.booheeBinderEndSearchMethod),
                        bindCallbackSuccessMethod = mtd("bindCallbackSuccessMethod", base.bindCallbackSuccessMethod),
                        booheeMeasureErrorMethod = mtd("booheeMeasureErrorMethod", base.booheeMeasureErrorMethod),
                        permCallbackDeniedMethod = mtd("permCallbackDeniedMethod", base.permCallbackDeniedMethod),
                        weightScaleClaimMethod = mtd("weightScaleClaimMethod", base.weightScaleClaimMethod),
                        basicStateVmDataMethod = mtd("basicStateVmDataMethod", base.basicStateVmDataMethod),
                        captureQrHandleMethod = mtd("captureQrHandleMethod", base.captureQrHandleMethod),
                        runDataDetailMethod = mtd("runDataDetailMethod", base.runDataDetailMethod),
                        runDataOneTimeSportMethod = mtd("runDataOneTimeSportMethod", base.runDataOneTimeSportMethod),
                        bleActionCallbackMethod = mtd("bleActionCallbackMethod", base.bleActionCallbackMethod),
                    )
                }
            }
        }
    } catch (err: Throwable) {
        if (err is VirtualMachineError) throw err
        null
    }
}
