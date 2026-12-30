package io.github.homoland.ohealthconnect.hook.oppo

import android.app.Activity
import android.content.Context
import android.content.Intent
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.DeviceDriver
import io.github.homoland.ohealthconnect.device.DeviceRegistry
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.store.BridgeBindingStore
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong

object BooheeMeasureHook {
    private val measureStartGen = AtomicLong(0L)
    @Volatile private var lastPreparedAccount: String? = null
    @Volatile private var lastPreparedUserTag: String? = null
    internal fun clearLastPreparedProfile() {
        lastPreparedAccount = null
        lastPreparedUserTag = null
    }

    internal fun canUseHydratedFallback(
        hasHydratedProfile: Boolean,
        account: String,
        userTag: String?,
        lastAccount: String?,
        lastUserTag: String?,
    ): Boolean = hasHydratedProfile &&
        lastAccount == account &&
        (lastUserTag == userTag || (userTag.isNullOrBlank() && lastUserTag.isNullOrBlank()))

    internal fun shouldResetHostStateOnMeasureAbort(
        isCurrentGen: Boolean,
        hasActiveForegroundFlow: Boolean,
    ): Boolean = isCurrentGen && !hasActiveForegroundFlow

    internal fun isPermDeniedMethodResolved(
        snapshot: HostContractSnapshot = OppoHostContract.current,
    ): Boolean = "permCallbackDeniedMethod" !in snapshot.missingSymbols &&
        "dex:permCallbackDeniedMethod" !in snapshot.missingSymbols

    internal fun isPermGrantedMethod(method: Method, deniedMethod: String): Boolean =
        !method.isDefault &&
            method.parameterCount == 0 &&
            method.returnType == Void.TYPE &&
            method.name != deniedMethod

    internal fun isPermGrantedMethod(
        method: Method,
        deniedMethod: String,
        snapshot: HostContractSnapshot,
    ): Boolean = isPermDeniedMethodResolved(snapshot) && isPermGrantedMethod(method, deniedMethod)

