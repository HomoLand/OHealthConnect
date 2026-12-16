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

object BooheeMeasureHook {
    fun install(cl: ClassLoader) {
        val callableClass = XposedApi.findClass(cl, OppoHostContract.MEASURE_ENTRY_CALLABLE)
        val activityClass = XposedApi.findClass(cl, OppoHostContract.BODY_FAT_MEASURE_ACTIVITY)
        XposedApi.hookAll(callableClass, "h") { chain ->
            val callable = chain.thisObject
            val target = callable?.let { OppoReflect.readField(it, "j") }
            if (target != null && activityClass.isInstance(target)) {
                val context = OppoReflect.context()
                val account = runCatching { OppoAccount.key(cl) }.getOrNull()
                if (context != null && account != null) {
                    val matchedMac = patchMeasureIntent(cl, target, context, account)
                    val matchedModel = matchedMac?.let { BridgeBindingStore.model(context, account, it) }
                    val matchedDriver = matchedModel?.let(DeviceRegistry::byModel)
                    if (matchedMac != null) {
                        matchedDriver?.prepareHandoffToMeasure(matchedMac)
                    }
                }
            }
            val res = chain.proceed()
            if (target != null && activityClass.isInstance(target)) {
                val vm = OppoReflect.readField(target, "l")
                val targetMac = vm?.let { OppoReflect.readFieldString(it, "u") }
                val context = OppoReflect.context()
                val account = runCatching { OppoAccount.key(cl) }.getOrNull()
                if (targetMac != null && context != null && account != null) {
                    val model = BridgeBindingStore.model(context, account, targetMac)
                    val driver = model?.let(DeviceRegistry::byModel)
                    if (model != null && driver != null) {
                        val userTag = OppoReflect.readFieldString(vm, "v")
                        val activityRef = WeakReference(target as Activity)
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
            res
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
        try {
            vmRef.get()?.let(::disposeMeasureTimeout)
            val bhManager = OppoAfuRuntime.resolveBhDeviceManager(cl)
                ?: error("Boohee device manager missing")
            val measureCtrl = checkNotNull(OppoReflect.readField(bhManager, "v")) { "Boohee measure controller missing" }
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

            val factory = OppoObjectFactory(cl)
            val body = OppoBodyComposition(cl, factory)
            body.prepare(bhManager, userTag)
            val bhDevice = factory.createBhDevice(mac, model)
            val ticket = OppoAfuRuntime.Ticket(account, mac, model)
            OppoAfuRuntime.measure = ticket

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
                                listener?.let { OppoReflect.callFirst(it, listOf("z", "v"), err.message ?: "measure failed") }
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
                            listener?.let { OppoReflect.callFirst(it, listOf("z", "v"), error.message ?: "measure failed") }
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
            OppoAfuRuntime.stopMeasure()
            BridgeLog.e("bridge measure preparation failed", error)
            listener?.let { OppoReflect.callFirst(it, listOf("z", "v"), error.message ?: "measure failed") }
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
