# 小米 / 米家体脂秤协议与来源说明

## 设备协议与能力对照

| 型号 | 传输与协议 | 支持凭证来源 | 数据指标与计算方式 | 前台自启方式 |
| --- | --- | --- | --- | --- |
| 小米体重秤（一代 `XIAOMI-MI-SCALE-V1`） | 标准 BLE GATT | 免凭证 | 体重、历史同步、时间同步 | 被动广播扫描 |
| 小米体脂秤（二代 `XIAOMI-MI-SCALE-V2`） | 标准 BLE GATT | 免凭证 | 体重、阻抗、历史同步（OPPO ICOMON 算脂） | 被动广播扫描 |
| 米家体重秤 S200 (`XIAOMI-S200`) | MiBeacon `0x4E16` (AES-CCM) | 小米运动健康 / 米家 | 仅体重（无体脂与阻抗传感器） | 被动加密广播扫描与会话交接 |
| 米家体脂秤 S400 (`XIAOMI-S400`) | MiBeacon `0x6E16` (AES-CCM) | 小米运动健康 / 米家 | 体重、心率、50/250 kHz 双频阻抗（OPPO 算脂） | 被动加密广播扫描与分包交接 |
| 米家体脂秤 S400 Pro (`XIAOMI-S400-PRO`) | MiBeacon `0x6E16` (AES-CCM) | 小米运动健康 / 米家 | 体重、心率、50/250 kHz 双频阻抗（处理二次阻抗包 `0x7FF` 无体重哨兵，OPPO 算脂） | 被动加密广播扫描与分包交接 |
| 米家八电极体脂秤 S800 (`XIAOMI-S800`) | MiBeacon `0x4E16` + 小米云 | 米家（全功能）/ 小米运动健康（仅蓝牙体重） | BLE 实时体重；米家云 `/eco/scale/getData` 同步八电极全项与五节段报告 | 被动加密广播扫描 |
| 小米八电极体脂秤 (`XIAOMI-MS3001`) | Eco BLE 直连（FE95 AuthV2 + Protobuf `vt8`/`bt8`/`ct8`）+ 小米云 | 小米运动健康（全功能）/ 米家（仅云端报告） | 实时体重、心率、用户信息下发、历史同步、八电极全项与节段分析 | 后台 `autoConnect` BLE 监听与无缝交接 |

## 来源差异与工作原理

- **小米运动健康来源 (`MiFitnessRootReader`)**：从本机 `/data/data/com.mi.health` 离线读取 `BeaconKey` 与 `MS3001` 的 Eco BLE 鉴权凭证，无需联网或依赖米家登录态。
- **米家来源 (`MiHomeRootReader` + `MiCloudClient`)**：读取 `/data/data/com.xiaomi.smarthome` 登录态并向小米云查询设备的 `BeaconKey` 与云端体脂报告（S800 与 MS3001 云端认领依赖此来源）。
- **MS3001 本机算脂**：模块内不包含任何第三方闭源原生库；当秤端上报 12 路原始阻抗数据时，[ChipseaBiasLoader](../app/src/main/java/io/github/homoland/ohealthscalebridge/device/xiaomi/ChipseaBiasLoader.kt) 运行时从设备上已安装的 `com.mi.health` 原生目录按路径加载 `libchipsea_bias_v432.so` 完成八电极成分计算。
- **宿主加密缓存**：选定设备的 `BeaconKey` 与 Eco BLE 凭证通过 [HostCredentialCache](../app/src/main/java/io/github/homoland/ohealthscalebridge/store/HostCredentialCache.kt) 使用 `AndroidKeyStore` AES-256-GCM 加密保存在 OPPO 健康私有存储中，解绑或切换账号时同步清理。

## 参考项目与依赖

- `Bluetooth-Devices/xiaomi-ble`（`0x4E16` / `0x6E16` MiBeacon 帧格式参考）
- `libxposed` API 102
- `libsu` 6.0.0（Apache-2.0）
- Bouncy Castle 1.83（MIT）

[返回 README](../README.md)
