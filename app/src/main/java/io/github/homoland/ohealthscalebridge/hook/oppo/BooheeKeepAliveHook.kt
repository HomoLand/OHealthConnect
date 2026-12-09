package io.github.homoland.ohealthscalebridge.hook.oppo

import android.content.Context
import android.os.Looper
import io.github.homoland.ohealthscalebridge.BridgeLog
import io.github.homoland.ohealthscalebridge.device.DeviceDriver
import io.github.homoland.ohealthscalebridge.device.DeviceRegistry
import io.github.homoland.ohealthscalebridge.device.HistoryDeviceDriver
import io.github.homoland.ohealthscalebridge.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthscalebridge.device.xiaomi.XiaomiMs3001Driver
import io.github.homoland.ohealthscalebridge.hook.XposedApi
import io.github.homoland.ohealthscalebridge.store.BridgeBindingStore

internal object BooheeKeepAliveHook {
    fun install(cl: ClassLoader) {
        val manager = XposedApi.findClass(cl, OppoHostContract.BH_DEVICE_MANAGER)
        XposedApi.hookAll(manager, "p") { chain ->
            val mac = chain.args.getOrNull(0) as? String
            val context = OppoReflect.context()
            val account = runCatching { OppoAccount.key(cl) }.getOrNull()
            val model = if (mac != null && context != null && account != null) {
                BridgeBindingStore.model(context, account, mac)
            } else {
                null
            }
            val driver = model?.let(DeviceRegistry::byModel)
            if (mac == null || context == null || account == null || driver == null) {
                return@hookAll chain.proceed()
            }
            val target = checkNotNull(chain.thisObject)
            val callback = chain.args.getOrNull(1)
            OppoReflect.postMain {
                startHistory(cl, context, target, account, mac, driver, callback)
            }
            null
        }
        for (name in listOf("f", "c")) {
            XposedApi.hookBefore(manager, name) {
                val current = OppoAfuRuntime.background ?: return@hookBefore
                if (name == "f" && AutoMeasureLauncher.isAppInForeground()) return@hookBefore
                val driver = DeviceRegistry.byModel(current.model)
                if (driver is XiaomiMs3001Driver && current.mac?.let(driver::hasPendingHandoff) == true) {
                    return@hookBefore
                }
                OppoReflect.postMain {
                    if (OppoAfuRuntime.background === current) {
                        if (name == "f" && AutoMeasureLauncher.isAppInForeground()) return@postMain
                        val curDriver = DeviceRegistry.byModel(current.model)
                        if (curDriver is XiaomiMs3001Driver && current.mac?.let(curDriver::hasPendingHandoff) == true) {
                            return@postMain
                        }
                        OppoAfuRuntime.stopBackground()
                    }
                }
            }
        }
        for (name in listOf("h", "i")) {
            XposedApi.hookAll(manager, name) { chain ->
                val mac = chain.args.firstOrNull() as? String
                val context = OppoReflect.context()
                val account = runCatching { OppoAccount.key(cl) }.getOrNull()
                if (mac != null && context != null && account != null && BridgeBindingStore.contains(context, account, mac)) {
                    val model = BridgeBindingStore.model(context, account, mac)
                    return@hookAll model?.let { DeviceRegistry.byModel(it)?.isConnected(mac) } == true
                }
                chain.proceed()
            }
        }
        HookInstallState.keepAlive = true
    }

