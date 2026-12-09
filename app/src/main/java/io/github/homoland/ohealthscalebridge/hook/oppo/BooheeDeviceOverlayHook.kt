package io.github.homoland.ohealthscalebridge.hook.oppo

import android.content.Context
import io.github.homoland.ohealthscalebridge.BridgeLog
import io.github.homoland.ohealthscalebridge.device.DeviceRegistry
import io.github.homoland.ohealthscalebridge.hook.XposedApi
import io.github.homoland.ohealthscalebridge.store.BridgeBindingStore

object BooheeDeviceOverlayHook {
    fun install(cl: ClassLoader) {
        val converter = XposedApi.findClass(cl, OppoHostContract.BOOHEE_DEVICE_CONVERTER)
        XposedApi.hookAfter(converter, "apply") { _, result ->
            val original = result as? List<*> ?: return@hookAfter result
            val context = OppoReflect.context() ?: return@hookAfter result
            val account = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return@hookAfter result
            for (item in original.filterNotNull()) {
                val model = OppoReflect.readString(item, "f", "getModel", "model") ?: continue
                if (DeviceRegistry.byModel(model) != null) {
                    OppoReflect.readString(item, "d", "getMac", "mac")?.let {
                        BridgeBindingStore.add(context, account, it, model)
                    }
                }
            }
            val existing = original.filterNotNull()
                .mapNotNull { OppoReflect.readString(it, "d", "getMac", "mac") }
                .map(BridgeBindingStore::normalize)
                .toSet()
            val items = ArrayList<Any>(original.filterNotNull())
            val factory = OppoObjectFactory(cl)
            for ((mac, model) in BridgeBindingStore.devices(context, account).filterKeys { it !in existing }) {
                items.add(factory.createWeightDevice(mac, DeviceRegistry.byModel(model)?.isConnected(mac) == true, model))
            }
            items
        }

        val tabController = XposedApi.findClass(cl, OppoHostContract.DEVICE_TAB_CONTROLLER)
        XposedApi.hookAll(tabController, "K") { chain ->
            if (chain.args.size != 3) return@hookAll chain.proceed()
            val original = chain.getArg(1) as? List<*> ?: return@hookAll chain.proceed()
            val context = OppoReflect.context() ?: return@hookAll chain.proceed()
            OppoReflect.postMain { AutoMeasureLauncher.ensureRegistered(context) }
            val account = runCatching { OppoAccount.key(cl) }.getOrNull() ?: return@hookAll chain.proceed()
            val updated = overlayUserDevices(cl, context, account, original)
            chain.proceed(arrayOf(chain.getArg(0), updated, chain.getArg(2)))
        }
        BridgeLog.i("device overlay hooks installed (6.11.11)")
    }

    internal fun overlayUserDevices(
        cl: ClassLoader,
        context: Context,
        account: String,
        original: List<*>,
    ): List<Any> {
        val nonNull = original.filterNotNull()
        for (item in nonNull) {
            val model = OppoReflect.readString(item, "getModel", "model") ?: continue
            if (DeviceRegistry.byModel(model) != null) {
                val mac = OppoReflect.readString(item, "getMac", "mac")
                    ?: OppoReflect.readString(item, "getDeviceUniqueId", "deviceUniqueId")
                if (!mac.isNullOrBlank()) BridgeBindingStore.add(context, account, mac, model)
            }
        }
        val existing = HashSet<String>()
        for (item in nonNull) {
            OppoReflect.readString(item, "getMac", "mac")?.takeIf { it.isNotBlank() }?.let {
                existing += BridgeBindingStore.normalize(it)
            }
            OppoReflect.readString(item, "getDeviceUniqueId", "deviceUniqueId")?.takeIf { it.isNotBlank() }?.let {
                existing += BridgeBindingStore.normalize(it)
            }
        }
        val items = ArrayList<Any>(nonNull)
        val factory = OppoObjectFactory(cl)
        var injected = 0
        for ((mac, model) in BridgeBindingStore.devices(context, account).filterKeys { it !in existing }) {
            items.add(factory.createUserDeviceInfo(mac, model))
            injected++
        }
        if (injected > 0) BridgeLog.i("device tab overlay injected $injected bridged scale(s)")
        return items
    }
}
