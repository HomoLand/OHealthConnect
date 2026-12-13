package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import io.github.homoland.ohealthconnect.hook.XposedApi

object ProductCatalogHook {
    private val known = setOf("3102", "3105", "3107", "3501", "3504", "GBF-2008-BF1")

    fun install(cl: ClassLoader) {
        check(HookInstallState.coreReady)
        val lambdaClass = XposedApi.findClass(cl, OppoHostContract.PRODUCT_CATEGORY_LAMBDA)
        val categoryClass = XposedApi.findClass(cl, OppoHostContract.PRODUCT_CATEGORY)
        val fragmentClass = XposedApi.findClass(cl, OppoHostContract.PRODUCT_CATEGORY_FRAGMENT)
        XposedApi.hookBefore(lambdaClass, "invoke") { chain ->
            val receiver = chain.thisObject ?: return@hookBefore
            val mode = (OppoReflect.readField(receiver, "i") as? Number)?.toInt() ?: return@hookBefore
            if (mode != 1) return@hookBefore
            val category = OppoReflect.readField(receiver, "j") ?: return@hookBefore
            val fragment = OppoReflect.readField(receiver, "k") ?: return@hookBefore
            if (!categoryClass.isInstance(category) || !fragmentClass.isInstance(fragment)) return@hookBefore
            runCatching {
                inject(category, cl)
            }.onFailure { err ->
                if (err is VirtualMachineError) throw err
                BridgeLog.e("product catalog inject failed", err)
            }
        }
        HookInstallState.catalog = true
        BridgeLog.i("product catalog hook installed (6.11.11)")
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
        OppoReflect.set(category, "modelList", replacement)
        val injected = replacement.size - original.size
        if (injected > 0) BridgeLog.i("product catalog injected $injected bridged scales")
    }

    private fun modelOf(product: Any) = OppoReflect.readString(product, "getModel", "model")
}
