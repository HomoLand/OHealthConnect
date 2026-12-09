package io.github.homoland.ohealthscalebridge.device.xiaomi

enum class AuthSource { NONE, MI_HOME, MI_FITNESS }

data class ScaleSpec(
    val model: String,
    val displayName: String,
    val subtitle: String,
    val badge: String,
    val iconUrl: String?,
    val bigIconUrl: String? = null,
    val cloudModels: Set<String> = emptySet(),
    val bleProductIds: Set<Int> = emptySet(),
    val authSource: AuthSource = AuthSource.NONE,
    val supportedSources: List<AuthSource> = if (authSource == AuthSource.NONE) emptyList() else listOf(authSource),
    val requiresBeaconKey: Boolean = false,
    val isEightElectrode: Boolean = false,
    val supportsEcoCloudHistory: Boolean = false,
    val ecoCloudModel: String? = null,
    val usageSteps: List<String> = emptyList(),
    val limitations: List<String> = emptyList(),
)

object XiaomiModels {
    const val V1 = "XIAOMI-MI-SCALE-V1"
    const val V2 = "XIAOMI-MI-SCALE-V2"
    const val S200 = "XIAOMI-S200"
    const val S400 = "XIAOMI-S400"
    const val S400_PRO = "XIAOMI-S400-PRO"
    const val S800 = "XIAOMI-S800"
    const val MS3001 = "XIAOMI-MS3001"

    private const val ICON_S200 =
        "https://cdn.cnbj1.fds.api.mi-img.com/iotweb-product-center/d3c846824b6786c5b2c903037d9e4856_1704941538855.png"
    private const val ICON_S400 =
        "https://cdn.cnbj1.fds.api.mi-img.com/iotweb-product-center/developer_1706611210505LbLEkZ9V.png"
    private const val ICON_S400_PRO =
        "https://cdn.cnbj1.fds.api.mi-img.com/iotweb-product-center/f05d6334544fd5dcae8032b14fed16ee_1712039367089.png"
    private const val ICON_S800 =
        "https://cdn.cnbj1.fds.api.mi-img.com/iotweb-product-center/83c620f3baeb51bf0d3c51184b56e426_1724404258642.png"
    private const val ICON_MS3001 =
        "https://cdn.cnbj1.fds.api.mi-img.com/iotweb-product-center/76dd5a4e079cd88fc74c4e480f91320f_1654512245753.png"
    private const val ICON_MS3001_BIG =
        "https://cdn.cnbj1.fds.api.mi-img.com/andriod-package/electronic-scale/img/%E5%B0%8F%E7%B1%B3%E5%85%AB%E7%94%B5%E6%9E%81%E7%A7%B0_840x840.webp"

