package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels

class OppoObjectFactory(private val classLoader: ClassLoader) {
    fun createBhDevice(mac: String, model: String = BridgeConstants.AFU_MODEL): Any {
        val clazz = classLoader.loadClass(BH_DEVICE_MODEL)
        val raw = clazz.getConstructor(String::class.java, String::class.java).newInstance(mac, model)
        val displayName = XiaomiModels.spec(model)?.displayName
            ?: XiaomiModels.names[model]
            ?: BridgeConstants.AFU_DISPLAY_NAME
        OppoReflect.call(raw, "setDeviceId", model)
        OppoReflect.call(raw, "setDeviceMac", mac)
        OppoReflect.call(raw, "setDeviceModel", model)
        OppoReflect.call(raw, "setDeviceName", displayName)
        if (XiaomiModels.isEightElectrode(model)) {
            runCatching {
                val scaleTypeClass = classLoader.loadClass(OppoHostContract.BH_SCALE_TYPE)
                val eightType = scaleTypeClass.getField("BHScaleType_eight_bodyFat").get(null)
                OppoReflect.call(raw, "setDeviceType", eightType)
            }
        }
        // The SDK algorithm's connect flag also sends B3 to the global Boohee transport.
        // The OPPO route uses BindableScaleDevice.isConnectScale, independently of this flag.
        OppoReflect.set(raw, "isConnectScale", false)
        return raw
    }

    fun createProcessScaleModel(bhDevice: Any, weightKg: Double): Any {
        val scale = classLoader.loadClass(BH_SCALE_MODEL).getConstructor().newInstance()
        OppoReflect.call(scale, "setWeight", weightKg.toFloat())
        OppoReflect.call(scale, "setSecond", System.currentTimeMillis() / 1000L)
        OppoReflect.call(scale, "setHistory", false)
        OppoReflect.call(scale, "setLockData", false)
        OppoReflect.call(scale, "setDeviceModel", bhDevice)
        return scale
    }

    fun createBindable(mac: String, model: String = BridgeConstants.AFU_MODEL): Any {
        val vendorClass = classLoader.loadClass(SCALE_VENDOR)
        val boohee = vendorClass.getField("BOOHEE").get(null)
        val bindableName = XiaomiModels.spec(model)?.displayName
            ?: XiaomiModels.names[model]
            ?: BridgeConstants.AFU_DISPLAY_NAME
        return classLoader.loadClass(BINDABLE_SCALE_DEVICE).getConstructor(
            vendorClass,
            String::class.java,
            String::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType,
            Any::class.java,
        ).newInstance(
            boohee,
            mac,
            bindableName,
            model,
            true,
            createBhDevice(mac, model),
        )
    }

    fun createWeightDevice(mac: String, connected: Boolean, model: String = BridgeConstants.AFU_MODEL): Any {
        val spec = XiaomiModels.spec(model)
        val displayName = spec?.displayName ?: BridgeConstants.AFU_DISPLAY_NAME
        val manufacturer = if (spec != null) "小米" else "薄荷健康"
        val item = classLoader.loadClass(OppoHostContract.WEIGHT_DEVICE_INFO).getConstructor().newInstance()
        OppoReflect.call(item, "k", displayName)
        OppoReflect.call(item, "m", mac)
        OppoReflect.call(item, "n", mac)
        OppoReflect.call(item, "o", mac)
        OppoReflect.call(item, "i", true)
        OppoReflect.set(item, "m", connected)
        OppoReflect.call(item, "q", model)
        OppoReflect.call(item, "l", 100)
        OppoReflect.call(item, "p", manufacturer)
        return item
    }

    fun createUserDeviceInfo(mac: String, model: String = BridgeConstants.AFU_MODEL): Any {
        val spec = XiaomiModels.spec(model)
        val displayName = spec?.displayName ?: BridgeConstants.AFU_DISPLAY_NAME
        val manufacturer = if (spec != null) "小米" else "薄荷健康"
        val item = classLoader.loadClass(OppoHostContract.USER_DEVICE_INFO).getConstructor().newInstance()
        OppoReflect.call(item, "setDeviceType", 100)
        OppoReflect.call(item, "setModel", model)
        OppoReflect.call(item, "setMac", mac)
        OppoReflect.call(item, "setDeviceUniqueId", mac)
        OppoReflect.call(item, "setDeviceName", displayName)
        OppoReflect.call(item, "setDeviceMarketName", displayName)
        OppoReflect.call(item, "setManufacturer", manufacturer)
        return item
    }

    companion object {
        const val BH_DEVICE_MODEL = OppoHostContract.BH_DEVICE_MODEL
        const val BH_SCALE_MODEL = OppoHostContract.BH_SCALE_MODEL
        const val BH_USER_MODEL = OppoHostContract.BH_USER_MODEL
        const val BH_SCALE_MANAGER = OppoHostContract.BH_SCALE_MANAGER
        const val BINDABLE_SCALE_DEVICE = OppoHostContract.BINDABLE_SCALE_DEVICE
        const val SCALE_VENDOR = OppoHostContract.SCALE_VENDOR
    }
}
