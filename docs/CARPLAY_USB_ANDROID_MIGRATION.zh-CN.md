# CarPlay USB 有线连接与重连迁移方案

以已经通过 iPhone 真机验证的 Python 实现为移植基准。App 按其顺序实现 USB 建链、主动断开、连接中取消、原线重连和拔插恢复。已配对场景以用户提供的 Python 2–3 秒作为 Android 迁移验收目标。直接进入移植，真机测试验收 App 的实现。

## 1. 按 Python 顺序建立连接

| 顺序 | Python 行为 | App 源码调整 |
| --- | --- | --- |
| 1. USB 模式与权限 | 打开当前 iPhone，发现 CarPlay 复合配置。配置没有暴露时发送 `0x52`，等新枚举。选择目标配置并 claim USBMUX。 | 复用 `IphoneUsbLifecycle`、`IphoneUsbHost`、`WiredRecoveryPolicy` 和 `UsbConfigurationSelection`。完整配置直接进入选择和 claim，缺失时走已有有界模式切换。重枚举后重新取得当前设备和权限。接口与端点按描述符发现，Python 样本的配置为 6。 |
| 2. USBMUX → NCM | 完成 USBMUX version/setup，随后 claim NCM control/data，设置数据 alt 并取得主机 MAC。 | 在 `CarPlayController.openDataPaths()` / `runStack()` 调整顺序。先完成 `Iap2UsbMuxHost.open()`，再通过 `NcmFunctionDiscovery`、`NcmUsbBridge.open()` 打开 NCM。两个 Android USB handle 都由本次 attempt 管理。 |
| 3. 先启动 NCM 数据面 | claim 完成后马上启动 NCM 的读写、IPv6 邻居发现探针及 AirPlay listener，再进入 Lockdown。RS/NS 探针与后续控制握手并行。 | 将选定后端的 attach、NCM RX/TX 和监听启动移到 Lockdown 之前。通过同一 NCM 写路径驱动等效 RS/NS 探针，采用 Python 的 20 ms 启动写预算。后端维持唯一 NCM 收发所有者，USB 短超时仍可在后续循环重试。把完整 bulk-OUT 成功记为 link open。监听就绪与 NCM 首次 OUT 成功各自记录，等待监听就绪即可继续握手。 |
| 4. Lockdown → carkit | 有记录直接 `StartSession`、TLS、`StartService`。无记录先 Pair 并保存。 | 复用 `LockdownPairingClient`、`LockdownCarKitClient` 与 `AirPlayPersistence`。Android 沿用自己的 Lockdown 记录、主机身份、AirPlay pairing 和 MFi 配置。只有已用记录被明确以 `InvalidHostID` 或 `InvalidPairRecord` 拒绝，才清记录并重新 Pair 一次。取消、信任等待、锁屏及传输异常维持各自结果。 |
| 5. iAP2 → `0x4301` | carkit 打开后，iAP2 进入 NORMAL，走 Identification 和 MFi。收到 `0x4300` 后发送首次 `0x4301`。 | 复用 `Iap2Session`、`Iap2WiredControlClient`。endpoint 取已经启动的实际监听端口、link-local 地址、NCM MAC 及现有 AirPlay 身份。发送成功时记录单调时间供补发判定。控制握手返回后进入本次启动等待。链路可在请求之后才变得可写。 |
| 6. AirPlay 会话建立 | iPhone 通过 NCM 连入 AirPlay，完成 pair-verify 并进入会话。Python 以 pair-verify 或首帧结束启动等待。 | 迁移同一启动等待判据。AirPlay listener 用本次 attempt 接收认证成功和首帧事件。App 界面继续通过当前 attempt 的 `RECORD` 更新连接状态，性能验收量到首帧。 |

