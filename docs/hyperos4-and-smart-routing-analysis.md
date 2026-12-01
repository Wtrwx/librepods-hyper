# HyperOS 4 / Android 17 适配与 AirPods Smart Routing 分析

本次更新修复了 HyperOS 4 上的 Device ID / TiPi 注册兼容问题和 LibrePods 的路由初始化回归。双连秒断不全是同一个问题：在本次测试中，将 iPhone 的连接偏好改为「自动」后，用户确认双连恢复；小米先连时，仍可能经历一次短暂断开与重连。

## 适用范围与设置

- **本次样机：**小米 17，HyperOS `OS4.0.6.0.XPCCNXM`（Android 17，SDK 37），启用本项目的 root / Xposed 集成；Apple 端为 iPhone SE（第 3 代），耳机为 AirPods Pro 3，分析的固件版本为 `9B47`。
- **历史对照：**HyperOS 3 / Android 16；早期路由测试也使用过 iPhone XR / iOS 16.0。本文结论不等同于所有 Android 17、iOS、Mac 或 AirPods 固件组合均已验证。
- **双连设置：**在 LibrePods 开启「模拟 Apple 设备」「允许 Smart Routing 自动切换」和耳机的「自动连接」；在已连接耳机的 iPhone 上，打开 **设置 → 蓝牙 → AirPods（ⓘ）→ 连接到此 iPhone → 自动**。iPhone 的设置不能由 Android 端代替。模块作用域见 [Android 安装指南](../android/README.md)。

## Android 17：Device ID 的 ABI 变更

在本次测试的蓝牙栈中，旧实现依赖的双参数 `BTA_DmSetLocalDiRecord(record, handle*)` 变成了不返回句柄的单参数布尔封装。只替换厂商标识还不够：TiPi 的 SDP 属性必须挂到新建的 Device ID 主记录上，写入属性需要该记录的句柄。

[原生适配](../android/app/src/main/cpp/l2c_fcr_hook.cpp)根据可用符号选择路径。遇到单参数封装时，改用底层带句柄输出的 `SDP_SetLocalDiRecord`，保留 `SDP_AddAttribute` 的调用 ABI。启用模拟时，仅在成功注册且拿到有效句柄的主记录上添加 TiPi 属性 `0xA000`、`0xA001`、`0xAFFF`；保留旧双参数路径，不修改调用方持有的原始记录。这是 SDP 能力声明，不是蓝牙配对凭据。

**证据的边界：**反汇编支持本次适配所用的接口和记录布局；Android 16 的完整 Device ID 抓包可见 Apple 厂商编号 `0x004C` 和三项 TiPi 属性。Android 17 的运行日志报告注册成功，抓包中与 Android 16 对应的九条 SDP 响应的 **L2CAP 负载长度**均相同（`63、30、34、26、10、10、10、10、10`；第一条加上 HCI 和 L2CAP 头后是 72 字节）。但 Android 17 抓包截断了负载，长度匹配不证明响应逐字节一致。

### HyperOS 系统集成

| 模块 | 本次适配 |
| --- | --- |
| [系统设置与小米蓝牙扩展](../android/app/src/main/java/me/kavishdevar/librepods/utils/KotlinModule.kt) | 适配设置的 `loadIcon` 回调；在原生查询结果上补充 AirPods 状态，保留原生权限检查与设备分类元数据。 |
| [精确电量](../android/app/src/main/java/me/kavishdevar/librepods/utils/XiaomiExactBattery.kt) | 给小米蓝牙扩展补充左耳、右耳、充电盒电量及充电状态，不用通用电量对象替换设备识别数据。 |
| [MiLink 融合设备中心](../android/app/src/main/java/me/kavishdevar/librepods/milink/MiLinkAirPodsHook.kt) | 适配左右耳和充电盒的电量、充电状态共六项，以及新版 AirPods 原生降噪（ANC）面板；保留 [HyperOS 3 的旧路径](../android/app/src/main/java/me/kavishdevar/librepods/milink/MiLinkLegacyAncHook.kt)。 |

### 与上游分支的区别

对比的是指定修订，不是对上游 Android 17 支持的整体判断：

