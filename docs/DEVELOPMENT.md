# 技术与开发说明

基于 Kotlin 与 **libxposed API 102** 实现的 OPPO 健康设备桥接与 Health Connect 数据扩展模块（`OHealth Connect`，包名 `io.github.homoland.ohealthconnect`），面向 **OPPO 健康 `6.13+`**（已静态验证 `6.13.2-6.13.4`，并通过 `HostContractResolver` 支持多版本动态适配）。

## 模块结构

```text
OPPO Health (6.13+)
  |
  +---> hook/oppo (体脂秤与 Health Connect)
  |       |-- HostContractResolver     三层宿主契约解析（已验证 Profile / DEX 扫描 / 结构反射）
  |       |-- ProductCatalogHook       注入 AFU B1 与 7 款小米秤目录项及图标
  |       |-- ScaleRoutingHook         接管机型识别、来源列表与 SCALE_MODEL_KEYS（gq.a / nq.a）路由
  |       |-- ScaleDisplayHook         对齐设备名称、来源标签与高清产品图加载缓存
  |       |-- ScaleFaqHook             调整体脂秤常见问题并注入已绑定设备使用提示
  |       |-- HealthConnectHook        增强 OPPO 健康 HC 写入，并触发伴侣通道同步
  |       |-- OHealthConnectEntryHook  在「我的」页 Health Connect 上方注入 OHealth Connect 入口
  |       |-- BooheeSearchHook         搜索页接管与蓝牙搜索流程调度
  |       |-- BooheeBindHook           本地绑定校验、账号级绑定表与凭证缓存写入
  |       |-- BooheeMeasureHook        测脂入口接管、实时体重、阻抗算脂与八电极提交
  |       |-- BooheeKeepAliveHook      后台被动连接与历史通道生命周期管理
  |       |-- AutoMeasureLauncher      OPPO 健康前台时上秤自动拉起测量页
  |       |-- BooheeClaimHook          待认领数据八电极字段保护与云端记录认领
  |       |-- BooheeDeviceOverlayHook  设备列表与首页设备卡片数据补全
  |       '-- OppoAfuLifecycleHook     监听登出与解绑，清理会话与本地凭证
  |
  +---> hook/ftms (标准 FTMS 有氧器材与手表心率联动)
  |       |-- FtmsCatalogHook          「添加设备」注入有氧器材入口，跑步机引导页扫码入口
  |       |-- FtmsScanFilterHook       放行 0x1826 器材扫描、RSSI 排序、设备页/扫一扫直连
  |       |-- FtmsTreadmillBridgeHook  替换 0x2ACD 并订阅 0x2ACE..0x2AD2/0x1818/0x1816/0x180D
  |       |-- FtmsPersistenceHook      写入运动类别、心率/坡度/海拔/步桨频/功率序列与统计元数据
  |       |-- FtmsSessionRuntime       会话状态缓存与跨页路由（跑步机引导页/扫描页/扫一扫）
  |       '-- watch/
  |             |-- WatchHrBridge      读取 OPPO 手表运动投屏/心率存储实时心率（带 TTL 保护）
  |             '-- BleHrsGattServer   标准 BLE Heart Rate Service (0x180D / 0x2A37) 广播服务
  |
  +---> healthconnect/ + MiHomeProvider ("hc_sync_records")
  |       伴侣通道写入 LeanBodyMass / BoneMass / BodyWaterMass / BMR / SkinTemperature (API 35+)
  |
  '---> device/
        |-- afu/                       薄荷健康 B1（ANT-AFU 私有 GATT 协议）
        |-- xiaomi/                    小米一代/二代、S200/S400/S400 Pro/S800 与 MS3001
        '-- ftms/                      FTMS 广播、二维码、特征帧解码、分包聚合与厂商扩展（Life Fitness）
```

## FTMS 有氧器材桥接与心率联动

- **发现与连接**（[FtmsCatalogHook.kt](../app/src/main/java/io/github/homoland/ohealthconnect/hook/ftms/FtmsCatalogHook.kt)、[FtmsScanFilterHook.kt](../app/src/main/java/io/github/homoland/ohealthconnect/hook/ftms/FtmsScanFilterHook.kt)）：
  - 在设备分类目录（`ProductCategorFragment`）注入「通用有氧器材（FTMS）」入口并统一图标为 `36dp`，惰性扩展宿主设备支持白名单；在引导页与扫描页工具栏注入扫码入口，并 Hook 宿主二维码解析支持 `halo.fitness` 及 `ftms://` / `ohealth-ftms://` 直连。
  - [FtmsAdvertParser.kt](../app/src/main/java/io/github/homoland/ohealthconnect/device/ftms/FtmsAdvertParser.kt) 按 `0x1826` Service UUID 与 3 字节 Service Data 位图识别跑步机、椭圆机、踏步机、爬楼机、划船机、室内单车，并按 RSSI 排序展示。
