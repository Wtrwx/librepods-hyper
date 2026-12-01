# LibrePods Hyper · Android 安装指南

[返回项目首页](../README.md) · [下载构建](https://github.com/Wtrwx/librepods-hyper/actions/workflows/ci-android.yml) · [反馈问题](https://github.com/Wtrwx/librepods-hyper/issues)

## 运行条件

- Android 13 或更高版本，支持经典蓝牙的 Android 手机，以及已配对的 AirPods。
- 基础控制通道是否需要 root 取决于具体蓝牙栈；本分支主要验证的是小米 HyperOS 的 root / Xposed 环境。
- 模拟 Apple 蓝牙身份、小米系统扩展和本分支测试的多设备组合需要启用相应 Hook。
- 辅助听力、手势和自适应模式等功能取决于耳机型号与固件。

本次适配在小米 17（HyperOS 4 `OS4.0.6.0.XPCCNXM`、Android 17 / SDK 37）、iPhone SE（第 3 代）与 AirPods Pro 3（`9B47`）上测试。保留 HyperOS 3 / Android 16 的兼容路径；其他系统版本与固件需单独验证。

## 安装 APK 与启用 Xposed 模块

1. 从本仓库 [Releases](https://github.com/Wtrwx/librepods-hyper/releases) 或 [Android CI](https://github.com/Wtrwx/librepods-hyper/actions/workflows/ci-android.yml) 下载 FOSS APK。
2. 安装并打开 **LibrePods**，完成蓝牙、通知等权限设置。悬浮窗和通话权限按需要授予。
3. 在 LSPosed / Vector 中启用 LibrePods 模块。框架须支持工程使用的 libxposed API 101。
4. 选择手机上实际存在的对应作用域：

| 作用域 | 包名 | 用途 |
| --- | --- | --- |
| 系统蓝牙 | `com.android.bluetooth` 或 `com.google.android.bluetooth` | AirPods 控制通道与 Device ID Hook |
| 小米蓝牙扩展 | `com.xiaomi.bluetooth` | 小米连接兼容与系统电量集成 |
| 小米融合设备中心 | `com.milink.service` | 受支持的 HyperOS 面板的电量与降噪模式控制 |
| 系统设置 | `com.android.settings` 或 `com.google.android.settings` | 系统蓝牙设备信息集成 |

5. 按 App 提示完成兼容性设置并重新加载蓝牙；系统要求时重启手机。重新连接 AirPods 后确认 App 可以读取耳机状态。

本项目保留原应用 ID `me.kavishdevar.librepods`，方便现有安装迁移。同一签名可覆盖更新；签名不同的上游或第三方 APK 无法直接覆盖，安装前先处理已有应用的数据备份。

## 多设备与自动切换

1. 在 LibrePods 开启「模拟 Apple 设备」，按提示重新加载蓝牙。
2. 开启「允许 Smart Routing 自动切换」。默认关闭，需要用户主动开启。
3. 开启耳机的「自动连接」，并在 Android 和另一台设备上分别完成 AirPods 配对。
4. 如果另一台是 iPhone，请在耳机已连接时，打开 **设置 → 蓝牙 → AirPods（ⓘ）→ 连接到此 iPhone → 自动**，不要选择「上次连接到此 iPhone 时」。这是 iPhone 自己的设置，和 LibrePods 中的「自动连接」需要分别确认。
5. 测试两种连接顺序和双向播放。先连 Android 时，iPhone 加入可能让 Android 短暂掉线后重连，不保证全程不断。

背景与验证范围见 [HyperOS 4 适配和 Smart Routing 分析](../docs/hyperos4-and-smart-routing-analysis.md)。

AirPods Pro 3 连接后，可在耳机设置中开启「测量心率」。耳机音频切换到其他设备时，测量会随之停止。

「辅助听力控制通道」独立控制 ATT 相关功能，默认关闭。只有需要对应的听力 / 通透自定义设置时再开启，并在修改后重新连接耳机。

最多支持两台主机。自动切换通过耳机的蓝牙控制通道协调，无需两台手机之间有网络连接。

## MIUIx 外观

在「App 设置 → 外观」中选择 **MIUIx**。也可以切换到 Apple 或 Material 3，外观选择会保存并立即应用。MIUIx 随系统浅色 / 深色模式调整。

## 常见问题

| 现象 | 检查项 |
| --- | --- |
| 蓝牙已连接，App 无法读取状态 | 确认 Bluetooth 作用域实际加载模块、兼容性设置完成，重新连接后查看 L2CAP 错误 |
| 看不到模拟 Apple 身份选项 | 确认 Xposed 可用，且系统蓝牙作用域已启用 |
| 小米系统电量异常 | 确认 `com.xiaomi.bluetooth` 作用域，核对模块版本及系统扩展是否加载 |
| 第二台设备刚加入就掉线，或双连约 6 秒后掉线 | 先确认 iPhone 的「连接到此 iPhone」设为「自动」，并检查 LibrePods 的「自动连接」。如仍复现，记录哪一台掉线及连接顺序 |
| 切换到 iPhone 后 Android 无法接回 | 确认自动接管与自动连接已开启，再暂停 / 播放触发新的播放意图；记录两端的连接顺序与播放器 |
| 找不到 GitHub 下载产物 | 打开成功的 Android CI 运行记录，在 Artifacts 中下载 FOSS 调试 APK |

提交问题时附上耳机固件、Android / HyperOS 版本、Xposed 框架、具体播放器及完整复现步骤。导出日志前检查并移除密钥和个人信息。

## 本地开发

```sh
cd android
./gradlew :app:testFossDebugUnitTest :app:assembleFossDebug
```

使用 JDK 21、Android SDK 37、NDK 30.0.14904198、CMake 3.22.1。工程包含 FOSS 和 Play flavor，本分支的日常构建使用 FOSS。原生 Hook 的独立回归工具说明见 [src/test/cpp/README.md](./app/src/test/cpp/README.md)。
