package io.github.homoland.ohealthscalebridge.hook.oppo

import io.github.homoland.ohealthscalebridge.BridgeLog
import io.github.homoland.ohealthscalebridge.device.DeviceRegistry
import io.github.homoland.ohealthscalebridge.hook.XposedApi

object BooheeSearchHook {
    private const val SCAN_TIMEOUT_MS = 30_000L

    fun install(cl: ClassLoader) {
        val clazz = XposedApi.findClass(cl, OppoHostContract.BOOHEE_SCALE_BINDER)
        XposedApi.hookAll(clazz, "c") { chain ->
            val args = chain.args
            if (args.size != 3) return@hookAll chain.proceed()
            val binder = chain.thisObject ?: return@hookAll chain.proceed()
            val model = OppoReflect.readFieldString(binder, "g", "targetModel")
            val driver = model?.let(DeviceRegistry::byModel) ?: return@hookAll chain.proceed()
            val onDevice = args[0]
            val onTimeout = args[1]
            val onError = args[2]
            OppoReflect.postMain {
                try {
                    val context = checkNotNull(OppoReflect.context()) { "OPPO context unavailable" }
                    OppoAfuRuntime.stopAll()
                    val manager = checkNotNull(OppoReflect.readField(binder, "d", "manager"))
                    BooheeBindHook.pauseNative(cl, manager)
                    val ticket = OppoAfuRuntime.Ticket(OppoAccount.key(cl), model = model)
                    OppoAfuRuntime.scans[binder] = ticket
                    fun finish(action: () -> Unit) {
                        try {
                            if (ticket.valid(cl)) action()
                        } finally {
                            ticket.active = false
                            ticket.cancelScan = null
                            if (OppoAfuRuntime.scans[binder] === ticket) OppoAfuRuntime.scans.remove(binder)
                        }
                    }
                    ticket.cancelScan = driver.scan(
                        context,
                        SCAN_TIMEOUT_MS,
                        { found ->
                            finish {
                                OppoReflect.call(onDevice, "invoke", OppoObjectFactory(cl).createBindable(found.mac, found.model))
                            }
                        },
                        { finish { OppoReflect.call(onTimeout, "invoke") } },
                        { error -> finish { OppoReflect.call(onError, "invoke", error) } },
                    )
                } catch (error: Exception) {
                    BridgeLog.e("bridge scan failed", error)
                    OppoReflect.callFirst(onError, listOf("invoke"), error)
                }
            }
            null
        }
        HookInstallState.scan = true
    }
}
