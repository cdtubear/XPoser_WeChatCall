# XPWeChatCall - 微信快捷通话

当前版本：**1.3.19**（versionCode `26120121`），配套 ESP32-C3 固件 **1.4.26**。

通过 Xposed 模块在桌面为好友创建独立图标，点击图标一步直达微信视频/语音通话；同时把手机作为遥控链路的唯一状态源，接收 ESP32-C3 遥控器的数字键、C（接听）和 D（挂断/拒接）意图。

> 旧版内置 HTTP `8790`、`/v1/*` 接口、IP 白名单、限流和结果回调已经全部删除。`docs/openapi.yaml` 仅作为历史存档，不再对应当前代码。

## 架构

```text
桌面快捷方式 / 桌面控件 ─┐
ESP32 数字键 / C / D ────┴→ TriggerService → TriggerApi → VoipStore
                                      ↑                    │
                               TCP 8791 / BLE              ↓
                                      └──── state/res ── 微信 Hook → 通话界面
```

- **手机是唯一状态源**：设备不保存 `call_id`，只发按键意图；接听、挂断、去电和当前联系人状态都由手机维护并回传。
- **双链路常驻**：TCP `8791` 为主链路，BLE 为兜底链路；两条链路同时可用时事件双发，手机按 `uid + sess + boot + seq` 去重。
- **多设备主控**：最多 4 台设备；一台 ESP32 的 TCP+BLE 按 `uid` 合并。只有主控能拨号/接听/拒接/挂断，非主控只读；主控离线 5 分钟后仍严格手动，不自动移交。
- **设备无状态**：按键在 150ms 内没收到 `ack` 会用同一 `seq` 重发一次；手机只执行一次。
- **网页只做配置/绑定/OTA/诊断**：设备网页保留“测试呼叫”，不再作为实时状态源，也不再访问手机旧 HTTP 接口。

## 功能

- 从微信读取好友列表（镜像导入），支持按备注或 wxid 搜索。
- 为好友创建桌面快捷方式，图标默认使用微信头像；支持 1×1 / 2×2 / 4×4 桌面控件。
- 点击快捷方式或控件发起视频/语音通话。
- 发起通话前完整播报：“发起前完整播报”开启时，先播完“正在给××打视频/语音电话”再拨出；关闭时不播报、不等待，直接发起。
- 微信来电播报、带“接听”按钮的通知；支持通知/全屏/悬浮横幅三种来电形态。
- 来电接通后自动切扬声器：声音总开关开启时通话音量最大并走扬声器，关闭时保持微信默认听筒。
- 同一联系人防连点：发起播报/拉起期间再次触发直接忽略；真正拨出后 3 秒内同一联系人也不会重复发起，不同联系人不受影响。
- ESP32-C3 遥控：数字键发起绑定好友通话，C 接听，D 拒接/挂断/取消未接通去电。
- root 看门狗保活：心跳文件超过 90 秒未更新时自动拉起前台服务。
- root 锁屏唤醒 + 自动解锁（仅滑动锁）。
- 检查更新：从 GitHub Releases 拉取新版本，校验签名后安装。

## 界面预览

![首页](imgs/001.jpg?20260711)

![设置](imgs/002.jpg?20260711)

更多图片：[imgs](imgs/README.md)

## 环境要求

- Android 11+（minSdk 30）。
- 已安装 LSPosed / EdXposed 等 Xposed 框架。
- 已安装微信，LSPosed 作用域勾选 `com.tencent.mm`。
- 遥控与看门狗功能需要 root；仅用桌面快捷方式不需要 root。
- 来电播报需要通知权限和系统中文 TTS 引擎。
- 使用“检查更新”自升级时需要允许安装未知应用。

## 安装与使用

1. 安装 APK，在 LSPosed 中启用模块并勾选 `com.tencent.mm`，重启微信（必要时重启手机）。
2. 打开 App，点击“导入好友”读取微信好友列表。
3. 选择好友，创建桌面图标或添加快捷方式/控件。
4. 固件烧录 `1.4.26` 后，让 ESP32 连上手机热点；在设备网页填写手机热点网关地址（默认 `192.168.10.1`）、端口 `8791` 和 App 中的 Token，再绑定数字键。
5. 按数字键发起通话，按 C 接听，按 D 拒接/挂断。多台设备时在“连接与触发 → 遥控设备与主控”里选择一台在线设备设为主控。