    internal fun ensureForegroundKeepAlive(cl: ClassLoader, context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            OppoReflect.postMain { ensureForegroundKeepAlive(cl, context) }
            return
        }
        val measure = OppoAfuRuntime.measure
        if (measure != null && measure.mac?.let { DeviceRegistry.byModel(measure.model)?.hasSession(it) } != true) {
            measure.active = false
            OppoAfuRuntime.measure = null
        }
        if (OppoAfuRuntime.measure?.active == true ||
            OppoAfuRuntime.bind?.active == true ||
            OppoAfuRuntime.scans.values.any { it.active }
        ) {
            return
        }
        val account = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return
        val bound = BridgeBindingStore.devices(context, account)
        if (bound.isEmpty()) return
        val candidates = bound.entries.mapNotNull { (mac, model) ->
            val driver = DeviceRegistry.byModel(model) as? HistoryDeviceDriver ?: return@mapNotNull null
            Triple(mac, model, driver)
        }
        val selected = candidates.firstOrNull { it.second == XiaomiModels.MS3001 } ?: candidates.firstOrNull() ?: return
        val (mac, model, driver) = selected
        val current = OppoAfuRuntime.background
        if (current?.active == true &&
            current.account == account &&
            current.model == model &&
            current.mac.equals(mac, ignoreCase = true) &&
            driver.hasSession(mac)
        ) {
            return
        }
        val managerClass = runCatching { cl.loadClass(OppoHostContract.BH_DEVICE_MANAGER) }.getOrNull() ?: return
        val companion = runCatching { managerClass.getField("Companion").get(null) }.getOrNull() ?: return
        val bhManager = runCatching { OppoReflect.call(companion, "a") }.getOrNull() ?: return
        startHistory(cl, context, bhManager, account, mac, driver, onState = null)
    }

    internal fun startHistory(
        cl: ClassLoader,
        context: Context,
        manager: Any,
        account: String,
        mac: String,
        driver: DeviceDriver,
        onState: Any?,
    ) {
        AutoMeasureLauncher.ensureRegistered(context)
        if (try { OppoAccount.key(cl) != account } catch (_: Exception) { true }) return
        fun reportCurrent() {
            onState?.let { OppoReflect.callFirst(it, listOf("invoke"), driver.isConnected(mac)) }
        }
        val measure = OppoAfuRuntime.measure
        if (measure != null && measure.mac?.let { DeviceRegistry.byModel(measure.model)?.hasSession(it) } != true) {
            measure.active = false
            OppoAfuRuntime.measure = null
        }
        if (OppoAfuRuntime.measure?.active == true ||
            OppoAfuRuntime.bind?.active == true ||
            OppoAfuRuntime.scans.values.any { it.active }
        ) {
            reportCurrent()
            return
        }
        if (driver !is HistoryDeviceDriver) {
            OppoAfuRuntime.stopBackground()
            reportCurrent()
            return
        }
        val current = OppoAfuRuntime.background
        if (current?.active == true &&
            current.account == account &&
            current.model == driver.model &&
            current.mac.equals(mac, true) &&
            driver.hasSession(mac)
        ) {
            reportCurrent()
            return
        }
        OppoAfuRuntime.stopBackground()
        val ticket = OppoAfuRuntime.Ticket(account, mac, driver.model)
        var lastState: Boolean? = null
        fun report(connected: Boolean) {
            if (ticket.valid(cl) && lastState != connected) {
                lastState = connected
                onState?.let { OppoReflect.callFirst(it, listOf("invoke"), connected) }
            }
        }
        try {
            // Native stop also cancels our background ticket, so install the new owner afterwards.
            OppoReflect.callFirst(manager, listOf("f", "forceStopKeepAlive"), "Bridge history transport")
            OppoAfuRuntime.background = ticket
            val body = OppoBodyComposition(cl, OppoObjectFactory(cl))
            body.prepare(manager, null)
            driver.receiveHistory(
                context,
                mac,
                body.currentUserProfile(manager),
                { record -> if (ticket.valid(cl)) body.importHistory(manager, mac, record, deviceModel = driver.model) },
                ::report,
                { error ->
                    if (ticket.valid(cl)) {
                        ticket.gaveUp = true
                        BridgeLog.e("Bridge background history failed", error)
                        report(false)
                    }
                },
            )
        } catch (error: Exception) {
            if (ticket.valid(cl)) {
                ticket.gaveUp = true
                BridgeLog.e("Bridge background preparation failed", error)
                report(false)
            }
        }
    }
}
