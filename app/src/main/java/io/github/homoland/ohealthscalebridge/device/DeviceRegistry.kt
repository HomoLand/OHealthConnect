package io.github.homoland.ohealthscalebridge.device

import io.github.homoland.ohealthscalebridge.BridgeConstants
import io.github.homoland.ohealthscalebridge.device.afu.AfuB1Driver
import io.github.homoland.ohealthscalebridge.device.xiaomi.*
import java.util.Locale

object DeviceRegistry {
    private val drivers: Map<String, DeviceDriver> = listOf(
        AfuB1Driver,
        MiScaleDriver(XiaomiModels.V1),
        MiScaleDriver(XiaomiModels.V2),
        XiaomiBeaconDriver(XiaomiModels.S200),
        XiaomiBeaconDriver(XiaomiModels.S400),
        XiaomiBeaconDriver(XiaomiModels.S400_PRO),
        XiaomiS800Driver(),
        XiaomiMs3001Driver(),
    ).associateBy { it.model }

    fun byModel(model: String?): DeviceDriver? = model?.uppercase(Locale.ROOT)?.let(drivers::get)

    fun afu(): DeviceDriver = requireNotNull(drivers[BridgeConstants.AFU_MODEL])
}