    fun install(cl: ClassLoader) {
        if (!isPermDeniedMethodResolved()) {
            BridgeLog.e("skipping BooheeMeasureHook: permCallbackDeniedMethod unresolved in host contract")
            return
        }
        val permHelperClass = XposedApi.findClass(cl, OppoHostContract.PERM_HELPER)
        val permCallbackIface = cl.loadClass(OppoHostContract.PERM_CALLBACK_INTERFACE)
        val activityClass = XposedApi.findClass(cl, OppoHostContract.BODY_FAT_MEASURE_ACTIVITY)
        XposedApi.hookBefore(permHelperClass, "g") { chain ->
            val helper = chain.thisObject ?: return@hookBefore
            val target = OppoReflect.readField(helper, "a") as? Activity ?: return@hookBefore
            if (!activityClass.isInstance(target)) return@hookBefore
            val origCallback = OppoReflect.readField(helper, "c") ?: return@hookBefore
            if (Proxy.isProxyClass(origCallback.javaClass)) return@hookBefore
            if (!isPermDeniedMethodResolved()) {
                BridgeLog.e("skipping BooheeMeasureHook perm callback wrap: permCallbackDeniedMethod unresolved in host contract")
                return@hookBefore
            }
            val deniedMethod = OppoHostContract.PERM_CALLBACK_DENIED_METHOD
            val wrappedCallback = OppoReflect.newProxy(cl, permCallbackIface) { method, args ->
                val isGranted = isPermGrantedMethod(method, deniedMethod, OppoHostContract.current)
                if (isGranted) {
                    val context = OppoReflect.context()
                    val account = runCatching { OppoAccount.key(cl) }.getOrNull()
                    if (context != null && account != null) {
                        val matchedMac = patchMeasureIntent(cl, target, context, account)
                        val matchedModel = matchedMac?.let { BridgeBindingStore.model(context, account, it) }
                        val matchedDriver = matchedModel?.let(DeviceRegistry::byModel)
                        if (matchedMac != null) {
                            measureStartGen.incrementAndGet()
                            matchedDriver?.prepareHandoffToMeasure(matchedMac)
                        }
                    }
                }
                val result = try {
                    method.invoke(origCallback, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
                if (isGranted && !target.isFinishing && !target.isDestroyed) {
                    val vm = OppoReflect.readField(target, "l")
                    val targetMac = vm?.let { OppoReflect.readFieldString(it, "u") }
                    val context = OppoReflect.context()
                    val account = runCatching { OppoAccount.key(cl) }.getOrNull()
                    if (targetMac != null && context != null && account != null) {
                        val model = BridgeBindingStore.model(context, account, targetMac)
                        val driver = model?.let(DeviceRegistry::byModel)
                        if (model != null && driver != null) {
                            val userTag = OppoReflect.readFieldString(vm, "v")
                            val activityRef = WeakReference(target)
                            val vmRef = WeakReference(vm)
                            OppoReflect.postMain {
                                startBridgeMeasure(
                                    cl = cl,
                                    context = context,
                                    account = account,
                                    mac = targetMac,
                                    userTag = userTag,
                                    model = model,
                                    driver = driver,
                                    activityRef = activityRef,
                                    vmRef = vmRef,
                                )
                            }
                        }
                    }
                }
                result
            }
            OppoReflect.set(helper, "c", wrappedCallback)
        }
        HookInstallState.measure = true
    }

    private fun patchMeasureIntent(cl: ClassLoader, activity: Any, context: Context, account: String): String? {
        val bound = BridgeBindingStore.devices(context, account)
        if (bound.isEmpty()) return null
        val intent = OppoReflect.call(activity, "getIntent") as? Intent ?: return null
        val keys = cl.loadClass(OppoHostContract.SCALE_MODEL_KEYS)
        val keyMac = OppoReflect.readStatic(keys, "BODY_FAT_DEVICE_MAC") as? String ?: "body_fat_device_mac"
        val keyVendor = OppoReflect.readStatic(keys, "BODY_FAT_SCALE_VENDOR") as? String ?: "body_fat_scale_vendor"
        val vendorBoohee = OppoReflect.readStatic(keys, "BODY_FAT_VENDOR_BOOHEE") as? String ?: "boohee"
        val rawMac = intent.getStringExtra(keyMac)
            ?: intent.getStringExtra("mac")
            ?: intent.getStringExtra("device_mac")
        val matchedMac = rawMac?.takeIf { BridgeBindingStore.model(context, account, it) != null }
        if (matchedMac != null) {
            intent.putExtra(keyVendor, vendorBoohee)
            return matchedMac
        } else if (rawMac.isNullOrBlank() && intent.getStringExtra(keyVendor).isNullOrBlank() && bound.size == 1) {
            val singleMac = bound.keys.first()
            intent.putExtra(keyMac, singleMac)
            intent.putExtra(keyVendor, vendorBoohee)
            return singleMac
        }
        return null
    }

    private fun cleanupAbortedMeasure(
        bhManager: Any,
        measureCtrl: Any,
        driver: DeviceDriver,
        mac: String,
        ticket: OppoAfuRuntime.Ticket,
        gen: Long,
    ) {
        ticket.preparing = false
        ticket.active = false
        if (OppoAfuRuntime.measure === ticket) {
            OppoAfuRuntime.measure = null
        }
        if (shouldResetHostStateOnMeasureAbort(measureStartGen.get() == gen, OppoAfuRuntime.hasActiveForegroundFlow())) {
            runCatching { OppoReflect.set(measureCtrl, "b", false) }
            runCatching { OppoReflect.call(bhManager, "g", false) }
            runCatching { driver.releasePendingHandoff(mac) }
        }
    }

    private fun startBridgeMeasure(
        cl: ClassLoader,
        context: Context,
        account: String,
        mac: String,
        userTag: String?,
        model: String,
        driver: DeviceDriver,
        activityRef: WeakReference<Activity>,
        vmRef: WeakReference<Any>,
    ) {
        val activity = activityRef.get()
        if (activity == null || activity.isFinishing || activity.isDestroyed) return
        var listener: Any? = null
        var resolvedBhManager: Any? = null
        var resolvedMeasureCtrl: Any? = null
        var installedTicket: OppoAfuRuntime.Ticket? = null
        var installedGen = 0L
        try {
            vmRef.get()?.let(::disposeMeasureTimeout)
            val bhManager = OppoAfuRuntime.resolveBhDeviceManager(cl)
                ?: error("Boohee device manager missing")
            resolvedBhManager = bhManager
            val measureCtrl = checkNotNull(OppoReflect.readField(bhManager, "v")) { "Boohee measure controller missing" }
            resolvedMeasureCtrl = measureCtrl
            // Cancel delayed native scan/connect timers while keeping native listener & target MAC intact.
            OppoReflect.call(measureCtrl, "a")
            listener = OppoReflect.readField(measureCtrl, "e")
            val dataCallback = checkNotNull(OppoReflect.readField(bhManager, "x")) { "Boohee data callback missing" }

            driver.prepareHandoffToMeasure(mac)
            OppoAfuRuntime.stopAll()
            val coordinator = cl.loadClass(OppoHostContract.KEEP_ALIVE_COORDINATOR).getField("INSTANCE").get(null)!!
            OppoReflect.call(coordinator, "o")
            OppoReflect.call(bhManager, "f", "Scale bridge measure handoff")
            OppoReflect.call(bhManager, "g", true)
            OppoReflect.call(measureCtrl, "a")
            OppoReflect.set(measureCtrl, "b", true)
            if (listener != null) OppoReflect.set(measureCtrl, "e", listener)

            val gen = measureStartGen.incrementAndGet()
            installedGen = gen
            val ticket = OppoAfuRuntime.Ticket(account, mac, model).apply { preparing = true }
            installedTicket = ticket
            OppoAfuRuntime.measure = ticket
            driver.prepareHandoffToMeasure(mac)

            val factory = OppoObjectFactory(cl)
            val body = OppoBodyComposition(cl, factory)
            if (!canUseHydratedFallback(true, account, userTag, lastPreparedAccount, lastPreparedUserTag)) {
                clearLastPreparedProfile()
            }
            body.prepareAsync(bhManager, userTag, forceRefreshProfile = true) { result ->
                if (measureStartGen.get() != gen) {
                    ticket.preparing = false
                    ticket.active = false
                    return@prepareAsync
                }
                if (OppoAfuRuntime.measure !== ticket || !ticket.valid(cl)) {
                    cleanupAbortedMeasure(bhManager, measureCtrl, driver, mac, ticket, gen)
                    return@prepareAsync
                }
                val currentActivity = activityRef.get()
                if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
                    cleanupAbortedMeasure(bhManager, measureCtrl, driver, mac, ticket, gen)
                    return@prepareAsync
                }
                if (result.isSuccess) {
                    lastPreparedAccount = account
                    lastPreparedUserTag = userTag
                } else {
                    val err = result.exceptionOrNull()
                    val useHydratedFallback = canUseHydratedFallback(
                        hasHydratedProfile = body.hasHydratedUserProfile(bhManager),
                        account = account,
                        userTag = userTag,
                        lastAccount = lastPreparedAccount,
                        lastUserTag = lastPreparedUserTag,
                    )
                    if (useHydratedFallback) {
                        BridgeLog.i("bridge measure prepare failed (${err?.message}); continuing with hydrated profile")
                    } else {
                        BridgeLog.e("bridge measure preparation failed", err)
                        cleanupAbortedMeasure(bhManager, measureCtrl, driver, mac, ticket, gen)
                        runCatching {
                            listener?.let { OppoReflect.callFirst(it, listOf(OppoHostContract.BOOHEE_MEASURE_ERROR_METHOD), err?.message ?: "measure failed") }
                        }
                        return@prepareAsync
                    }
                }
                try {
                    val bhDevice = factory.createBhDevice(mac, model)
                    ticket.preparing = false
                    if (driver.hasPendingHandoff(mac)) {
                        driver.prepareHandoffToMeasure(mac)
                    }

                    driver.measure(
                        context,
                        mac,
                        body.currentUserProfile(bhManager),
                        { kg ->
                            if (ticket.valid(cl)) {
                                OppoReflect.postMain { vmRef.get()?.let(::disposeMeasureTimeout) }
                                runCatching {
                                    val processScale = factory.createProcessScaleModel(bhDevice, kg)
                                    OppoReflect.call(dataCallback, "monitorProcessData", bhDevice, processScale)
                                }.onFailure { err ->
                                    BridgeLog.e("bridge measure live callback failed", err)
                                }
                            }
                        },
                        { record ->
                            if (ticket.valid(cl)) {
                                try {
                                    val scale = body.buildScaleModel(bhManager, mac, record, history = false, deviceModel = model)
                                    OppoReflect.set(bhManager, "n", true)
                                    OppoReflect.set(measureCtrl, "b", true)
                                    OppoReflect.call(dataCallback, "monitorLockData", bhDevice, scale)
                                } catch (err: Exception) {
                                    BridgeLog.e("bridge measure final callback failed", err)
                                    runCatching {
                                        listener?.let { OppoReflect.callFirst(it, listOf(OppoHostContract.BOOHEE_MEASURE_ERROR_METHOD), err.message ?: "measure failed") }
                                    }
                                } finally {
                                    ticket.active = false
                                    if (OppoAfuRuntime.measure === ticket) OppoAfuRuntime.measure = null
                                }
                            }
                        },
                        { record ->
                            if (ticket.valid(cl)) {
                                runCatching {
                                    body.importHistory(bhManager, mac, record, deviceModel = model)
                                }.onFailure { err ->
                                    BridgeLog.e("bridge measure history callback failed", err)
                                }
                            }
                        },
                        { error ->
                            if (ticket.valid(cl)) {
                                try {
                                    listener?.let { OppoReflect.callFirst(it, listOf(OppoHostContract.BOOHEE_MEASURE_ERROR_METHOD), error.message ?: "measure failed") }
                                } catch (err: Exception) {
                                    BridgeLog.e("bridge measure error callback failed", err)
                                } finally {
                                    ticket.active = false
                                    if (OppoAfuRuntime.measure === ticket) OppoAfuRuntime.measure = null
                                }
                            }
                        },
                    )
                } catch (error: Exception) {
                    cleanupAbortedMeasure(bhManager, measureCtrl, driver, mac, ticket, gen)
                    BridgeLog.e("bridge measure preparation failed", error)
                    runCatching {
                        listener?.let { OppoReflect.callFirst(it, listOf(OppoHostContract.BOOHEE_MEASURE_ERROR_METHOD), error.message ?: "measure failed") }
                    }
                }
            }
        } catch (error: Exception) {
            val ticket = installedTicket
            val bhManager = resolvedBhManager
            val measureCtrl = resolvedMeasureCtrl
            if (ticket != null && bhManager != null && measureCtrl != null) {
                cleanupAbortedMeasure(bhManager, measureCtrl, driver, mac, ticket, installedGen)
            } else {
                OppoAfuRuntime.stopMeasure()
            }
            BridgeLog.e("bridge measure preparation failed", error)
            runCatching {
                listener?.let { OppoReflect.callFirst(it, listOf(OppoHostContract.BOOHEE_MEASURE_ERROR_METHOD), error.message ?: "measure failed") }
            }
        }
    }

    private fun disposeMeasureTimeout(vm: Any) {
        runCatching {
            val disposable = OppoReflect.readField(vm, "o")
            if (disposable != null) {
                OppoReflect.call(disposable, "dispose")
                OppoReflect.set(vm, "o", null)
            }
        }
    }
}
