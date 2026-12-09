package io.github.homoland.ohealthscalebridge.hook.oppo

import io.github.homoland.ohealthscalebridge.BridgeLog
import io.github.homoland.ohealthscalebridge.device.DeviceRegistry
import io.github.homoland.ohealthscalebridge.hook.XposedApi
import io.github.homoland.ohealthscalebridge.store.BridgeBindingStore

object BooheeBindHook {
    fun install(cl: ClassLoader) {
        val binderClass = XposedApi.findClass(cl, OppoHostContract.BOOHEE_SCALE_BINDER)
        XposedApi.hookAll(binderClass, "d") { chain ->
            val args = chain.args
            if (args.size != 3) return@hookAll chain.proceed()
            val binder = chain.thisObject ?: return@hookAll chain.proceed()
            val device = args[0] ?: return@hookAll chain.proceed()
            val model = OppoReflect.readString(device, "getModel", "model")
            val driver = model?.let(DeviceRegistry::byModel) ?: return@hookAll chain.proceed()
            val onSuccess = args[1]
            val onFail = args[2]
            OppoReflect.postMain {
                try {
                    val context = checkNotNull(OppoReflect.context()) { "OPPO context unavailable" }
                    val mac = checkNotNull(OppoReflect.readString(device, "getMac", "mac"))
                    val manager = checkNotNull(OppoReflect.readField(binder, "d", "manager"))
                    OppoAfuRuntime.stopAll()
                    pauseNative(cl, manager)
                    val ticket = OppoAfuRuntime.Ticket(OppoAccount.key(cl), mac, model)
                    OppoAfuRuntime.bind = ticket
                    driver.verifyForBind(
                        context,
                        mac,
                        {
                            if (ticket.valid(cl)) {
                                try {
                                    OppoReflect.call(manager, "j", mac)
                                    BridgeBindingStore.add(context, ticket.account, mac, model)
                                    notifyBindSuccess(cl, binder, device, onSuccess, onFail)
                                } catch (error: Exception) {
                                    BridgeLog.e("bridge bind callback failed", error)
                                    OppoReflect.callFirst(onFail, listOf("invoke"), error.message ?: "bind callback failed")
                                } finally {
                                    ticket.active = false
                                    if (OppoAfuRuntime.bind === ticket) OppoAfuRuntime.bind = null
                                }
                            }
                        },
                        { error ->
                            if (ticket.valid(cl)) {
                                ticket.active = false
                                if (OppoAfuRuntime.bind === ticket) OppoAfuRuntime.bind = null
                                OppoReflect.callFirst(onFail, listOf("invoke"), error.message ?: "bind failed")
                            }
                        },
                    )
                } catch (error: Exception) {
                    BridgeLog.e("bridge bind failed", error)
                    OppoReflect.callFirst(onFail, listOf("invoke"), error.message ?: "bind failed")
                }
            }
            null
        }
        HookInstallState.bind = true
    }

    private fun notifyBindSuccess(cl: ClassLoader, binder: Any, device: Any, onSuccess: Any, onFail: Any) {
        val adapter = runCatching {
            val clazz = cl.loadClass(OppoHostContract.BIND_CALLBACK_ADAPTER)
            val ctor = clazz.getConstructor(
                Any::class.java,
                Any::class.java,
                Any::class.java,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            ctor.newInstance(binder, onSuccess, onFail, false, 6)
        }.getOrNull()
        if (adapter != null) {
            OppoReflect.call(adapter, "J0", device)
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