- 官方 [`main` / `89356c08`](https://github.com/librepods-org/librepods/commit/89356c08cea3db0b6b54792d9329d09a87cc85fa) 在检查时仍使用旧 Device ID ABI。上游 [Android 17 rootless 提交 `bffb5c8`](https://github.com/librepods-org/librepods/commit/bffb5c8b3e5014916cb596ff128eaffcaa0686fb) 与 Android 16 QPR3+ 的 ATT 变更，解决的是不同层面的兼容问题，不等于移植了 Device ID / TiPi 注册路径。
- 官方 [`android/rewrite` / `2e244d3f`](https://github.com/librepods-org/librepods/commit/2e244d3fc7a52aa8bf6177480f1efa4f0d3bc415) 不再包含这个 Hook。检查过的 `testing`、`stable-testing`、社区 `beidaoc/main` 的 [`3975501`](https://github.com/Yu-Yuqing/librepods/commit/397550126185d0e53989b8b631ec30921c065eb5) 及 [Hyper 更新前的 `main`](https://github.com/Wtrwx/librepods-hyper/commit/e8e14aa53fbf46e2e71fed4a3a072d756445db18) 也未发现这项 ABI 适配。

## Smart Routing：修复了哪一层

AACP 是耳机的控制通道；TiPi 用于两台已配对主机之间的连接与音频路由协调。SDP 成功只代表能力已声明，不代表 AACP 已初始化，也不代表固件一定会保留两条连接。

### App 回归：把写入成功当成对端就绪

旧实现会在 AACP 握手成功前写入自动连接模式、主机类型和路由分数。此时 socket 返回写入成功，只说明本机交付了数据；旧逻辑却因此跳过了后面的路由初始化。修复后的行为：

1. [AirPodsService](../android/app/src/main/java/me/kavishdevar/librepods/services/AirPodsService.kt#L3292-L3308) 在原有兼容序列的五个 200 ms 间隔结束后，对当前 socket 发送连接偏好、主机类型并刷新优先级与分数。**这不是等待握手 ACK 的机制。**仅在一次新版本抓包中，ACK 比路由初始化早约 239 ms 到达。
2. [AACPManager](../android/app/src/main/java/me/kavishdevar/librepods/bluetooth/AACPManager.kt#L983-L1018) 仅在耳机设备表报告本机为 `Connected(2)` 时发送 `0x14` 优先级更新。收到 `0x40` 对 `0x14` 的非零状态后，在同一把锁下清除缓存的顺序，保留诊断；后续状态更新可以重新计算，不在响应回调里立即重试。
3. 对端新进入 `Connected(2)` 时立即通报媒体状态、TiPi 同伴信息并强制刷新分数，不再将两条通知各延后 600 ms。改变这些消息的时序会改变掉线发生的时间，但测试中仅调整时序并不能修好 iPhone 的偏好设置造成的掉线。

### 固件策略：为什么改为「自动」就好了

AirPods Pro 3 `9B47` 的反汇编中，AACP 控制 `0x09` 的 `0x20` 项表示**发送端自身**的连接偏好：`1` 对应「自动」，`2` 对应「上次连接到此 iPhone 时」。相关的双主机分支在任一端为模式 `2` 时拒绝维持双连。主机类型、连接模式及路由分数变化可触发重新评估，固件另有约 6 秒的定时检查。这解释了为什么有时刚加入第二台就断，有时双连几秒才断；不能只凭掉线快慢判定是哪条分支。

`0x2E` 设备表中 `stateFlags` 的第 0 位表示是否列入优先级表，不是「自动」设置位。耳机内部掉线原因 `0x08` 在固件里有多条路径，Android 侧的 HCI 断开原因 `0x14` 也不是某条固件路径的唯一标识。

**用户复测：**在同一测试组合中保持 App 不变，仅把 iPhone 的「连接到此 iPhone」改为「自动」后，用户反馈双连恢复。未直接抓到 iPhone SE 上报该设置的控制包；上述字段解释来自固件分析，恢复来自用户实测，并非长时间稳定性验证。

## 已知限制：小米先连仍可能短暂重连

在 Android 16 对照测试中，iPhone 加入后 Android 曾快速掉线；因此，先连 Android 时的短断不完全是 Android 17 新引入的问题。Android 17 的一次小米先连记录中，耳机设备表 `0x2E` 更新后出现 `0x14` 优先级请求与 `0x40` 响应；距设备表更新 **383 ms** 时 Android 记录远端 HCI 断开原因 `0x14`，约 **4.4 秒**后 ACL（蓝牙基础连接）恢复。时间顺序不证明是优先级请求导致断开。

固件另有在蓝牙认证阶段检查配对和同伴状态的路径；这段 HCI 记录不足以确认触发的正是该路径。当前实现使用设备本身的蓝牙身份和正常配对；`tipiHandoffRecovery` 只在符合交接条件的短暂掉线后尝试有限重连，不改动配对凭据或认证机制。**这是掉线恢复，不是保证先连小米时全程不断。**

## 验证结果

- `:app:clean :app:testFossDebugUnitTest :app:assembleFossDebug` 成功，**112 项 JVM 单元测试通过**，构建并安装了 FOSS 调试 APK。
- [原生 SDP 测试](../android/app/src/test/cpp/sdp_identity_hook_test.cpp)在 Android arm64 上 **12 项通过**。这些测试覆盖注册与属性处理，不能代替真实双连验证。
- 小米 17 / Android 17 样机验证了上述适配；iPhone「自动」设置的恢复由用户确认。没有对所有连接顺序、长时间双连、通话 App 或不同 Mac / iPhone 组合做保证。
