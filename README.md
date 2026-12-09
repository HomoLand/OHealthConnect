# OHealth Scale Bridge

将第三方智能体重秤与体脂秤接入 **OPPO 健康（OHealth）** 的 **libxposed API 102** 模块（包名：`io.github.homoland.ohealthscalebridge`），当前适配宿主版本为 **OPPO 健康 `6.11.11_ef2b993_261127`**。

## 功能特性

- **设备目录与显示对齐**：在 OPPO 健康「添加设备 → 体脂秤」中注入全部支持机型，并对齐产品名称、数据来源标签与官方高清图标。
- **全系上秤自启**：OPPO 健康位于前台时，支持全系已接入小米秤上秤自动唤起称重页面。
- **实时称重与算脂**：支持标准 BLE GATT、加密 MiBeacon 广播与小米八电极 Eco BLE 蓝牙直连，涵盖用户信息同步（身高/性别）、节段分析等级映射与结果保存。
- **双来源凭证与本地加密缓存**：`S200` / `S400` / `S400 Pro` / `S800` / `MS3001` 支持在配对弹窗切换**小米运动健康**（本地离线数据库）与**米家**（云端会话）来源，选定后通过 Android Keystore AES-256-GCM 加密缓存至宿主私有目录。
- **历史同步与数据认领**：支持离线历史读取、未认领记录认领保护（保留已计算的八电极成分），并按 OPPO 健康账号隔离绑定状态与凭证缓存。

## 支持设备

| 设备 | 宿主模型标识 | 接入协议 | 凭证来源与能力说明 |
| --- | --- | --- | --- |
| 薄荷健康 B1 智能体脂秤（蚂蚁阿福联名款） | `AFU-BH-TZ-B1` | 私有 BLE GATT | 实时体重、阻抗、历史回放（OPPO ICOMON 算脂） |
| 小米体重秤（一代） | `XIAOMI-MI-SCALE-V1` | 标准 BLE GATT | 实时体重、历史同步、时间同步、前台自启 |
| 小米体脂秤（二代） | `XIAOMI-MI-SCALE-V2` | 标准 BLE GATT | 实时体重、阻抗、历史同步（OPPO ICOMON 算脂）、前台自启 |
| 米家体重秤 S200 | `XIAOMI-S200` | MiBeacon `0x4E16`（AES-CCM） | 仅体重；支持小米运动健康 / 米家获取 BeaconKey，前台自启 |
| 米家体脂秤 S400 | `XIAOMI-S400` | MiBeacon `0x6E16`（AES-CCM） | 体重、心率、50/250 kHz 双频阻抗（OPPO 算脂）；双来源密钥，前台自启 |
| 米家体脂秤 S400 Pro | `XIAOMI-S400-PRO` | MiBeacon `0x6E16`（AES-CCM） | 体重、心率、50/250 kHz 双频阻抗（OPPO 算脂）；双来源密钥，前台自启 |
| 米家八电极体脂秤 S800 | `XIAOMI-S800` | MiBeacon `0x4E16` + 小米云 | BLE 实时体重与前台自启；米家来源可同步云端八电极全项与节段报告 |
| 小米八电极体脂秤 | `XIAOMI-MS3001` | Eco BLE 直连 + 小米云兜底 | 小米运动健康来源支持蓝牙直连（体重、心率、用户档案同步、八电极节段报告与按需动态调用本机 `libchipsea_bias_v432.so`）与前台自启；米家来源提供云端历史认领 |

## 使用要求

1. Android 13+，已启用支持 **libxposed API 102** 的框架（如 Zygisk LSPosed v2.2+）。
2. 在 LSPosed 模块作用域中勾选 **`com.heytap.health`（OPPO 健康）**。
3. 使用 **S200 / S400 / S400 Pro / S800 / MS3001** 前，需先在**小米运动健康**或**米家**绑定对应设备，并在配对授权页向本模块授予 root 权限以读取凭证；`MS3001` 进行蓝牙直连测量前建议关闭小米运动健康后台以免单连接被占用。

## 文档

- [技术与开发说明](docs/DEVELOPMENT.md)
- [小米 / 米家体脂秤协议与来源说明](docs/XIAOMI_SCALES.md)

## 致谢与开源许可

感谢上游项目 [**BruceZhang1993/OHealthDeviceBridge**](https://github.com/BruceZhang1993/OHealthDeviceBridge) 在 OPPO 健康 Hook 架构、薄荷 AFU B1 及小米协议适配方面的基础工作，感谢 **Gemini 4 Neon** 在协议分析、架构重构与工程实现中的深度协助。

本项目遵循 [MIT License](LICENSE) 开源。
