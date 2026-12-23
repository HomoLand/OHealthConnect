package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.DeviceRegistry
import io.github.homoland.ohealthconnect.hook.XposedApi

object ScaleRoutingHook {
    fun install(cl: ClassLoader) {
        val vendor = XposedApi.findClass(cl, OppoHostContract.SCALE_VENDOR)
        val booheeVendor = vendor.getField("BOOHEE").get(null)
        hookBoolean(vendor, "isBooheeModel", true)
        hookBoolean(vendor, "isBooheeConnectModel", true)
        hookBoolean(vendor, "isBooheeBroadcastModel", false)
        XposedApi.hookAll(vendor, "fromModel") { chain ->
            if (isBridged(chain.args.firstOrNull())) booheeVendor else chain.proceed()
        }

        // In 6.13.3 many callers invoke gq.a.a(model, BODY_FAT_MODELS_BOOHEE*) directly.
        val keys = XposedApi.findClass(cl, OppoHostContract.SCALE_MODEL_KEYS)
        val modelsAll = OppoReflect.readStatic(keys, "BODY_FAT_MODELS_BOOHEE") as? Array<*>
        val modelsConnect = OppoReflect.readStatic(keys, "BODY_FAT_MODELS_BOOHEE_CONNECT") as? Array<*>
        val modelsBroadcast = OppoReflect.readStatic(keys, "BODY_FAT_MODELS_BOOHEE_BROADCAST") as? Array<*>
        XposedApi.hookAll(keys, "a") { chain ->
            if (isBridged(chain.args.getOrNull(0))) {
                val list = chain.args.getOrNull(1)
                when {
                    list === modelsAll || list === modelsConnect -> return@hookAll true
                    list === modelsBroadcast -> return@hookAll false
                }
            }
            chain.proceed()
        }
        XposedApi.hookAll(keys, "b") { chain ->
            if (isBridged(chain.args.getOrNull(0))) "boohee" else chain.proceed()
        }

        HookInstallState.routing = true
        BridgeLog.i("routing hooks installed (${OppoHostContract.current.profileId}): bridged scales -> BOOHEE/CONNECT")
    }

    private fun hookBoolean(clazz: Class<*>, name: String, result: Boolean) {
        XposedApi.hookAll(clazz, name) { chain ->
            if (isBridged(chain.args.firstOrNull())) result else chain.proceed()
        }
    }

    private fun isBridged(value: Any?) = DeviceRegistry.byModel(value as? String) != null
}
