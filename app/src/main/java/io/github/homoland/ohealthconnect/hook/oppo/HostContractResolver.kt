package io.github.homoland.ohealthconnect.hook.oppo

import android.app.PendingIntent
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.content.Context
import android.os.Handler
import android.os.Process
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.BuildConfig
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.UUID

/**
 * 3-layer host contract resolver:
 * 1) Verified profiles (`6.13.3`, `6.13.2`) checked via lightweight reflection probes.
 * 2) Pure-Kotlin DEX header + minimal code-ref fallback (cached per APK fingerprint) for unseen versions.
 * 3) Structural reflection derivation from R8-kept anchor classes (always runs to verify/resolve 1–2 hop symbols).
 */
internal object HostContractResolver {
    private const val CACHE_FILE_NAME = "ohealthconnect_host_contract_v1.json"
    private val CRITICAL_DEX_KEYS = setOf(
        "dex:accountGateway",
        "dex:accountGatewayMethod",
        "dex:scaleModelKeys",
    )
    private val initLock = Any()

    fun current(): HostContractSnapshot = OppoHostContract.current

    fun initialize(
        cl: ClassLoader,
        apkPath: String? = null,
        cacheDir: File? = null,
        skipDexScan: Boolean = false,
    ): HostContractSnapshot = synchronized(initLock) {
        val base = resolveBaseProfile(cl, apkPath, cacheDir, skipDexScan)
        val finalSnapshot = deriveByStructuralReflection(cl, base)
        OppoHostContract.update(finalSnapshot)
        BridgeLog.i(
            "host contract resolved profile=${finalSnapshot.profileId} source=${finalSnapshot.resolutionSource} " +
                "derived=${finalSnapshot.matchedSymbols.size} missing=${finalSnapshot.missingSymbols.size}" +
                if (finalSnapshot.missingSymbols.isNotEmpty()) " (${finalSnapshot.missingSymbols.sorted().joinToString(",")})" else "",
        )
        finalSnapshot
    }

    internal fun resetForTesting() = synchronized(initLock) {
        OppoHostContract.resetToDefault()
    }

    private fun resolveBaseProfile(
        cl: ClassLoader,
        apkPath: String?,
        cacheDir: File?,
        skipDexScan: Boolean,
    ): HostContractSnapshot {
        // Stage 1: Exact verified profile probe
        for (profile in HostProfiles.VERIFIED) {
            if (matchesVerifiedProfile(cl, profile)) {
                return profile
            }
        }

        // Stage 2: Cached or fresh DEX scan fallback for unseen host versions
        val apkFile = apkPath?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile && it.canRead() }
        val fingerprint = apkFile?.let {
            "${it.length()}:${it.lastModified()}:${HostProfiles.CACHE_SCHEMA_VERSION}:${BuildConfig.VERSION_CODE}"
        }
        val cacheFile = cacheDir?.let { File(it, CACHE_FILE_NAME) }

        if (fingerprint != null && cacheFile != null && cacheFile.isFile) {
            val cached = safeCall {
                HostProfiles.fromCacheJson(cacheFile.readText(Charsets.UTF_8), fingerprint)
            }
            if (cached != null && passesMinimalProbe(cl, cached)) {
                return cached
            }
        }

        if (apkFile != null && !skipDexScan) {
            val scanned = runCatching {
                applyDexScan(HostProfiles.DEFAULT, HostDexScanner.scanApk(apkFile.absolutePath))
            }.onFailure { err ->
                if (err is VirtualMachineError) throw err
                BridgeLog.e("DEX fallback scan failed", err)
            }.getOrNull()
            if (scanned != null) {
                val hasCriticalMissing = CRITICAL_DEX_KEYS.any { it in scanned.missingSymbols }
                if (!hasCriticalMissing && fingerprint != null && cacheFile != null) {
                    writeCacheAtomically(cacheFile, HostProfiles.toCacheJson(scanned, fingerprint))
                }
                return scanned
            }
        }