    val specs: List<ScaleSpec> = listOf(
        ScaleSpec(
            model = V1,
            displayName = "小米体重秤（一代）",
            subtitle = "蓝牙体重秤，体重测量与历史同步",
            badge = "标准 BLE",
            iconUrl = ICON_S200,
            usageSteps = listOf(
                "在 OPPO 健康「添加设备」中选择本机型，靠近体重秤并上秤唤醒即可完成绑定。",
                "支持标准蓝牙实时称重与历史记录同步，OPPO 健康位于前台时上秤即可自动弹出测量页。",
            ),
            limitations = listOf(
                "测量范围：仅测量体重，不包含体脂与生物电阻抗。",
                "数据来源：直连读取，无需安装米家或小米运动健康。",
            ),
        ),
        ScaleSpec(
            model = V2,
            displayName = "小米体脂秤（二代）",
            subtitle = "蓝牙体脂秤，体重与身体成分",
            badge = "标准 BLE",
            iconUrl = ICON_S400,
            usageSteps = listOf(
                "在 OPPO 健康「添加设备」中选择本机型，靠近体脂秤并赤脚上秤即可完成绑定。",
                "测量时保持赤脚接触电极片，OPPO 健康位于前台时上秤即可自动弹出测量页。",
            ),
            limitations = listOf(
                "算法说明：身体成分由 OPPO 健康内置算法根据体重与阻抗计算。",
                "数据来源：直连读取，无需安装米家或小米运动健康。",
            ),
        ),
        ScaleSpec(
            model = S200,
            displayName = "米家体重秤 S200",
            subtitle = "蓝牙体重秤，精准体重测量",
            badge = "MiBeacon 加密",
            iconUrl = ICON_S200,
            cloudModels = setOf(
                "yunmai.scales.ms106",
                "xiaomi.scales.ms111",
                "xiaomi.scales.ms112",
                "xiaomi.scales.ms113",
                "xiaomi.scales.ms114",
            ),
            bleProductIds = setOf(0x45C9, 0x4C04, 0x4D36, 0x4DCB),
            authSource = AuthSource.MI_FITNESS,
            supportedSources = listOf(AuthSource.MI_FITNESS, AuthSource.MI_HOME),
            requiresBeaconKey = true,
            usageSteps = listOf(
                "先在「小米运动健康」或「米家」中完成 S200 绑定。",
                "在上方选择对应来源（或「自动」），授权 root 读取 BeaconKey 后返回 OPPO 健康上秤验证。",
                "日常测量时，OPPO 健康位于前台直接上秤即可自动弹出测量页并记录体重。",
            ),
            limitations = listOf(
                "来源差异：小米运动健康支持本地离线读取密钥，米家首次读取需联网拉取密钥。",
                "能力说明：硬件仅测量体重，不包含体脂与阻抗；若重绑设备导致密钥变更，需删除后重新导入。",
            ),
        ),
        ScaleSpec(
            model = S400,
            displayName = "米家体脂秤 S400",
            subtitle = "双频体脂秤，心率与身体成分",
            badge = "MiBeacon 双频",
            iconUrl = ICON_S400,
            cloudModels = setOf(
                "yunmai.scales.ms103",
                "yunmai.scales.ms104",
                "yunmai.scales.ms107",
                "xiaomi.scales.ms115",
            ),
            bleProductIds = setOf(0x30D9, 0x3BD5, 0x48CF),
            authSource = AuthSource.MI_FITNESS,
            supportedSources = listOf(AuthSource.MI_FITNESS, AuthSource.MI_HOME),
            requiresBeaconKey = true,
            usageSteps = listOf(
                "先在「小米运动健康」或「米家」中完成 S400 绑定。",
                "在上方选择对应来源（或「自动」），授权 root 读取 BeaconKey 后赤脚上秤验证。",
                "日常赤脚上秤时，OPPO 健康位于前台会自动弹出测量页，等待体重、心率与阻抗锁定。",
            ),
            limitations = listOf(
                "来源差异：小米运动健康支持本地离线读取密钥，米家首次读取需联网拉取密钥。",
                "能力说明：身体成分由 OPPO 健康内置算法根据体重与 50 kHz 阻抗计算，若重置重绑需重新导入。",
            ),
        ),
        ScaleSpec(
            model = S400_PRO,
            displayName = "米家体脂秤 S400 Pro",
            subtitle = "彩屏双频秤，心率与身体成分",
            badge = "MiBeacon 双频",
            iconUrl = ICON_S400_PRO,
            cloudModels = setOf("xiaomi.scales.ms110", "yunmai.scales.ms110"),
            bleProductIds = setOf(0x4B05, 0x78BD),
            authSource = AuthSource.MI_FITNESS,
            supportedSources = listOf(AuthSource.MI_FITNESS, AuthSource.MI_HOME),
            requiresBeaconKey = true,
            usageSteps = listOf(
                "先在「小米运动健康」或「米家」中完成 S400 Pro 绑定。",
                "在上方选择对应来源（或「自动」），授权 root 读取 BeaconKey 后赤脚上秤验证。",
                "日常赤脚上秤时，OPPO 健康位于前台会自动弹出测量页，自动合并体重、心率与双频阻抗。",
            ),
            limitations = listOf(
                "来源差异：小米运动健康支持本地离线读取密钥，米家首次读取需联网拉取密钥。",
                "能力说明：身体成分由 OPPO 健康内置算法根据体重与 50 kHz 阻抗计算，若重置重绑需重新导入。",
            ),
        ),
        ScaleSpec(
            model = S800,
            displayName = "米家八电极体脂秤 S800",
            subtitle = "八电极体脂秤，节段身体成分",
            badge = "八电极云端同步",
            iconUrl = ICON_S800,
            cloudModels = setOf("xiaomi.scales.ms116", "xiaomi.scales.ms117"),
            bleProductIds = setOf(0x51E2, 0x6CB0),
            authSource = AuthSource.MI_HOME,
            supportedSources = listOf(AuthSource.MI_HOME, AuthSource.MI_FITNESS),
            requiresBeaconKey = true,
            isEightElectrode = true,
            supportsEcoCloudHistory = true,
            ecoCloudModel = "xiaomi.scales.ms116",
            usageSteps = listOf(
                "推荐在「米家」中完成 S800 绑定；仅使用「小米运动健康」也可离线读取蓝牙体重密钥。",
                "在上方选择对应来源（或「自动」），授权 root 读取凭证后赤脚上秤并紧握手柄验证。",
                "日常测量时，OPPO 健康位于前台直接上秤会自动弹出测量页，并在测完后同步云端八电极报告。",
            ),
            limitations = listOf(
                "来源差异：米家来源可同步完整八电极与节段报告，小米运动健康来源仅记录蓝牙体重。",
                "能力说明：蓝牙广播仅含体重，完整八电极报告依赖米家云接口与待认领数据同步。",
            ),
        ),
        ScaleSpec(
            model = MS3001,
            displayName = "小米八电极体脂秤",
            subtitle = "八电极体脂秤，蓝牙直连与节段分析",
            badge = "八电极蓝牙直连",
            iconUrl = ICON_MS3001,
            bigIconUrl = ICON_MS3001_BIG,
            cloudModels = setOf("yunmai.scales.ms3001"),
            bleProductIds = setOf(0x25EE),
            authSource = AuthSource.MI_FITNESS,
            supportedSources = listOf(AuthSource.MI_FITNESS, AuthSource.MI_HOME),
            requiresBeaconKey = false,
            isEightElectrode = true,
            supportsEcoCloudHistory = true,
            ecoCloudModel = "yunmai.scales.ms3001",
            usageSteps = listOf(
                "推荐先在「小米运动健康」中绑定本秤并至少测量或连接一次，以生成本地直连凭证。",
                "在上方选择对应来源（或「自动」），授权 root 读取凭证并完成绑定。",
                "蓝牙直连测量前请关闭小米运动健康后台，OPPO 健康位于前台时上秤即可自动弹出测量页。",
            ),
            limitations = listOf(
                "来源差异：小米运动健康支持蓝牙直连、用户档案同步与本地算脂，米家来源仅同步云端报告。",
                "连接说明：蓝牙直连采用 GATT 保活通道，同一时间仅允许一个应用连接体脂秤。",
            ),
        ),
    )

    private val byModel: Map<String, ScaleSpec> = specs.associateBy { it.model }
    private val byCloudModel: Map<String, ScaleSpec> = buildMap {
        for (spec in specs) {
            for (cloud in spec.cloudModels) put(cloud, spec)
        }
    }

    val names: Map<String, String> = specs.associate { it.model to it.displayName }

    fun spec(model: String?): ScaleSpec? = model?.uppercase(java.util.Locale.ROOT)?.let(byModel::get)
    fun needsKey(model: String) = (spec(model)?.authSource ?: AuthSource.NONE) != AuthSource.NONE
    fun supportsSource(model: String, source: AuthSource): Boolean =
        source in (spec(model)?.supportedSources ?: emptyList())
    fun requiresBeaconKey(model: String) = spec(model)?.requiresBeaconKey == true
    fun isEightElectrode(model: String) = spec(model)?.isEightElectrode == true
    fun supportsEcoCloudHistory(model: String) = spec(model)?.supportsEcoCloudHistory == true
    fun ecoCloudModel(model: String): String? = spec(model)?.ecoCloudModel
    fun cloudModel(cloud: String): String? = byCloudModel[cloud]?.model
}
