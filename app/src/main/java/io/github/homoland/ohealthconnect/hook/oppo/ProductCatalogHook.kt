package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthconnect.hook.XposedApi

/**
 * Injects bridged scales into OPPO Health's product catalog by mutating `ProductCategoryRsp.modelsList`
 * directly before `ProductCategorFragment.b0(PreferenceScreen)` builds preferences.
 * Eliminates any dependency on R8-merged synthetic lambda classes or case tags.
 */
object ProductCatalogHook {
    private val known = setOf("3102", "3105", "3107", "3501", "3504", "GBF-2008-BF1")

    fun install(cl: ClassLoader) {
        check(HookInstallState.coreReady)
        val fragmentClass = XposedApi.findClass(cl, OppoHostContract.PRODUCT_CATEGORY_FRAGMENT)
        XposedApi.hookBefore(fragmentClass, "b0") { chain ->
            val fragment = chain.thisObject ?: return@hookBefore
            runCatching {
                val vm = OppoReflect.call(fragment, "U") ?: return@runCatching
                val rsp = OppoReflect.call(vm, OppoHostContract.BASIC_STATE_VM_DATA_METHOD) ?: return@runCatching
                val modelsList = OppoReflect.readField(rsp, "modelsList") as? List<*> ?: return@runCatching
                for (category in modelsList) {
                    if (category != null) {
                        inject(category, cl)
                    }
                }
            }.onFailure { err ->
                if (err is VirtualMachineError) throw err
                BridgeLog.e("product catalog inject failed", err)
            }
        }
        HookInstallState.catalog = true
        BridgeLog.i("product catalog hook installed (${OppoHostContract.current.profileId})")
    }

    private fun inject(category: Any, cl: ClassLoader) {
        val original = (OppoReflect.read(category, "getModelList", "modelList") as? List<*>)
            ?.filterNotNull()
            ?: return
        val template = original.firstOrNull { modelOf(it) in known } ?: return
        val fallbackImageUrl = OppoReflect.read(template, "getImageUrl", "imageUrl")
        val existing = original.map(::modelOf).toSet()
        val replacement = ArrayList(original)
        val productClass = cl.loadClass(OppoHostContract.PRODUCT)

        fun buildProduct(model: String, name: String, slogan: String, iconUrl: String?): Any {
            val product = productClass.getConstructor().newInstance()
            OppoReflect.set(product, "deviceType", (OppoReflect.read(template, "getDeviceType", "deviceType") as? Number)?.toInt() ?: 0)
            OppoReflect.set(product, "deviceName", name)
            OppoReflect.set(product, "model", model)
            OppoReflect.set(product, "thirdPartyModel", model)
            OppoReflect.set(product, "slogan", slogan)
            OppoReflect.set(product, "imageUrl", iconUrl ?: fallbackImageUrl)
            runCatching { OppoReflect.set(product, "imageList", emptyList<Any>()) }
                .onFailure { if (it is VirtualMachineError) throw it }
            return product
        }

        if (BridgeConstants.AFU_MODEL !in existing) {
            replacement += buildProduct(
                BridgeConstants.AFU_MODEL,
                BridgeConstants.AFU_DISPLAY_NAME,
                "蓝牙体脂秤，测脂与历史同步",
                null,
            )
        }
        for (spec in XiaomiModels.specs) {
            if (spec.model in existing) continue
            replacement += buildProduct(spec.model, spec.displayName, spec.subtitle, spec.iconUrl)
        }
        val injected = replacement.size - original.size
        if (injected > 0) {
            OppoReflect.set(category, "modelList", replacement)
            BridgeLog.i("product catalog injected $injected bridged scales")
        }
    }

    private fun modelOf(product: Any) = OppoReflect.readString(product, "getModel", "model")
}
