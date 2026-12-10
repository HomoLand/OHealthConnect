# 技术与开发说明

基于 Kotlin 与 **libxposed API 102** 实现的 OPPO 健康设备桥接与 Health Connect 数据扩展模块（`OHealth Bridge`，包名 `io.github.homoland.ohealthbridge`），当前适配基线为 **OPPO 健康 (`com.heytap.health`) `6.11.11_ef2b993_261127`**。

## 模块结构

```text
OPPO Health (6.11.11)
  |
  v
hook/oppo (libxposed API 102)
  |-- ProductCatalogHook       注入 AFU B1 与 7 款小米秤目录项及图标
  |-- ScaleRoutingHook         接管机型识别、来源列表与 yt.a 路由
  |-- ScaleDisplayHook         对齐设备名称、来源标签，按列表/详情尺寸加载与缓存产品图
  |-- ScaleFaqHook             调整体脂秤常见问题不适用表述并注入已绑定设备使用提示
  |-- HealthConnectHook        增强 OPPO 健康 HC 写入，并通过伴侣通道补充体成分与腕温
  |-- BooheeSearchHook         搜索页接管与蓝牙搜索流程调度
  |-- BooheeBindHook           本地绑定校验、账号级绑定表与凭证缓存写入
  |-- BooheeMeasureHook        测脂入口接管、实时体重、阻抗算脂与八电极结果提交
  |-- BooheeKeepAliveHook      后台被动连接与历史通道生命周期管理
  |-- AutoMeasureLauncher      OPPO 健康前台时上秤自动拉起测量页
  |-- BooheeClaimHook          待认领数据中的八电极预计算字段保护与云端记录认领
  |-- BooheeDeviceOverlayHook  设备列表与首页设备卡片数据补全
  '-- OppoAfuLifecycleHook     监听 OPPO 账号登出与设备解绑，清理会话与本地凭证
  |
  +---> healthconnect/ + MiHomeProvider ("hc_sync_records")
  |       伴侣通道写入 LeanBodyMass / BoneMass / BodyWaterMass / BMR / SkinTemperature (API 35+)
  |
  v
device/ (DeviceDriver / HistoryDeviceDriver)
  |-- device/afu/              薄荷健康 B1（ANT-AFU 私有 GATT 协议）
  '-- device/xiaomi/
        |-- MiScaleDriver      小米一代 / 二代（标准 GATT + 前台被动扫描）
        |-- XiaomiBeaconDriver S200 / S400 / S400 Pro（MiBeacon AES-CCM + 前台被动扫描）
        |-- XiaomiS800Driver   S800（MiBeacon 体重 + 米家云端八电极报告）
        '-- XiaomiMs3001Driver MS3001（Eco BLE 直连 + Chipsea 动态算脂 + 云端同步）
```

## Health Connect 双通道增强

- **宿主内通道（`HealthConnectHook`）**
  - **HRV（`1073` `PhysicalMentalStatus`）**：读取手表写入的 `1073` 表，补齐原生 `HCHrvStore` 查询旧表 `1032` 造成的缺失，并在 `PhysicalMentalStore` 写入本地数据库时即刻触发同步（配合 `:SportDaemonService` 与主进程间的文件锁和 48 小时回溯窗口，防止睡眠时段/延迟上传被跳过）。
  - **逐次称重（`1021` `WeightBodyFat`）**：为每次称重写入 `WeightRecord`、`BodyFatRecord` 与秤端 `HeartRateRecord`，并在称重保存回调后即时触发。
  - **全分辨率心率（`1008` `HeartRate`）**：对单分钟超过 4 个采样点的区间沿用原生 `hr-<hash>-<bucketStart>` 标识并递增 `clientRecordVersion`，完整替换官方降采样桶（24 小时回溯窗口）。
  - **睡眠呼吸监测秒级血氧（`1014` `BloodOxygenSaturation`）**：补写 `readHealthDataType = 4`（`SNORE_SECOND_SPO2`）的血氧样本（48 小时回溯窗口）。
  - **日常活动距离（`1001` `SportDataDetail`）**：补写 `workout == 0` 的非锻炼日常距离记录（单位为米，24 小时回溯窗口）。
- **伴侣通道（`MiHomeProvider` + `HealthConnectCompanionWriter`）**
  - 由 `OHealth Bridge` 声明 OPPO 健康 Manifest 缺失的 5 项权限，经本地 IPC `"hc_sync_records"` 写入 `LeanBodyMassRecord`、`BoneMassRecord`、`BodyWaterMassRecord`、`BasalMetabolicRateRecord` 与 Android 15+ `SkinTemperatureRecord`（`1063` `WristTemperature` 在 `WristTemperatureStore` 写入时同步触发，按 2 小时最大间隔与相同基线聚合为夜间睡眠段落）。
  - 伴侣页面打开或授权后自动发送带 `request_id` 的 `ACTION_REQUEST_HC_SYNC` 广播至宿主（主进程与 `:SportDaemonService` 通过跨进程请求去重与文件锁协同），支持「同步历史数据」强制全量回溯、通过 `ACTION_HC_SYNC_STATUS` 实时回传分指标同步进度，并提供直接拉起 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 的「允许后台运行」入口。

