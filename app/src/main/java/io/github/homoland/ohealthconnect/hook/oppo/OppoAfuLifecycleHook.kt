package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.store.BridgeBindingStore
import io.github.homoland.ohealthconnect.store.HostCredentialCache
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Executors

internal object OppoAfuLifecycleHook {
    private val ipcExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OHB-Scale-Unbind").apply { isDaemon = true }
    }
    fun install(cl: ClassLoader) {
        val binder = XposedApi.findClass(cl, OppoHostContract.BOOHEE_SCALE_BINDER)
        for (name in listOf("stopSearch", "c", "release")) {
            XposedApi.hookBefore(binder, name) { chain ->
                val target = chain.thisObject ?: return@hookBefore
                OppoReflect.postMain { OppoAfuRuntime.scans.remove(target)?.cancel() }
            }
        }
        XposedApi.hookBefore(binder, "b") {
            val current = OppoAfuRuntime.bind ?: return@hookBefore
            OppoReflect.postMain { if (OppoAfuRuntime.bind === current) OppoAfuRuntime.stopBind() }
        }
        XposedApi.hookBefore(binder, "release") {
            val current = OppoAfuRuntime.bind ?: return@hookBefore
            OppoReflect.postMain { if (OppoAfuRuntime.bind === current) OppoAfuRuntime.stopBind() }
        }

        val manager = XposedApi.findClass(cl, OppoHostContract.BH_DEVICE_MANAGER)
        XposedApi.hookBefore(manager, "q") {
            val current = OppoAfuRuntime.measure ?: return@hookBefore
            OppoReflect.postMain { if (OppoAfuRuntime.measure === current) OppoAfuRuntime.stopMeasure() }
        }
        XposedApi.hookBefore(manager, "g") {
            val current = OppoAfuRuntime.bind ?: return@hookBefore
            OppoReflect.postMain { if (OppoAfuRuntime.bind === current) OppoAfuRuntime.stopBind() }
        }

        val coordinator = XposedApi.findClass(cl, OppoHostContract.KEEP_ALIVE_COORDINATOR)
        XposedApi.hookBefore(coordinator, "q") { chain ->
            val mac = chain.args.firstOrNull() as? String ?: return@hookBefore
            OppoReflect.postMain { remove(cl, mac) }
        }

        val gateway = XposedApi.findClass(cl, OppoHostContract.ACCOUNT_GATEWAY)
        val observed = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        XposedApi.hookAfter(gateway, "p") { _, account ->
            if (account == null) return@hookAfter null
            synchronized(observed) {
                if (observed.add(account)) {
                    val listenerType = cl.loadClass(OppoHostContract.LOGIN_LISTENER)
                    val listener = Proxy.newProxyInstance(cl, arrayOf(listenerType)) { proxy, method, args ->
                        when (method.name) {
                            "onLoginSuccess", "onLogout" -> {
                                OppoReflect.postMain { OppoAfuRuntime.stopAll() }
                                null
                            }
                            "hashCode" -> System.identityHashCode(proxy)
                            "equals" -> proxy === args?.firstOrNull()
                            "toString" -> "ScaleBridge account lifecycle listener"
                            else -> null
                        }
                    }
                    OppoReflect.call(account, "e", listener)
                }
            }
            account
        }
        HookInstallState.lifecycle = true
    }

    private fun remove(cl: ClassLoader, mac: String) {
        val context = OppoReflect.context() ?: return
        val account = try { OppoAccount.key(cl) } catch (_: Exception) { return }
        val model = BridgeBindingStore.model(context, account, mac) ?: return
        BooheeDeviceOverlayHook.markUnbound(account, mac)
        runCatching { HostCredentialCache.remove(context, account, mac) }
        OppoAfuRuntime.stopAll()
        BridgeBindingStore.remove(context, account, mac)
        if (XiaomiModels.needsKey(model)) {
            val appCtx = context.applicationContext ?: context
            ipcExecutor.execute {
                runCatching {
                    io.github.homoland.ohealthconnect.xiaomi.MiHomeBridgeClient.remove(appCtx, account, mac)
                }
            }
        }
    }
}