Android 通过现有 `WiredBackendSelector` 按配置选择 VPN 或 USERSPACE。两者执行同一启动顺序，复用各自的 NCM 和 AirPlay 服务实现。Windows/libusb0、浏览器界面和 Python 测试身份属于原验证环境。 [Python 连接编排](../tools/usb-probe/carplay_viewer/server.py) · [USBMUX](../tools/usb-probe/libusb0_mux.py) · [NCM](../tools/usb-probe/carplay_viewer/ncm_data.py) · [Lockdown 与 iAP2](../tools/usb-probe/iap2_lockdown.py) · [Android 控制器](../shared/src/main/java/com/shilapi/xcertplay/orchestration/CarPlayController.kt#L2536)

## 2. 移植主动断开和连接中取消

`CarPlayController.close()` 和失败出口共用一次关闭事务。由后台执行，先作废 attempt 和定时器，拒绝新工作并唤醒正在等的 USB、Lockdown 和 iAP2 操作。迟到的回调只能关闭自己取得的资源。

1. **关控制流。** USB 仍在线时，先关闭 carkit 及其 Lockdown 流，保留 USBMUX 让 FIN 提交出站。
2. **关 AirPlay 并发送 FIN。** 停止 accept。主动关闭健康连接时采用对应后端的 TCP graceful close，保留 NCM 直到关闭帧经有界排空交给 USB。USERSPACE 把结束会话与释放 `SessionNetwork` 拆开，VPN 在断开 bridge 和 TUN 前完成其会话关闭。半开连接用取消路径。拔线或关闭超时时执行本地回收。
3. **释放 USB。** 依序退出数据面，关闭 NCM 接口/handle、USBMUX host 和它的 USB 连接。未完成的 open/claim 和未移交的流也由原 owner 回收。正常断开保留 iPhone 当前配置。
4. **确认已释放。** 只有底层资源实际释放后才发布 `released`。Activity 收到重连时可记录一个待执行意图，等真实释放后才 open/claim；等待超时期间继续阻止重入。这是 Android 对 Python 关闭顺序的所有权适配，用于覆盖 Android 异步回调和两个 USB handle。发送 FIN 与本地释放各自记录，抓包用于验收是否实际出站。

`LockdownCarKitClient.openService()` 失败前已经打开的 TLS/服务流也要在移交之前关闭。App 的 AirPlay accept 目前使用 `resetOnClose`，旧会话的主动关闭路径需改为显式 graceful close。 [Python teardown](../tools/usb-probe/carplay_viewer/server.py) · [Controller close](../shared/src/main/java/com/shilapi/xcertplay/orchestration/CarPlayController.kt#L830) · [AirPlay lease](../shared/src/main/java/com/shilapi/xcertplay/network/AirPlaySessionHost.kt#L167)

## 3. 移植重连与启动恢复

| 情况 | App 行为 |
| --- | --- |
| 原线立即重连、隔 5 秒或 10 秒重连 | 上次释放后立即开始新 attempt。完整配置下直接打开当前枚举，重新完成 USBMUX、NCM、carkit 和 iAP2，沿用已保存的 PairRecord。 |
| 首次 `0x4301` 后链路才打开 | 链路打开后安静满 2 秒且当前监听口没有 TCP 尝试时，补发一次。已见 TCP、认证成功或链路早于请求打开时，完成补发判定。保持原请求的 endpoint。 |
| 已见 TCP 但 AirPlay 会话未就绪 | 继续等 pair-verify 或首帧。按 Python 默认 30 秒启动等待执行。有线迁移路径使用这一等待窗口，补发仍在同一个启动尝试内。 |
| 真正启动超时 | 作废本次 attempt、完成释放，再用可取消的 1 秒等待启动一次完整重试。同一个连接意图总计两次尝试。Activity 层统一消耗这一个预算，重试中保留现有 USB 枚举和权限检查。第二次超时后报告失败。 |
| 用户主动取消 | 取消当前等待、补发和待执行重试。回收结束后保持断开，下一次明确的连接意图重新建链。 |
| 实际拔插 | 旧枚举和它的资源全部作废。用新枚举重新授权和打开；配对记录可继续复用。 |

在 `WiredStartAgain` 保留 2 秒条件与单次补发，在 `WiredStartWatchdog` 接入 Python 的启动完成事件和 30 秒窗口，在 `CarPlayHostActivity` 接入最多一次的有线超时重试。保留 Python 的 TCP 行为，监听端接受新 SYN，旧四元组按现有网络栈的 RST 语义处理，正常关闭保留 TCP 状态。 [补发逻辑](../shared/src/main/java/com/shilapi/xcertplay/orchestration/WiredStartAgain.kt) · [启动看门狗](../shared/src/main/java/com/shilapi/xcertplay/orchestration/WiredStartWatchdog.kt) · [Activity 重连入口](../common/src/main/java/com/shilapi/xcertplay/CarPlayHostActivity.kt#L6164) · [Python TCP 栈](../tools/usb-probe/carplay_viewer/tcp_stack.py)

## 4. App 改动顺序

| 顺序 | 位置与交付 |
| --- | --- |
| 1. USB 建链 | `CarPlayController.kt` 调整 USBMUX → NCM claim → 数据面监听及收发 → Lockdown → iAP2 的调用顺序。`NcmUsbBridge.kt` 与现有后端接入同写路径的启动探针。 |
| 2. 主动关闭与取消 | `CarPlayController.kt`、`LockdownCarKitClient.kt`、`AirPlaySessionHost.kt`、`CarPlaySessionService.kt`、`CarPlayVpnService.kt` 实现控制流关闭、AirPlay FIN 出站和资源释放完成信号。 |
| 3. 重连和回退 | `CarPlayHostActivity.kt`、`WiredSessionMemory.kt`、`WiredRecoveryPolicy.kt` 让 open/claim 等待真实释放。`WiredStartWatchdog.kt` 和 `Iap2WiredControlClient.kt` 对齐启动条件与补发，再由 Activity 落实一次重试。 |
| 4. 真机验收 | 使用已有的信任记录和 App 连接入口，确认连接顺序、耗时、重连与取消结果。 |

## 5. 验收

- **连接速度**。以已配对 App 从点击连接到首帧 P50 ≤ 3 秒为目标，记录 P95、最大值和失败次数。分别测冷启动、原线重连和实际拔插。日志保留首次 `0x4301`、完整 NCM OUT、认证、`RECORD` 和首帧时点。人工信任时间单列。
- **断开与重连**。覆盖正常连接后主动断开，以及在 USB、等待信任、`0x4301` 已发、TCP 已连等阶段中断。在 0/5/10 秒下重连到首帧，确认旧资源先释放、有效配对复用、用户取消后无重试。注入启动超时，确认最多重试一次。
- **既有实测依据**。Python 已完成 0/5/10 秒重连各 3 轮和另外 12 轮稳定会话、连接中打断复测。原始记录用于确认移植基准。Android 按上述用例验收实际结果。 [实测文档](../tools/docs/CARPLAY-RECONNECT.md) · [会话指南](../tools/docs/CARPLAY-WIRED-SESSION-GUIDE.md) · [Python 真机记录](../tools/docs/reconnect-results.json)

实施后运行仓库指定的 Android 单测、Lint 和构建命令。Windows 使用 `gradlew.bat`。

```sh
./gradlew :shared:testDebugUnitTest :common:testDebugUnitTest :home:testDebugUnitTest \
  :mobile:lintDebug :home:lintDebug :maphost:lintDebug \
  :mobile:assembleDebug :home:assembleDebug :maphost:assembleDebug --stacktrace
```
