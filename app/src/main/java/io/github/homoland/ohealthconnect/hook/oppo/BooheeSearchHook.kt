package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.DeviceRegistry
import io.github.homoland.ohealthconnect.hook.XposedApi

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
            val bindRef = AutoMeasureLauncher.activeBindActivity()
            OppoReflect.postMain {
                val bindAct = bindRef?.get()
                if ((bindAct != null && (bindAct.isFinishing || bindAct.isDestroyed)) ||
                    AutoMeasureLauncher.isBindActivityDead()
                ) {
                    return@postMain
                }
                var ticket: OppoAfuRuntime.Ticket? = null
                try {
                    val context = checkNotNull(OppoReflect.context()) { "OPPO context unavailable" }
                    OppoAfuRuntime.stopAll()
                    val manager = checkNotNull(OppoReflect.readField(binder, "d", "manager"))
                    BooheeBindHook.pauseNative(cl, manager)
                    val created = OppoAfuRuntime.Ticket(OppoAccount.key(cl), model = model)
                    ticket = created
                    OppoAfuRuntime.scans[binder] = created
                    fun finish(action: () -> Unit) {
                        try {
                            if (created.valid(cl)) action()
                        } catch (err: Throwable) {
                            if (err is VirtualMachineError) throw err
                            BridgeLog.e("bridge scan callback failed", err)
                        } finally {
                            created.active = false
                            created.cancelScan = null
                            if (OppoAfuRuntime.scans[binder] === created) OppoAfuRuntime.scans.remove(binder)
                        }
                    }
                    created.cancelScan = driver.scan(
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
                    ticket?.let {
                        it.active = false
                        it.cancelScan = null
                        if (OppoAfuRuntime.scans[binder] === it) OppoAfuRuntime.scans.remove(binder)
                    }
                    BridgeLog.e("bridge scan failed", error)
                    runCatching { OppoReflect.callFirst(onError, listOf("invoke"), error) }
                }
            }
            null
        }
        HookInstallState.scan = true
    }
}
