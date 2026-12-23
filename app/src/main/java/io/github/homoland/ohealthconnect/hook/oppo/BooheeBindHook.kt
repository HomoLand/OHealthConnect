package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.DeviceRegistry
import io.github.homoland.ohealthconnect.hook.XposedApi
import io.github.homoland.ohealthconnect.store.BridgeBindingStore

object BooheeBindHook {
    fun install(cl: ClassLoader) {
        val binderClass = XposedApi.findClass(cl, OppoHostContract.BOOHEE_SCALE_BINDER)
        XposedApi.hookAll(binderClass, OppoHostContract.BOOHEE_BINDER_BIND_METHOD) { chain ->
            val args = chain.args
            if (args.size != 3) return@hookAll chain.proceed()
            val binder = chain.thisObject ?: return@hookAll chain.proceed()
            val device = args[0] ?: return@hookAll chain.proceed()
            val model = OppoReflect.readString(device, "getModel", "model")
            val driver = model?.let(DeviceRegistry::byModel) ?: return@hookAll chain.proceed()
            val onSuccess = args[1]
            val onFail = args[2]
            val bindRef = AutoMeasureLauncher.activeBindActivity()
            OppoReflect.postMain {
                if (AutoMeasureLauncher.shouldAbortBindFlow(bindRef?.get())) {
                    return@postMain
                }
                var ticket: OppoAfuRuntime.Ticket? = null
                try {
                    val context = checkNotNull(OppoReflect.context()) { "OPPO context unavailable" }
                    val mac = checkNotNull(OppoReflect.readString(device, "getMac", "mac"))
                    val manager = checkNotNull(OppoReflect.readField(binder, "d", "manager"))
                    OppoAfuRuntime.stopAll()
                    pauseNative(cl, manager)
                    val created = OppoAfuRuntime.Ticket(OppoAccount.key(cl), mac, model)
                    ticket = created
                    OppoAfuRuntime.bind = created
                    driver.verifyForBind(
                        context,
                        mac,
                        {
                            if (created.valid(cl)) {
                                try {
                                    OppoReflect.call(manager, "j", mac)
                                    BridgeBindingStore.add(context, created.account, mac, model)
                                    BooheeDeviceOverlayHook.clearUnbound(created.account, mac)
                                    notifyBindSuccess(cl, binder, device, onSuccess, onFail)
                                } catch (error: Exception) {
                                    BridgeLog.e("bridge bind callback failed", error)
                                    runCatching {
                                        OppoReflect.callFirst(onFail, listOf("invoke"), error.message ?: "bind callback failed")
                                    }
                                } finally {
                                    created.active = false
                                    if (OppoAfuRuntime.bind === created) OppoAfuRuntime.bind = null
                                }
                            }
                        },
                        { error ->
                            if (created.valid(cl)) {
                                try {
                                    runCatching {
                                        OppoReflect.callFirst(onFail, listOf("invoke"), error.message ?: "bind failed")
                                    }
                                } finally {
                                    created.active = false
                                    if (OppoAfuRuntime.bind === created) OppoAfuRuntime.bind = null
                                }
                            }
                        },
                    )
                } catch (error: Exception) {
                    ticket?.let {
                        it.cancel()
                        if (OppoAfuRuntime.bind === it) OppoAfuRuntime.bind = null
                    }
                    BridgeLog.e("bridge bind failed", error)
                    runCatching {
                        OppoReflect.callFirst(onFail, listOf("invoke"), error.message ?: "bind failed")
                    }
                }
            }
            null
        }
        HookInstallState.bind = true
    }

    private fun notifyBindSuccess(cl: ClassLoader, binder: Any, device: Any, onSuccess: Any, onFail: Any) {
        val adapter = runCatching {
            val clazz = cl.loadClass(OppoHostContract.BIND_CALLBACK_ADAPTER)
            val directCtor = runCatching {
                clazz.getConstructor(
                    Any::class.java,
                    Int::class.javaPrimitiveType,
                    Any::class.java,
                    Any::class.java,
                )
            }.getOrNull()
            if (directCtor != null) {
                directCtor.newInstance(binder, 4, onSuccess, onFail)
            } else {
                OppoReflect.allocateInstance(clazz).also { inst ->
                    OppoReflect.set(inst, "i", 4)
                    OppoReflect.set(inst, "j", binder)
                    OppoReflect.set(inst, "k", onSuccess)
                    OppoReflect.set(inst, "l", onFail)
                }
            }
        }.getOrNull()
        if (adapter != null) {
            OppoReflect.call(adapter, OppoHostContract.BIND_CALLBACK_SUCCESS_METHOD, device)
        } else {
            OppoReflect.call(onSuccess, "invoke", device)
        }
    }

    internal fun pauseNative(cl: ClassLoader, manager: Any) {
        val coordinator = cl.loadClass(OppoHostContract.KEEP_ALIVE_COORDINATOR).getField("INSTANCE").get(null)!!
        OppoReflect.call(coordinator, "o")
        OppoReflect.call(manager, "f", "Scale bridge transport handoff")
        OppoReflect.call(manager, "q")
        OppoReflect.call(manager, "g", true)
    }
}