- **遥测解码与聚合**（[FtmsPayloadDecoder.kt](../app/src/main/java/io/github/homoland/ohealthconnect/device/ftms/FtmsPayloadDecoder.kt)、[FtmsSampleAggregator.kt](../app/src/main/java/io/github/homoland/ohealthconnect/device/ftms/FtmsSampleAggregator.kt)）：
  - 按 Bluetooth SIG FTMS 1.0 小端序完整解析 `0x2ACD`、`0x2ACE`（24-bit Flags）、`0x2ACF`、`0x2AD0`、`0x2AD1`、`0x2AD2`，并兼容标准 `0x1818`（Cycling Power）、`0x1816`（CSC）与 `0x180D`（HRS）。
  - 修复 OPPO 健康原生对 `0x2ACD` Bit 0（`More Data`）判断反转的问题，支持交替分包字段合并、缺省累计距离的速度积分估算、无累计时间时的本地经过时间兜底，并将坡度/累计爬升/功率/阻力实时渲染到运行态界面。
- **厂商扩展与手表心率**（[LifeFitnessPlugin.kt](../app/src/main/java/io/github/homoland/ohealthconnect/device/ftms/vendor/LifeFitnessPlugin.kt)、[WatchHrBridge.kt](../app/src/main/java/io/github/homoland/ohealthconnect/hook/ftms/watch/WatchHrBridge.kt)、[BleHrsGattServer.kt](../app/src/main/java/io/github/homoland/ohealthconnect/hook/ftms/watch/BleHrsGattServer.kt)）：
  - 发现力健（Life Fitness）控制服务 `fb694b90` / 数据服务 `fb694b91` 时，自动执行 LFOpen2 登录握手并以异步写入同步用户年龄/性别/体重/身高至器材。
  - 从宿主手表运动协议与 `HeartRateStore` 提取实时心率（15s 实时播报 / 300s 历史存储 TTL 保护，按「实时手表心率 > 器材心率 > 被动存储手表心率」优先级合并），并通过 `BluetoothGattServer` 对外提供标准 `0x180D` BLE 心率广播。
- **持久化写入**（[FtmsPersistenceHook.kt](../app/src/main/java/io/github/homoland/ohealthconnect/hook/ftms/FtmsPersistenceHook.kt)）：
  - 在宿主保存单次运动明细与轨迹元数据时写入对应 `sportMode`，补全 `heartRate`、`treadmillSlope`（坡度×10）、`elevation`、`pace`、`ellipticalFreq` / `rowingFreq` / `runningPower` 等时间序列及 `TrackMetaData` / `runExtra` 统计字段。

## Health Connect 双通道增强

- **宿主内通道**（[HealthConnectHook.kt](../app/src/main/java/io/github/homoland/ohealthconnect/hook/oppo/HealthConnectHook.kt)、[OHealthConnectEntryHook.kt](../app/src/main/java/io/github/homoland/ohealthconnect/hook/oppo/OHealthConnectEntryHook.kt)）：
  - 配合 `:SportDaemonService` 与主进程间的文件锁及分类型增量重叠窗口（延迟类指标 48 小时、高频类指标 24 小时；首次全量默认回溯 30 天）驱动协调同步，并拦截 `SyncWorkoutDataToHC.syncWorkoutToHc`（过滤 `display == 2` 或异常轨迹运动，并修正攀爬模式 `ExerciseTypes.WALKING` 映射）后触发运动后复同步。
  - **HRV**（`1073` `PhysicalMentalStatus`）：读取手表写入的 `1073` 表，补齐原生 `HCHrvStore` 查询旧表 `1032` 造成的缺失，并在本地入库时即时触发同步（48 小时增量重叠窗口）。
  - **逐次称重**（`1021` `WeightBodyFat`）：Hook `BooheeWeightMapper.d`、`WeightScaleServiceImpl.<weightScaleClaimMethod>`（`u0` / `q0`）与 `BodyFatStore.b`，每次称重或认领即时写入 `WeightRecord`、`BodyFatRecord` 与秤端 `HeartRateRecord`（附 15s 成功指纹去重，批量导入大于 3 条时收敛为单次增量同步；全量同步使用 48 小时增量重叠窗口）。
  - **睡眠呼吸监测秒级血氧**（`1014` `BloodOxygenSaturation`）：补写 `readHealthDataType = 4` 的血氧样本（48 小时增量重叠窗口）。
  - **全分辨率心率**（`1008` `HeartRate`）：对单分钟超过 4 个采样点的区间沿用原生 `hr-<hash>-<bucketStart>` 标识并递增 `clientRecordVersion`，完整替换官方降采样桶（24 小时增量重叠窗口）。
  - **睡眠**（拦截 `HCSleepDataStore.insert`）：短路原生实现（规避 30 分钟截断与水位线跳变），按 48 小时增量重叠窗口写入睡眠阶段记录。
  - **日常活动步数、总热量与距离**（拦截 `HCDailyActivityStore.insert` + `1001` `SportDataDetail`）：短路原生实现，经 `DailyActivityDeduplicator` 排除运动区间与异常/已删除运动后写入日常步数、`TotalCaloriesBurnedRecord` 与非锻炼日常距离（24 小时增量重叠窗口），并清理过时日常活动及已消失/异常运动记录。