## Xposed API 102 配置

- 编译依赖声明 `compileOnly("io.github.libxposed:api:102.0.0")`，Root 能力通过 `com.github.topjohnwu.libsu:core:6.0.0` 提供，加密原语由 `org.bouncycastle:bcprov-jdk18on:1.83` 提供。
- `META-INF/xposed/module.prop` 声明 `minApiVersion=102`、`targetApiVersion=102`、`staticScope=true`。
- Hook 统一通过 [XposedApi.kt](../app/src/main/java/io/github/homoland/ohealthbridge/hook/XposedApi.kt) 封装 `XposedModule.hook(method).intercept { ... }`；`chipsea/bias/v432/CSBiasAPI.java` 保留原始包名与方法签名以直接绑定本机 JNI 库。

## 契约校验与构建

1. 宿主 DEX 符号契约校验：

```bash
python -B scripts/verify_host_contract.py /path/to/ohealth_6.11.11.apk
```

2. 单元测试与 APK 构建：

```bash
gradle :app:testDebugUnitTest :app:testReleaseUnitTest :app:assembleDebug :app:assembleRelease
```

## CI 与 Release 签名

GitHub Actions 工作流位于 [.github/workflows/android.yml](../.github/workflows/android.yml) 与 [.github/workflows/release.yml](../.github/workflows/release.yml)：

- 推送到默认分支或提交 PR 时自动运行 `:app:testReleaseUnitTest :app:assembleRelease` 并校验 `META-INF/xposed/*` 元数据；在默认分支推送 `vX.Y.Z` 标签时触发自动签名与 GitHub Release 发布。
- 仓库 `Settings → Secrets and variables → Actions` 配置以下 4 个必填 Secret（未配置时普通分支构建会跳过签名，但打 tag 发布会强制校验）：
  - `ANDROID_KEYSTORE_BASE64`
  - `ANDROID_KEYSTORE_PASSWORD`
  - `ANDROID_KEY_ALIAS`（例如 `scalebridge`，用于 Android 13–16 经典签名及轮换起点）
  - `ANDROID_KEY_PASSWORD`
- 若需启用 **Android 17+ APK Signature Scheme v3.2 混合后量子签名（经典 + ML-DSA）**，在同一 keystore 中包含 `hybrid-classical` 与 `hybrid-pqc` 两个别名（亦可通过可选 Secret `ANDROID_HYBRID_CLASSICAL_ALIAS` / `ANDROID_HYBRID_PQC_ALIAS` 自定义别名），CI 会在 JDK 25 + Build-Tools 37 环境下自动签入 v3.2 混合块；所有发行包均禁用 v1 JAR 签名（`--v1-signing-enabled false`），仅以 v2/v3/v3.2 公钥与证书实体签名。

使用 JDK 24/25 生成支持混合后量子签名的密钥库并转为 Base64（`.jks` / `.keystore` 已加入 `.gitignore`，请勿提交到仓库）：

```bash
# 1. 基础经典签名密钥（供 Android 13–16 验证，并作为 v3 轮换根密钥）
keytool -genkeypair -v -keystore release.keystore -alias scalebridge -keyalg EC -groupname secp384r1 -validity 36500

# 2. Android 17+ v3.2 混合签名：经典密钥 + 后量子 ML-DSA 密钥（可选 ML-DSA-65 或 ML-DSA-87）
keytool -genkeypair -v -keystore release.keystore -alias hybrid-classical -keyalg EC -groupname secp384r1 -validity 36500
keytool -genkeypair -v -keystore release.keystore -alias hybrid-pqc -keyalg ML-DSA -groupname ML-DSA-65 -validity 36500

# Linux / macOS 编码为单行 Base64：
base64 -w0 release.keystore
```

```powershell
# PowerShell (Windows):
[Convert]::ToBase64String([IO.File]::ReadAllBytes("release.keystore")) | Set-Clipboard
```

## 致谢与开源许可

本项目遵循 [MIT License](../LICENSE) 开源，感谢上游项目 [BruceZhang1993/OHealthDeviceBridge](https://github.com/BruceZhang1993/OHealthDeviceBridge) 提供基础思路与早期实现，感谢 **Gemini 4 Neon** 在协议分析、模块重构与测试验证中的协助。

[返回 README](../README.md)