### 获取好友 wxid

优先使用 App 内的“导入好友”。模块挂钩微信 WCDB 连接，读取 `rcontact` 表后通过 ContentProvider 回传，不需要解密数据库，也不需要 root。

导入失败时，可先从聊天信息或数据库工具获取 wxid，再手动添加。

## 遥控协议

### TCP

- 手机监听 `8791`，最多 4 条 TCP 连接；设备主动连接。
- 设备首帧 `hello {proto, dev, uid, alias, fw, boot, token}`；手机回 `ready {sess, bindVer, ev, now, state, role, primaryUid, primaryName, epoch, devices}` 和状态快照。
- 设备意图：`act {sess, boot, seq, k, wxid?, name?, type?}`，`k` 为 `0`–`9` / `C` / `D`。
- 手机回执：`ack {seq, r, via}`、`res {seq, r, ms, detail, via}`、`state {t, ev, s, name, type, surf, last}`；切换主控时广播 `role`。
- 非主控 `act` 返回 `not_primary`；主控离线返回 `primary_offline`；第 5 台设备返回 `limit`。
- 好友列表通过 `friends` 帧请求，不再走旧 HTTP。

### BLE

| 项目 | 值 |
| --- | --- |
| Service UUID | `6e400001-b5a3-f393-e0a9-e50e24dcca9e` |
| RX（设备写入） | `6e400002-b5a3-f393-e0a9-e50e24dcca9e` |
| TX（设备订阅 Notify） | `6e400003-b5a3-f393-e0a9-e50e24dcca9e` |
| CCCD | `00002902-0000-1000-8000-00805f9b34fb` |

连接后必须订阅 TX 的 CCCD，否则手机不会发送响应。BLE 长帧按 `MTU-3` 分片，设备端 3 秒内未重组完成即丢弃；BLE 心跳每 5 秒一次。完整帧说明见 [docs/bluetooth.md](docs/bluetooth.md)。

## 设置页

- **连接与触发**：总开关、Token、TCP/BLE 链路状态、最多 4 台遥控设备列表与“设为主控”。
- **来电与播报**：来电播报开关、播报声音、发起前完整播报、接通后自动扬声器、试听；测试时可把 `voip_sound` 设为 `false`，快速拨出时可把 `outgoing_announce_before` 设为 `false`。
- **设备与诊断**：root 看门狗、自动解锁、Hook/服务状态和原始诊断。
- **关于与更新**：版本、检查更新、项目主页。

## 静音测试

需要全程无声时，不要使用“免打扰-无干扰”（`zen_mode=2`），否则微信来电可能不响铃、不出现接听界面，模块也收不到来电事件。

正确做法：

1. `zen_mode=0`。
2. 铃声、系统、媒体、通知、DTMF 等音频流音量设为 0。
3. 接收机 `voip_sound=false`；要连发起播报也跳过，同时设 `outgoing_announce_before=false`。
4. 发起视频通话后把扬声器切到听筒。

## 构建

```powershell
$env:JAVA_HOME = 'D:\project\XPoser_WeChatCall\.tools\jdk17\jdk-17.0.2'
& 'D:\project\XPoser_WeChatCall\src\gradlew.bat' -p 'D:\project\XPoser_WeChatCall\src' assembleDebug --console=plain
```

产物：`src/app/build/outputs/apk/debug/app-debug.apk`。

release 签名通过 `XP_KEYSTORE_FILE`、`XP_KEYSTORE_PASSWORD`、`XP_KEY_ALIAS`、`XP_KEY_PASSWORD` 注入；缺失时只产出 unsigned 包。GitHub Actions 会在 push `main`/PR 时构建 debug APK，push `v*` tag 时构建签名 release。

## 测试与验收

真机验收步骤、P0–P3 结果和五通电话问题定位见：

`D:\project\Arduino\esp32-c3\P0-P3验收与测试.md`

测试脚本归档及用途见 [test-scripts/README.md](test-scripts/README.md)。

1.2.4 → 1.3.0 的发布说明见 [docs/releases/v1.3.0.md](docs/releases/v1.3.0.md)。

## 许可证

[Apache License 2.0](LICENSE)
