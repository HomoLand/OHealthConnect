package io.github.homoland.ohealthconnect.hook.oppo

import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels
import java.util.Locale

internal data class FaqSection(
    val title: String,
    val paragraphs: List<String>,
)

internal object ScaleFaqContent {
    fun buildSections(boundModels: List<String>): List<FaqSection> {
        val uniqueModels = boundModels
            .mapNotNull { it.trim().takeIf(String::isNotEmpty)?.uppercase(Locale.ROOT) }
            .distinct()
        if (uniqueModels.isEmpty()) return emptyList()

        return uniqueModels.mapNotNull { model ->
            tipsForModel(model)?.let { tips ->
                val title = XiaomiModels.spec(model)?.displayName
                    ?: BridgeConstants.AFU_DISPLAY_NAME
                FaqSection("${title}使用提示", tips)
            }
        }
    }

    private fun tipsForModel(model: String): List<String>? = when (model) {
        XiaomiModels.V1 -> listOf(
            "1. OPPO 健康位于前台时直接上秤，即可自动测量并同步离线历史。",
            "2. 硬件仅支持体重测量，无体脂阻抗传感器。",
        )
        XiaomiModels.V2 -> listOf(
            "1. 赤脚踩稳电极片，OPPO 健康位于前台时直接上秤即可自动测量并同步历史。",
            "2. 身体成分由 OPPO 健康内置算法计算，测量前请确认身高与性别准确。",
        )
        XiaomiModels.S200 -> listOf(
            "1. OPPO 健康位于前台时直接上秤即可自动弹出测量页记录体重。",
            "2. 硬件仅支持体重测量；若在小米侧重置重绑导致密钥变更，需删除后重新导入。",
        )
        XiaomiModels.S400, XiaomiModels.S400_PRO -> listOf(
            "1. 赤脚踩稳电极片，OPPO 健康位于前台时直接上秤即可自动测量体重、心率与双频阻抗。",
            "2. 身体成分由 OPPO 健康内置算法计算；若在小米侧重置重绑，需删除后重新导入。",
        )
        XiaomiModels.S800 -> listOf(
            "1. 赤脚上秤并紧握手柄，OPPO 健康位于前台时直接上秤即可自动测量。",
            "2. 蓝牙实时记录体重，完整八电极与节段报告通过米家云同步，也可在“待认领数据”中认领。",
        )
        XiaomiModels.MS3001 -> listOf(
            "1. 蓝牙直连测量前请关闭小米运动健康后台，避免单连接被占用。",
            "2. 赤脚上秤并紧握手柄，OPPO 健康位于前台即可自动测量，身高与性别会自动下发至秤端。",
            "3. 若使用米家来源或离线称重，可在“待认领数据”中认领云端报告。",
        )
        BridgeConstants.AFU_MODEL -> listOf(
            "1. 赤脚踩稳电极片，等待数据锁定并回传。",
            "2. 身体成分由 OPPO 健康内置算法计算，测量前请确认身高与性别准确。",
        )
        else -> null
    }

    fun rewriteNativeFaqText(
        original: String,
        hasBridgedScales: Boolean,
        hasXiaomiScales: Boolean,
    ): String? {
        if (!hasBridgedScales) return null
        var updated = original
        if (updated.contains("上秤测量") && updated.contains("称重")) {
            updated = "4. 打开 OPPO 健康前台后直接上秤，或先在 App 发起“上秤测量”后再称重。"
        }
        if (hasXiaomiScales) {
            for (token in listOf("薄荷健康体脂秤", "薄荷健康體脂磅", "薄荷健康體脂計")) {
                if (updated.contains(token)) {
                    updated = updated.replace(token, "已绑定的体脂秤")
                }
            }
            if (updated.contains("Boohee Health Smart Bodyfat Scale")) {
                updated = updated.replace("Boohee Health Smart Bodyfat Scale", "your paired body fat scale")
            }
        }
        return updated.takeIf { it != original }
    }
}
