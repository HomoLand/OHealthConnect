# OHealth Bridge

面向 **OPPO 健康（OHealth `6.11.11`）** 的 **libxposed API 102** 模块，用于接入第三方体脂秤并增强 Health Connect 数据同步粒度。

## 核心功能

- **第三方体脂秤接入**：覆盖设备目录注入、实时称重与阻抗算脂、前台上秤自动唤起测量页、离线历史同步及云端待认领数据保护。
- **双来源凭证与本地加密缓存**：`S200` / `S400` / `S400 Pro` / `S800` / `MS3001` 支持在配对弹窗切换**小米运动健康**（本地离线数据库）与**米家**（云端会话），凭证通过 Android Keystore AES-256-GCM 加密保存在宿主私有目录。
- **Health Connect 增强同步（Android 14+）**：
  - 宿主通道补全写入手表 HRV、逐次称重（体重 / 体脂 / 秤端心率）、高频全分辨率心率（覆盖官方降采样桶）、睡眠呼吸监测秒级血氧及日常非运动距离。
  - 伴侣通道补充写入**去脂体重（瘦体重）**、**骨量**、**体水分质量**、**基础代谢率（BMR）**及 **Android 15+ 夜间腕温**。

## 支持设备

| 设备 | 宿主模型标识 | 接入协议 | 凭证来源与能力说明 |
| --- | --- | --- | --- |
| 薄荷健康 B1 智能体脂秤 | `AFU-BH-TZ-B1` | 私有 BLE GATT | 实时体重、阻抗、历史回放（OPPO ICOMON 算脂） |
| 小米体重秤（一代） | `XIAOMI-MI-SCALE-V1` | 标准 BLE GATT | 实时体重、历史同步、时间同步、前台自启 |
| 小米体脂秤（二代） | `XIAOMI-MI-SCALE-V2` | 标准 BLE GATT | 实时体重、阻抗、历史同步（OPPO ICOMON 算脂）、前台自启 |
| 米家体重秤 S200 | `XIAOMI-S200` | MiBeacon `0x4E16`（AES-CCM） | 仅体重；支持小米运动健康 / 米家获取 BeaconKey，前台自启 |
| 米家体脂秤 S400 | `XIAOMI-S400` | MiBeacon `0x6E16`（AES-CCM） | 体重、心率、50/250 kHz 双频阻抗（OPPO 算脂）；双来源密钥，前台自启 |
| 米家体脂秤 S400 Pro | `XIAOMI-S400-PRO` | MiBeacon `0x6E16`（AES-CCM） | 体重、心率、50/250 kHz 双频阻抗（OPPO 算脂）；双来源密钥，前台自启 |
| 米家八电极体脂秤 S800 | `XIAOMI-S800` | MiBeacon `0x4E16` + 小米云 | BLE 实时体重与前台自启；米家来源同步云端八电极全项与节段报告 |
| 小米八电极体脂秤 | `XIAOMI-MS3001` | Eco BLE 直连 + 小米云 | 小米运动健康来源支持蓝牙直连（体重、心率、档案下发、八电极全项与节段分析）；米家来源同步云端报告 |

## 使用要求

1. Android 13+，已启用支持 **libxposed API 102** 的框架，并在作用域勾选 **`com.heytap.health`（OPPO 健康）**。
2. 使用 **S200 / S400 / S400 Pro / S800 / MS3001** 前需在**小米运动健康**或**米家**完成绑定，并在配对授权页向模块授予 root 权限；`MS3001` 蓝牙直连测量前请关闭小米运动健康后台以免单连接被占用。
3. 启用 **Health Connect 伴侣写入**时，安装后从 LSPosed 模块设置入口（或桌面启动器）打开 `OHealth Bridge` 授予写入权限；页面内可直接点击**「允许后台运行」**弹出系统忽略电池优化申请，也支持**「同步历史数据」**一键重新同步近 30 天睡眠 HRV、腕温与历史体成分数据。

## 文档

- [技术与开发说明](docs/DEVELOPMENT.md)
- [小米 / 米家体脂秤协议与来源说明](docs/XIAOMI_SCALES.md)

## 致谢与开源许可

感谢上游项目 [**BruceZhang1993/OHealthDeviceBridge**](https://github.com/BruceZhang1993/OHealthDeviceBridge) 在 OPPO 健康 Hook 架构、薄荷 AFU B1 及小米协议适配方面的基础工作，感谢 **Gemini 4 Neon** 在协议分析、架构重构与工程实现中的协助。

本项目遵循 [MIT License](LICENSE) 开源。