        return HostProfiles.DEFAULT.copy(
            profileId = "unverified-fallback",
            resolutionSource = HostResolutionSource.FALLBACK_DEFAULT,
        )
    }

    internal fun applyDexScan(base: HostContractSnapshot, scan: HostDexScanner.DexScanResult): HostContractSnapshot {
        val c = scan.classes
        val m = scan.methods
        val matched = LinkedHashSet<String>()
        val missing = LinkedHashSet<String>()
        fun pickCls(key: String, fallback: String): String {
            val found = c[key]
            if (found != null) {
                matched.add("dex:$key")
                return found
            }
            missing.add("dex:$key")
            return fallback
        }
        fun pickMtd(key: String, fallback: String): String {
            val found = m[key]
            if (found != null) {
                matched.add("dex:$key")
                return found
            }
            missing.add("dex:$key")
            return fallback
        }
        val bhDeviceManager = pickCls("bhDeviceManager", base.bhDeviceManager)
        val booheeScaleBinder = pickCls("booheeScaleBinder", base.booheeScaleBinder)
        val booheeCapability = pickCls("booheeCapability", base.booheeCapability)
        val booheeUnclaimedImporter = pickCls("booheeUnclaimedImporter", base.booheeUnclaimedImporter)
        val booheeWeightMapper = pickCls("booheeWeightMapper", base.booheeWeightMapper)
        val booheeUnclaimedImportCallback = pickCls("booheeUnclaimedImportCallback", base.booheeUnclaimedImportCallback)
        val booheeDeviceConverter = pickCls("booheeDeviceConverter", base.booheeDeviceConverter)
        val keepAliveCoordinator = pickCls("keepAliveCoordinator", base.keepAliveCoordinator)
        val scaleModelKeys = pickCls("scaleModelKeys", base.scaleModelKeys)
        val couiPreferenceSection = pickCls("couiPreferenceSection", base.couiPreferenceSection)
        val couiPreferenceEntry = pickCls("couiPreferenceEntry", base.couiPreferenceEntry)
        val permHelper = pickCls("permHelper", base.permHelper)
        val permCallbackInterface = pickCls("permCallbackInterface", base.permCallbackInterface)
        val weightSelectedProfile = pickCls("weightSelectedProfile", base.weightSelectedProfile)
        val pairDeviceInfo = pickCls("pairDeviceInfo", base.pairDeviceInfo)
        val accountGateway = pickCls("accountGateway", base.accountGateway)
        val phoneSportCastNotificationHelper = pickCls("phoneSportCastNotificationHelper", base.phoneSportCastNotificationHelper)
        val accountGatewayMethod = pickMtd("accountGatewayMethod", base.accountGatewayMethod)
        val accountAddListenerMethod = pickMtd("accountAddListenerMethod", base.accountAddListenerMethod)
        val booheeBinderCancelBindMethod = pickMtd("booheeBinderCancelBindMethod", base.booheeBinderCancelBindMethod)
        val booheeBinderEndSearchMethod = pickMtd("booheeBinderEndSearchMethod", base.booheeBinderEndSearchMethod)
        val booheeMeasureErrorMethod = pickMtd("booheeMeasureErrorMethod", base.booheeMeasureErrorMethod)
        val permCallbackDeniedMethod = pickMtd("permCallbackDeniedMethod", base.permCallbackDeniedMethod)
        return base.copy(
            profileId = "dynamic",
            resolutionSource = HostResolutionSource.DYNAMIC_DEX_SCAN,
            matchedSymbols = base.matchedSymbols + matched,
            missingSymbols = (base.missingSymbols - matched) + missing,
            bhDeviceManager = bhDeviceManager,
            booheeScaleBinder = booheeScaleBinder,
            booheeCapability = booheeCapability,
            booheeUnclaimedImporter = booheeUnclaimedImporter,
            booheeWeightMapper = booheeWeightMapper,
            booheeUnclaimedImportCallback = booheeUnclaimedImportCallback,
            booheeDeviceConverter = booheeDeviceConverter,
            keepAliveCoordinator = keepAliveCoordinator,
            scaleModelKeys = scaleModelKeys,
            couiPreferenceSection = couiPreferenceSection,
            couiPreferenceEntry = couiPreferenceEntry,
            permHelper = permHelper,
            permCallbackInterface = permCallbackInterface,
            weightSelectedProfile = weightSelectedProfile,
            pairDeviceInfo = pairDeviceInfo,
            accountGateway = accountGateway,
            phoneSportCastNotificationHelper = phoneSportCastNotificationHelper,
            accountGatewayMethod = accountGatewayMethod,
            accountAddListenerMethod = accountAddListenerMethod,
            booheeBinderCancelBindMethod = booheeBinderCancelBindMethod,
            booheeBinderEndSearchMethod = booheeBinderEndSearchMethod,
            booheeMeasureErrorMethod = booheeMeasureErrorMethod,
            permCallbackDeniedMethod = permCallbackDeniedMethod,
        )
    }

    internal fun matchesVerifiedProfile(cl: ClassLoader, profile: HostContractSnapshot): Boolean = safeCall {
        if (!passesMinimalProbe(cl, profile)) return@safeCall false

        val iAccountCls = loadClass(cl, "com.heytap.health.account.IAccount") ?: return@safeCall false
        val loginListenerCls = loadClass(cl, profile.loginListener) ?: return@safeCall false
        if (!loginListenerCls.isInterface ||
            loginListenerCls.declaredMethods.none { it.name == "onLoginSuccess" && it.parameterCount == 0 } ||
            loginListenerCls.declaredMethods.none { it.name == "onLogout" && it.parameterCount == 0 }
        ) {
            return@safeCall false
        }
        if (iAccountCls.declaredMethods.none {
                it.name == profile.accountAddListenerMethod &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == loginListenerCls &&
                    it.returnType == Void.TYPE
            }
        ) {
            return@safeCall false
        }

        val sectionCls = loadClass(cl, profile.couiPreferenceSection) ?: return@safeCall false
        val modifierCls = loadClass(cl, "androidx.compose.ui.Modifier")
        val composerCls = loadClass(cl, "androidx.compose.runtime.Composer")
        if (sectionCls.declaredMethods.none {
                it.name == "c" &&
                    it.parameterCount == 5 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == List::class.java &&
                    (modifierCls == null || it.parameterTypes[2] == modifierCls) &&
                    (composerCls == null || it.parameterTypes[3] == composerCls) &&
                    it.parameterTypes[4] == Int::class.javaPrimitiveType
            }
        ) {
            return@safeCall false
        }

        val castNotifCls = loadClass(cl, profile.phoneSportCastNotificationHelper) ?: return@safeCall false
        if (castNotifCls.declaredMethods.none {
                it.name == "b" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Context::class.java &&
                    it.returnType == PendingIntent::class.java
            }
        ) {
            return@safeCall false
        }

        val weightProfileCls = loadClass(cl, profile.weightSelectedProfile) ?: return@safeCall false
        if (weightProfileCls.declaredMethods.none {
                it.name == "f" &&
                    it.parameterCount == 0 &&
                    Modifier.isStatic(it.modifiers) &&
                    !it.returnType.isPrimitive &&
                    it.returnType != Void.TYPE &&
                    it.returnType != Any::class.java
            }
        ) {
            return@safeCall false
        }

        val pairInfoCls = loadClass(cl, profile.pairDeviceInfo) ?: return@safeCall false
        val pairFields = pairInfoCls.declaredFields.associate { it.name to it.type }
        if (pairFields["a"] != String::class.java || pairFields["b"] != String::class.java || pairFields["c"] != Int::class.javaPrimitiveType) {
            return@safeCall false
        }
        val hasPairMethods = pairInfoCls.declaredMethods.let { methods ->
            methods.any { it.name == "equals" && it.parameterCount == 1 && it.parameterTypes[0] == Any::class.java && it.returnType == Boolean::class.javaPrimitiveType } &&
                methods.any { it.name == "hashCode" && it.parameterCount == 0 && it.returnType == Int::class.javaPrimitiveType } &&
                methods.any { it.name == "toString" && it.parameterCount == 0 && it.returnType == String::class.java }
        }
        if (!hasPairMethods) return@safeCall false

        val binderCls = loadClass(cl, profile.booheeScaleBinder) ?: return@safeCall false
        val bindableCls = loadClass(cl, OppoHostContract.BINDABLE_SCALE_DEVICE) ?: return@safeCall false
        val fn0Cls = loadClass(cl, "kotlin.jvm.functions.Function0") ?: return@safeCall false
        if (binderCls.declaredMethods.none { it.name == profile.booheeBinderBindMethod && it.parameterCount == 3 && it.parameterTypes[0] == bindableCls }) {
            return@safeCall false
        }
        if (binderCls.declaredMethods.none { it.name == profile.booheeBinderSearchMethod && it.parameterCount == 3 && it.parameterTypes[1] == fn0Cls }) {
            return@safeCall false
        }
        if (binderCls.declaredMethods.none { it.name == profile.booheeBinderCancelBindMethod && it.parameterCount == 0 && it.returnType == Void.TYPE }) {
            return@safeCall false
        }
        if (binderCls.declaredMethods.none { it.name == profile.booheeBinderEndSearchMethod && it.parameterCount == 0 && it.returnType == Void.TYPE }) {
            return@safeCall false
        }

        val permHelperCls = loadClass(cl, profile.permHelper) ?: return@safeCall false
        val permIfaceCls = loadClass(cl, profile.permCallbackInterface) ?: return@safeCall false
        val permFieldC = safeCall { permHelperCls.getDeclaredField("c") } ?: return@safeCall false
        if (permFieldC.type != permIfaceCls) return@safeCall false
        if (permHelperCls.declaredMethods.none { it.name == "g" && it.parameterCount == 0 }) return@safeCall false
        if (permIfaceCls.declaredMethods.none { it.name == profile.permCallbackDeniedMethod && it.parameterCount == 0 && it.returnType == Void.TYPE }) {
            return@safeCall false
        }

        val converterCls = loadClass(cl, profile.booheeDeviceConverter) ?: return@safeCall false
        if (converterCls.declaredMethods.none { it.name == "apply" && it.parameterCount == 1 }) return@safeCall false

        val bhManagerCls = loadClass(cl, profile.bhDeviceManager) ?: return@safeCall false
        val bhScaleModelCls = loadClass(cl, OppoHostContract.BH_SCALE_MODEL)
        val bhDeviceModelCls = loadClass(cl, OppoHostContract.BH_DEVICE_MODEL)
        if (bhScaleModelCls != null && bhManagerCls.declaredMethods.none {
                it.parameterCount == 3 &&
                    it.parameterTypes[0] == Double::class.javaPrimitiveType &&
                    it.parameterTypes[1] == bhScaleModelCls &&
                    it.parameterTypes[2] == String::class.java &&
                    it.returnType == bhScaleModelCls
            }
        ) {
            return@safeCall false
        }

        val measureCtrlCls = safeCall { bhManagerCls.getDeclaredField("v").type } ?: return@safeCall false
        val measureListenerCls = safeCall { measureCtrlCls.getDeclaredField("e").type } ?: return@safeCall false
        if (measureListenerCls.declaredMethods.none {
                it.name == profile.booheeMeasureErrorMethod &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.returnType == Void.TYPE
            }
        ) {
            return@safeCall false
        }

        val capabilityCls = loadClass(cl, profile.booheeCapability) ?: return@safeCall false
        if (capabilityCls.declaredMethods.none { it.name == "a" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java } ||
            capabilityCls.declaredMethods.none { it.name == "c" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java }
        ) {
            return@safeCall false
        }

        val importerCls = loadClass(cl, profile.booheeUnclaimedImporter) ?: return@safeCall false
        if (bhDeviceModelCls != null && bhScaleModelCls != null && importerCls.declaredMethods.none {
                it.name == "a" &&
                    it.parameterCount == 3 &&
                    it.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes[1] == bhDeviceModelCls &&
                    it.parameterTypes[2] == bhScaleModelCls &&
                    it.returnType == Void.TYPE
            }
        ) {
            return@safeCall false
        }

        val weightMapperCls = loadClass(cl, profile.booheeWeightMapper) ?: return@safeCall false
        val wbfCls = loadClass(cl, OppoHostContract.WEIGHT_BODY_FAT)
        if (wbfCls != null && weightMapperCls.declaredMethods.none { it.returnType == wbfCls }) {
            return@safeCall false
        }

        val unclaimedCbCls = loadClass(cl, profile.booheeUnclaimedImportCallback) ?: return@safeCall false
        val cbFields = unclaimedCbCls.declaredFields.associate { it.name to it.type }
        if (unclaimedCbCls.declaredMethods.none { it.name == "accept" && it.parameterCount == 1 } ||
            cbFields["i"] != Int::class.javaPrimitiveType ||
            cbFields["j"] != String::class.java ||
            cbFields["k"] != Long::class.javaPrimitiveType ||
            cbFields["m"] != String::class.java
        ) {
            return@safeCall false
        }

        val keepAliveCls = loadClass(cl, profile.keepAliveCoordinator) ?: return@safeCall false
        val instanceField = safeCall { keepAliveCls.getDeclaredField("INSTANCE") } ?: return@safeCall false
        if (!Modifier.isStatic(instanceField.modifiers) ||
            keepAliveCls.declaredMethods.none { it.name == "o" && it.parameterCount == 0 && it.returnType == Void.TYPE } ||
            keepAliveCls.declaredMethods.none { it.name == "q" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java && it.returnType == Void.TYPE }
        ) {
            return@safeCall false
        }

        val bindAdapterCls = loadClass(cl, profile.bindCallbackAdapter) ?: return@safeCall false
        if (bindAdapterCls.declaredMethods.none {
                it.name == profile.bindCallbackSuccessMethod &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == bindableCls &&
                    it.returnType == Void.TYPE
            }
        ) {
            return@safeCall false
        }

        true
    } ?: false

    private fun passesMinimalProbe(cl: ClassLoader, snapshot: HostContractSnapshot): Boolean = safeCall {
        val gatewayCls = loadClass(cl, snapshot.accountGateway) ?: return@safeCall false
        val iAccountCls = loadClass(cl, "com.heytap.health.account.IAccount") ?: return@safeCall false
        val hasGatewayMethod = gatewayCls.declaredMethods.any {
            Modifier.isStatic(it.modifiers) &&
                it.name == snapshot.accountGatewayMethod &&
                it.parameterCount == 0 &&
                it.returnType == iAccountCls
        }
        if (!hasGatewayMethod) return@safeCall false
        val keysCls = loadClass(cl, snapshot.scaleModelKeys) ?: return@safeCall false
        val modelsField = safeCall { keysCls.getDeclaredField("BODY_FAT_MODELS_BOOHEE") } ?: return@safeCall false
        Modifier.isStatic(modelsField.modifiers)
    } ?: false

    /**
     * Derives 1–2 hop obfuscated classes & methods directly from kept host anchors via reflection.
     * Each block is isolated so a single missing anchor never blocks the rest.
     */
    internal fun deriveByStructuralReflection(
        cl: ClassLoader,
        base: HostContractSnapshot,
    ): HostContractSnapshot {
        var s = base
        val matched = LinkedHashSet(base.matchedSymbols)
        val missing = LinkedHashSet(base.missingSymbols)

        fun tryDerive(symbol: String, block: () -> Boolean) {
            val ok = runCatching(block).onFailure {
                if (it is VirtualMachineError) throw it
            }.getOrDefault(false)
            if (ok) {
                matched.add(symbol)
                missing.remove(symbol)
            } else {
                missing.add(symbol)
            }
        }

        // FTMS: SportDeviceConnectViewModel -> treadmillManager
        val mutableLiveDataCls = loadClass(cl, "androidx.lifecycle.MutableLiveData")
        tryDerive("treadmillManager") {
            val connectVmCls = loadClass(cl, "com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel")
                ?: return@tryDerive false
            if (mutableLiveDataCls == null) return@tryDerive false
            val candidate = safeCall { connectVmCls.getDeclaredField("j").type }
                ?.takeIf { safeCall { countLiveDataGetters(it, mutableLiveDataCls) >= 2 } == true }
                ?: connectVmCls.declaredFields
                    .mapNotNull { safeCall { it.type } }
                    .firstOrNull { !it.isPrimitive && safeCall { countLiveDataGetters(it, mutableLiveDataCls) >= 2 } == true }
                ?: return@tryDerive false
            s = s.copy(treadmillManager = candidate.name)
            true
        }

        // FTMS: treadmillManager -> bleClient -> bleGattChannel / bleNotifyListener / bleAction*
        val tmCls = loadClass(cl, s.treadmillManager)
        if (tmCls != null) {
            tryDerive("bleClient") {
                val clientType = tmCls.declaredFields
                    .mapNotNull { safeCall { it.type } }
                    .firstOrNull { !it.isPrimitive && !it.isInterface && safeCall { Handler.Callback::class.java.isAssignableFrom(it) } == true }
                    ?: return@tryDerive false
                s = s.copy(bleClient = clientType.name)
                true
            }
            tryDerive("treadmillExtData") {
                val extType = tmCls.declaredFields
                    .mapNotNull { safeCall { it.type } }
                    .firstOrNull { fldType ->
                        safeCall {
                            val sup = fldType.superclass ?: return@safeCall false
                            sup != Any::class.java &&
                                safeCall { sup.getDeclaredField("a").type == ByteArray::class.java } == true &&
                                sup.declaredMethods.any {
                                    it.parameterCount == 2 &&
                                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                                        it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                                        it.returnType == Integer::class.java
                                }
                        } == true
                    } ?: return@tryDerive false
                s = s.copy(treadmillExtData = extType.name)
                true
            }
        }

        val bleClientCls = loadClass(cl, s.bleClient)
        if (bleClientCls != null) {
            tryDerive("bleGattChannel") {
                val gattType = bleClientCls.declaredFields
                    .mapNotNull { safeCall { it.type } }
                    .firstOrNull { !it.isPrimitive && safeCall { BluetoothGattCallback::class.java.isAssignableFrom(it) } == true }
                    ?: return@tryDerive false
                s = s.copy(bleGattChannel = gattType.name)
                true
            }
            tryDerive("bleNotifyListener") {
                val listenerType = bleClientCls.declaredMethods
                    .filter {
                        safeCall {
                            it.parameterCount == 2 &&
                                it.parameterTypes[0] == UUID::class.java &&
                                it.parameterTypes[1] == UUID::class.java &&
                                !it.returnType.isPrimitive &&
                                it.returnType != Void.TYPE
                        } == true
                    }
                    .flatMap { method -> safeCall { method.returnType.declaredFields.mapNotNull { f -> safeCall { f.type } } }.orEmpty() }
                    .firstOrNull { fldType ->
                        fldType.isInterface && safeCall {
                            fldType.declaredMethods.any {
                                it.name == "onCharacteristicChanged" &&
                                    it.parameterCount == 1 &&
                                    it.parameterTypes[0] == ByteArray::class.java
                            }
                        } == true
                    } ?: return@tryDerive false
                s = s.copy(bleNotifyListener = listenerType.name)
                true
            }
            tryDerive("bleActionCallback") {
                val reqType = bleClientCls.declaredMethods
                    .filter {
                        safeCall {
                            it.parameterCount == 2 &&
                                it.parameterTypes[0] == UUID::class.java &&
                                it.parameterTypes[1] == UUID::class.java &&
                                !it.returnType.isPrimitive &&
                                it.returnType != Void.TYPE
                        } == true
                    }
                    .mapNotNull { safeCall { it.returnType } }
                    .firstOrNull { rt ->
                        safeCall {
                            rt.declaredMethods.any { it.parameterCount == 0 && it.returnType == Int::class.javaPrimitiveType } &&
                                safeCall { rt.getDeclaredField("c").type.isInterface } == true
                        } == true
                    } ?: return@tryDerive false
                val cbIface = safeCall { reqType.getDeclaredField("c").type } ?: return@tryDerive false
                val cbMethods = safeCall { cbIface.declaredMethods.filter { it.isRealInstanceMethod() && !it.isDefault } }
                    ?: return@tryDerive false
                val cbMethod = cbMethods.singleOrNull()?.takeIf {
                    safeCall { it.parameterCount == 1 && it.returnType == Void.TYPE && !it.parameterTypes[0].isPrimitive } == true
                } ?: return@tryDerive false
                val resType = cbMethod.parameterTypes[0]
                if (safeCall { resType.getDeclaredField("a").type != Int::class.javaPrimitiveType } != false) {
                    return@tryDerive false
                }
                s = s.copy(
                    bleActionCallback = cbIface.name,
                    bleActionCallbackMethod = cbMethod.name,
                    bleActionResult = resType.name,
                )
                true
            }
        }

        // FTMS: TreadmillRunningViewModel -> sessionHolder (manager.g) -> runDataManager (manager.d)
        tryDerive("runDataManager") {
            val runningVmCls = loadClass(cl, "com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningViewModel")
                ?: return@tryDerive false
            val runDataCls = loadClass(cl, OppoHostContract.RUN_DATA) ?: return@tryDerive false
            val detailCls = loadClass(cl, "com.heytap.databaseengine.model.SportDataDetail") ?: return@tryDerive false
            val sportCls = loadClass(cl, "com.heytap.databaseengine.model.OneTimeSport") ?: return@tryDerive false
            val sessionHolderType = runningVmCls.declaredFields
                .mapNotNull { safeCall { it.type } }
                .firstOrNull { holder ->
                    !holder.isPrimitive && safeCall {
                        holder.declaredMethods.any {
                            it.parameterCount == 1 && it.parameterTypes[0] == runDataCls && it.returnType == Void.TYPE
                        }
                    } == true
                } ?: return@tryDerive false
            val mgrType = sessionHolderType.declaredFields
                .mapNotNull { safeCall { it.type } }
                .firstOrNull { type ->
                    !type.isPrimitive && safeCall {
                        type.declaredMethods.any { !it.isSynthetic && !it.isBridge && it.returnType == detailCls } &&
                            type.declaredMethods.any { !it.isSynthetic && !it.isBridge && it.returnType == sportCls }
                    } == true
                } ?: return@tryDerive false
            val detailMtd = mgrType.declaredMethods.singleOrNull { !it.isSynthetic && !it.isBridge && it.returnType == detailCls } ?: return@tryDerive false
            val sportMtd = mgrType.declaredMethods.singleOrNull { !it.isSynthetic && !it.isBridge && it.returnType == sportCls } ?: return@tryDerive false
            s = s.copy(
                runDataManager = mgrType.name,
                runDataDetailMethod = detailMtd.name,
                runDataOneTimeSportMethod = sportMtd.name,
            )
            true
        }

        // FTMS: DeviceListViewModel -> mixBluetoothScanner -> bleScanCallback
        tryDerive("mixBluetoothScanner") {
            val vmCls = loadClass(cl, OppoHostContract.DEVICE_LIST_VIEW_MODEL) ?: return@tryDerive false
            val scannerType = vmCls.declaredMethods
                .filter { safeCall { it.parameterCount == 0 && !it.returnType.isPrimitive && it.returnType != Void.TYPE } == true }
                .mapNotNull { safeCall { it.returnType } }
                .firstOrNull { rt -> safeCall { rt.declaredFields.any { it.type == BluetoothLeScanner::class.java } } == true }
                ?: return@tryDerive false
            s = s.copy(mixBluetoothScanner = scannerType.name)
            val scanCbType = scannerType.declaredFields
                .mapNotNull { safeCall { it.type } }
                .firstOrNull { !it.isPrimitive && safeCall { ScanCallback::class.java.isAssignableFrom(it) } == true }
            if (scanCbType != null) {
                s = s.copy(bleScanCallback = scanCbType.name)
                matched.add("bleScanCallback")
                missing.remove("bleScanCallback")
            } else {
                missing.add("bleScanCallback")
            }
            true
        }

        // Scale: WeightScaleServiceImpl -> weightScaleClaimMethod & weightDeviceInfo
        val weightServiceCls = loadClass(cl, OppoHostContract.WEIGHT_SCALE_SERVICE_IMPL)
        if (weightServiceCls != null) {
            val wbfCls = loadClass(cl, OppoHostContract.WEIGHT_BODY_FAT)
            if (wbfCls != null) {
                tryDerive("weightScaleClaimMethod") {
                    val mtd = weightServiceCls.declaredMethods.singleOrNull {
                        safeCall {
                            it.parameterCount == 2 &&
                                it.parameterTypes[0] == wbfCls &&
                                it.parameterTypes[1] == String::class.java &&
                                it.returnType == wbfCls
                        } == true
                    } ?: return@tryDerive false
                    s = s.copy(weightScaleClaimMethod = mtd.name)
                    true
                }
            }
            tryDerive("weightDeviceInfo") {
                val infoType = weightServiceCls.declaredMethods
                    .filter {
                        safeCall {
                            it.parameterCount == 2 &&
                                it.parameterTypes[0] == Context::class.java &&
                                it.returnType == Void.TYPE &&
                                !it.parameterTypes[1].isPrimitive &&
                                it.parameterTypes[1] != String::class.java &&
                                !it.parameterTypes[1].name.startsWith("com.heytap.databaseengine.")
                        } == true
                    }
                    .mapNotNull { safeCall { it.parameterTypes[1] } }
                    .firstOrNull { candidate ->
                        safeCall {
                            hasZeroArgStringMethod(candidate, "d") &&
                                hasZeroArgStringMethod(candidate, "f") &&
                                safeCall { candidate.getDeclaredField("m").type == Boolean::class.javaPrimitiveType } == true
                        } == true
                    } ?: return@tryDerive false
                s = s.copy(weightDeviceInfo = infoType.name)
                true
            }
        }

        // Account: IAccount -> loginListener & accountAddListenerMethod
        tryDerive("loginListener") {
            val iAccountCls = loadClass(cl, "com.heytap.health.account.IAccount") ?: return@tryDerive false
            val matches = iAccountCls.declaredMethods.filter { m ->
                safeCall {
                    m.isRealInstanceMethod() &&
                        m.parameterCount == 1 &&
                        m.returnType == Void.TYPE &&
                        m.parameterTypes[0].isInterface &&
                        m.parameterTypes[0].declaredMethods.any { it.isRealInstanceMethod() && it.name == "onLoginSuccess" && it.parameterCount == 0 } &&
                        m.parameterTypes[0].declaredMethods.any { it.isRealInstanceMethod() && it.name == "onLogout" && it.parameterCount == 0 }
                } == true
            }
            if (matches.isEmpty()) return@tryDerive false
            if (matches.size == 1) {
                val single = matches[0]
                s = s.copy(
                    loginListener = single.parameterTypes[0].name,
                    accountAddListenerMethod = single.name,
                )
                return@tryDerive true
            }
            // Multiple same-signature methods (addLoginListener vs removeLoginListener) cannot be
            // distinguished by signature alone. Only keep accountAddListenerMethod if verified by
            // a profile or DEX scan; otherwise mark it missing instead of risking removeLoginListener.
            val trusted = base.resolutionSource == HostResolutionSource.VERIFIED_PROFILE ||
                "dex:accountAddListenerMethod" in matched
            val trustedMatch = if (trusted) matches.firstOrNull { it.name == s.accountAddListenerMethod } else null
            if (trustedMatch != null) {
                s = s.copy(
                    loginListener = trustedMatch.parameterTypes[0].name,
                    accountAddListenerMethod = trustedMatch.name,
                )
                missing.remove("accountAddListenerMethod")
            } else {
                s = s.copy(loginListener = matches[0].parameterTypes[0].name)
                missing.add("accountAddListenerMethod")
            }
            true
        }

        // Catalog: BasicStateViewModel -> basicStateVmDataMethod
        tryDerive("basicStateVmDataMethod") {
            val basicVmCls = loadClass(cl, "com.heytap.sporthealth.blib.basic.BasicStateViewModel")
                ?: return@tryDerive false
            val mtd = basicVmCls.declaredMethods.singleOrNull {
                !Modifier.isStatic(it.modifiers) &&
                    !it.isSynthetic &&
                    !it.isBridge &&
                    it.parameterCount == 0 &&
                    it.returnType == Any::class.java
            } ?: return@tryDerive false
            s = s.copy(basicStateVmDataMethod = mtd.name)
            true
        }

        // QR: CaptureActivity -> captureQrHandleMethod
        tryDerive("captureQrHandleMethod") {
            val captureCls = loadClass(cl, OppoHostContract.CAPTURE_ACTIVITY) ?: return@tryDerive false
            val mtd = captureCls.declaredMethods.singleOrNull { m ->
                safeCall {
                    if (m.parameterCount != 1 || m.returnType != Boolean::class.javaPrimitiveType || Modifier.isStatic(m.modifiers)) {
                        return@safeCall false
                    }
                    val p = m.parameterTypes[0]
                    if (p.isPrimitive || p.name.startsWith("android.") || p.name.startsWith("java.")) {
                        return@safeCall false
                    }
                    p.getDeclaredField("a").type == String::class.java &&
                        p.getDeclaredField("b").type == Int::class.javaPrimitiveType
                } == true
            } ?: return@tryDerive false
            s = s.copy(captureQrHandleMethod = mtd.name)
            true
        }

        // Scale: booheeScaleBinder -> bind/search methods
        val binderCls = loadClass(cl, s.booheeScaleBinder)
        val bindableCls = loadClass(cl, OppoHostContract.BINDABLE_SCALE_DEVICE)
        if (binderCls != null && bindableCls != null) {
            tryDerive("booheeBinderBindMethod") {
                val mtd = binderCls.declaredMethods.singleOrNull {
                    safeCall { it.parameterCount == 3 && it.parameterTypes[0] == bindableCls } == true
                } ?: return@tryDerive false
                s = s.copy(booheeBinderBindMethod = mtd.name)
                true
            }
            val fn0Cls = loadClass(cl, "kotlin.jvm.functions.Function0")
            if (fn0Cls != null) {
                tryDerive("booheeBinderSearchMethod") {
                    val mtd = binderCls.declaredMethods.singleOrNull {
                        safeCall { it.parameterCount == 3 && it.parameterTypes[1] == fn0Cls } == true
                    } ?: return@tryDerive false
                    s = s.copy(booheeBinderSearchMethod = mtd.name)
                    true
                }
            }
        }

        // Scale: bhDeviceManager -> bindCallbackAdapter & bindCallbackSuccessMethod
        val bhMgrCls = loadClass(cl, s.bhDeviceManager)
        if (bhMgrCls != null && bindableCls != null) {
            tryDerive("bindCallbackAdapter") {
                val found = bhMgrCls.declaredFields
                    .mapNotNull { fld ->
                        safeCall {
                            val type = fld.type
                            if (type.isPrimitive || type.isInterface || type == Any::class.java) return@safeCall null
                            val successMtd = type.declaredMethods.singleOrNull {
                                it.isRealInstanceMethod() &&
                                    it.parameterCount == 1 &&
                                    it.parameterTypes[0] == bindableCls &&
                                    it.returnType == Void.TYPE
                            } ?: return@safeCall null
                            type to successMtd
                        }
                    }
                    .singleOrNull() ?: return@tryDerive false
                s = s.copy(
                    bindCallbackAdapter = found.first.name,
                    bindCallbackSuccessMethod = found.second.name,
                )
                true
            }
        }

        // Scale measure: permHelper -> permCallbackInterface
        val permHelperCls = loadClass(cl, s.permHelper)
        if (permHelperCls != null) {
            tryDerive("permCallbackInterface") {
                val iface = safeCall { permHelperCls.getDeclaredField("c").type }
                    ?.takeIf { it.isInterface }
                    ?: return@tryDerive false
                s = s.copy(permCallbackInterface = iface.name)
                true
            }
        }

        return s.copy(matchedSymbols = matched, missingSymbols = missing)
    }

    private inline fun <T> safeCall(block: () -> T): T? = try {
        block()
    } catch (err: Throwable) {
        if (err is VirtualMachineError) throw err
        null
    }

    private fun Method.isRealInstanceMethod(): Boolean =
        !Modifier.isStatic(modifiers) && !isSynthetic && !isBridge

    private fun countLiveDataGetters(clazz: Class<*>, mutableLiveDataCls: Class<*>): Int =
        clazz.declaredMethods.count {
            it.parameterCount == 0 && mutableLiveDataCls.isAssignableFrom(it.returnType)
        }

    private fun hasZeroArgStringMethod(clazz: Class<*>, name: String): Boolean =
        clazz.declaredMethods.any {
            it.name == name && it.parameterCount == 0 && it.returnType == String::class.java
        }

    private fun loadClass(cl: ClassLoader, name: String): Class<*>? =
        safeCall { Class.forName(name, false, cl) }

    private fun writeCacheAtomically(target: File, content: String) {
        var tmp: File? = null
        try {
            val parent = target.parentFile ?: return
            if (!parent.exists() && !parent.mkdirs()) return
            val pid = safeCall { Process.myPid() } ?: 0
            tmp = File.createTempFile("${target.name}.$pid.", ".tmp", parent)
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                BridgeLog.e("failed to atomically rename host contract cache: ${target.name}")
            }
        } catch (err: Throwable) {
            if (err is VirtualMachineError) throw err
            BridgeLog.e("failed to write host contract cache", err)
        } finally {
            safeCall { tmp?.takeIf { it.exists() }?.delete() }
        }
    }
}