- **伴侣通道**（`MiHomeProvider` + `HealthConnectCompanionWriter`）：
  - 由 `OHealth Connect` 声明 OPPO 健康 Manifest 缺失的 6 项权限，经本地 IPC `"hc_sync_records"` 写入 `LeanBodyMassRecord`、`BoneMassRecord`、`BodyWaterMassRecord`、`BasalMetabolicRateRecord`、`ActiveCaloriesBurnedRecord`（24 小时增量重叠窗口同步日常与运动主动消耗热量，并清理过时记录）与 Android 15+ `SkinTemperatureRecord`（`1063` `WristTemperature` 按 2 小时最大间隔与相同基线聚合为夜间睡眠段落，48 小时增量重叠窗口）。
  - 支持在 OPPO 健康「我的」页面 `Health Connect` 上方直接进入，伴侣页支持「显示桌面图标」、「从最近任务隐藏」、后台关联启动拦截检测与即时状态刷新、「同步历史数据」预设 `30/90/180/365` 天及自定义 `1..3650` 天回溯，以及直接拉起 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`。

## Xposed API 102 配置

- 编译依赖声明 `compileOnly("io.github.libxposed:api:102.0.0")`，Root 能力通过 `com.github.topjohnwu.libsu:core:6.0.0` 提供，加密原语由 `org.bouncycastle:bcprov-jdk18on:1.87` 提供。
- `META-INF/xposed/module.prop` 声明 `minApiVersion=102`、`targetApiVersion=102`、`staticScope=true`。
- Hook 统一通过 [XposedApi.kt](../app/src/main/java/io/github/homoland/ohealthconnect/hook/XposedApi.kt) 封装 `XposedModule.hook(method).intercept { ... }`；`chipsea/bias/v432/CSBiasAPI.java` 保留原始包名与方法签名以直接绑定本机 JNI 库。

## 契约校验与构建

1. 宿主 DEX 符号契约校验：

```bash
python -B scripts/verify_host_contract.py /path/to/ohealth.apk # 可选 --profile auto|6.13.4|6.13.3|6.13.2
```

2. 单元测试与 APK 构建：

```bash
gradle :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

## CI 与 Release 签名

GitHub Actions 工作流位于 [.github/workflows/android.yml](../.github/workflows/android.yml) 与 [.github/workflows/release.yml](../.github/workflows/release.yml)：

- 推送到默认分支或提交 PR 时自动运行 `:app:testDebugUnitTest :app:assembleRelease` 并校验 `META-INF/xposed/*` 元数据；在默认分支推送 `vX.Y.Z` 标签时触发自动签名与 GitHub Release 发布。
- 仓库 `Settings → Secrets and variables → Actions` 配置以下 4 个必填 Secret（打 tag 发布会强制校验）：
  - `ANDROID_KEYSTORE_BASE64`
  - `ANDROID_KEYSTORE_PASSWORD`
  - `ANDROID_KEY_ALIAS`（用于 Android 13–16 经典签名及轮换起点）
  - `ANDROID_KEY_PASSWORD`
- 若需启用 **Android 17+ APK Signature Scheme v3.2 混合后量子签名**（经典 + ML-DSA），在同一 keystore 中包含 `hybrid-classical` 与 `hybrid-pqc` 两个别名（亦可通过 `ANDROID_HYBRID_CLASSICAL_ALIAS` / `ANDROID_HYBRID_PQC_ALIAS` 自定义），CI 会在 JDK 25 + Build-Tools 37 环境下自动签入 v3.2 混合块；所有发行包均禁用 v1 JAR 签名（`--v1-signing-enabled false`）。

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

本项目遵循 [MIT License](../LICENSE) 开源，感谢 [BruceZhang1993/OHealthDeviceBridge](https://github.com/BruceZhang1993/OHealthDeviceBridge) 提供基础思路与早期实现，感谢 **Gemini 4 Neon** 在协议分析、模块重构与测试验证中的协助。

[返回 README](../README.md)
