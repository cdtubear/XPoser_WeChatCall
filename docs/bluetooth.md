# 遥控链路（TCP 8791 / BLE）

手机是遥控链路的唯一状态源。ESP32-C3 不保存 `call_id`，只发送按键意图；通话状态、当前联系人、接听/挂断结果都由手机维护并回传。

- **TCP 8791 为主链路**，设备主动连接；断线后自动重连。
- **BLE 常驻兜底**，与 TCP 同时可用时事件双发；手机按 `uid + sess + boot + seq` 去重。
- **最多 4 台设备**；一台 ESP32 的 TCP 与 BLE 两条链路按 `uid` 合并成一台逻辑设备。
- **只有主控能操作**：非主控可以握手、心跳、查好友、收状态，但 `act` 会返回 `not_primary`；主控离线也不自动移交，其他设备返回 `primary_offline`。
- 只有 App 设置页的总开关打开后，TCP 和 BLE 才会启动；不再有独立的 BLE 开关，也没有 HTTP `8790` 入口。

## 启用

1. 安装 APK，在 LSPosed 中启用模块并勾选 `com.tencent.mm`，重启微信。
2. 打开 App，进入“设置 → 连接与触发”，打开总开关。
3. Android 12+ 授予“附近的设备”权限（`BLUETOOTH_CONNECT` / `BLUETOOTH_ADVERTISE`）。
4. 设备端连接手机热点，网页填写手机地址、端口 `8791` 和 Token，再绑定按键。

设置页“遥控设备与主控”会列出每台设备的名称/别名、uid 尾号、固件、boot、TCP/BLE 链路和连接时长；列表内的“设为主控”用于手动切换，主控离线 5 分钟后仍保持只读，不会自动移交。

## BLE 参数

| 项目 | 值 |
| --- | --- |
| Service UUID | `6e400001-b5a3-f393-e0a9-e50e24dcca9e` |
| RX UUID（设备写入） | `6e400002-b5a3-f393-e0a9-e50e24dcca9e` |
| TX UUID（设备订阅 Notify） | `6e400003-b5a3-f393-e0a9-e50e24dcca9e` |
| CCCD | `00002902-0000-1000-8000-00805f9b34fb` |
| RX 属性 | Write / Write Without Response |
| TX 属性 | Notify |
| 建议 MTU | 247（ESP32 请求 247，手机侧常见 256） |

连接后设备必须**订阅 TX 的 CCCD**（写入 `01 00`），否则协议栈不会真正把 Notify 送到设备。手机侧进程内的订阅集合可能因服务重启丢失，因此发送时不只依赖该集合：协议栈实际发送成功即视为 BLE 链路可用，并在 CCCD 写入回调后 400ms 补发一次 `ready`。手机按 `MTU-3` 分片发送长帧，设备端 3 秒内未重组完成就丢弃整帧；BLE 心跳每 5 秒一次。

## 多设备与主控

1. 手机最多接受 4 台逻辑设备；第 5 台在 TCP 接入或 `hello` 阶段直接回 `error {r:"limit"}`，不静默踢掉已有设备。非主控设备离线超过 10 分钟后从列表移除并释放名额，主控记录保留用于手动切换提示。
2. 设备身份以 `uid` 为准；同一台设备的 TCP 与 BLE 链路合并，不重复计数。`dev` 只是显示名，不能当身份。
3. 第一次完成 `hello` 鉴权的设备自动成为主控，`uid` 持久化到 App；重启后仍由同一台设备控制。
4. App 列表可把任意**在线**设备设为主控；切换会递增 `epoch` 并广播 `role`。已排队但未执行的动作会在执行前取消，避免二次接听/挂断。
5. 主控离线后不自动移交。5 分钟后 App 只显示“保持只读，请手动切换”，所有非主控 `act` 继续返回 `primary_offline`。

## 帧格式

- 帧为 UTF-8 JSON，一行一帧，以 `\n` 结尾。
- 设备写入的首帧必须是 `hello`，其中带 Token 与 `uid`；Token 不正确时手机不回 `ready`。
- 所有 `act` 都带 `sess`、`boot`、`seq`；`seq` 由设备单调递增。
- 手机对每条 `act` 回 `ack`；执行后回 `res`，并持续推送 `state`。
- 手机对非主控的 `act` 回 `ack {r:"not_primary"}` 与 `res`，不进入执行队列。

### hello

```json
{"t":"hello","proto":2,"dev":"ESP32C3-Call","uid":"44:7B:30:88:D9:14","alias":"客厅盒子","fw":"1.4.26","boot":1476793917,"token":"<TOKEN>"}
```

`uid` 使用 ESP32 WiFi MAC，必须稳定；`alias` 可为空。旧固件没有 `uid` 时，手机只能接受一台旧设备，第二台返回 `legacy_single`。

### ready

```json
{"t":"ready","sess":"sf787ef51","bindVer":2,"ev":42,"now":1764560000000,"state":{"s":"IDLE"},"role":"primary","primaryUid":"44:7B:30:88:D9:14","primaryName":"客厅盒子","epoch":3,"devices":2}
```

- `role`：`primary` 可操作，`secondary` 只读。
- `primaryUid` / `primaryName`：当前主控。
- `epoch`：主控切换版本；App 切换主控时递增并广播 `role`。
- `devices`：当前已登记的设备数（含短暂离线设备，最多 4）。

### role

```json
{"t":"role","primaryUid":"44:7B:30:88:D9:14","primaryName":"客厅盒子","epoch":4}
```

设备收到后按自己的 `uid` 判断 `primary` / `secondary`，并更新网页上的“主控：是/否”。

### act

```json
{"t":"act","sess":"sf787ef51","boot":1476793917,"seq":18,"k":"C"}
```

`k` 取值：

| k | 说明 |
| --- | --- |
| `0`–`9` | 发起绑定好友的视频/语音通话；`type` 为 `video` 或 `voice` |
| `C` | 接听当前响铃来电 |
| `D` | 拒接响铃、挂断已接通、取消未接通去电 |

`k` 不是 `call` / `answer` / `end` 这类字符串；固件按键直接映射到上面的单字符值。

### ack / res

```json
{"t":"ack","seq":18,"r":"ok","via":"tcp"}
{"t":"res","seq":18,"r":"dialing","ms":3200,"detail":"正在发起通话","via":"tcp"}
```

`ack` 仍在收到 `act` 后立即返回。开启“发起前完整播报”时，`res` 要等播报结束、微信拉起后才返回，`ms` 通常约 3000–4000；关闭该开关时接近原值。设备在发出 `act` 后 150ms 内没收到 `ack`，会用同一 `seq` 重发一次；5 秒仍无结果就释放 pending。手机侧按 `uid + sess + boot + seq` 去重，同一条意图只执行一次。

错误码：

| r | 说明 |
| --- | --- |
| `not_primary` | 非主控设备尝试操作，已拒绝 |
| `primary_offline` | 主控已离线，严格手动，不自动移交 |
| `limit` | 第 5 台设备连接，超过上限 |
| `legacy_single` | 旧固件没有 `uid`，且已有设备，只允许单台 |
| `unauthorized` | Token / 会话 / boot 不匹配 |
| `busy` | 执行队列满、操作过快，或同一联系人正在发起/刚拨出不足 3 秒 |

### state

```json
{"t":"state","ev":43,"s":"RINGING","name":"张三","type":"voice","surf":"banner","last":"..."}
```

`s` 常见值：`IDLE`、`DIALING`、`RINGING`、`ANSWERED`、`ENDED`、`MISSED`、`REJECTED`。`surf` 表示微信当前界面形态（`full` / `banner` / `mini`）。所有已就绪链路都会收到 `state`，非主控也照常显示，只是不能操作。

### friends

设备网页请求好友列表时发送 `friends` 帧，手机回 `friends {t,id,ok,data|error}`；不再走旧 HTTP `/v1/friends`。非主控也允许只读查询。

## 鉴权

- `hello` 必须带 Token，值与 App 设置页“访问 Token”一致。
- Token 错误时只断开/不回 `ready`，不会执行任何通话动作。
- Token 在 BLE 与 TCP 上都是明文 JSON，建议只在可信设备保存，不要把 Token 写进公开固件或提交到仓库。
- 重置 Token 后，设备必须更新 Token 才能重新 `ready`。

## 兼容说明

- 本协议替代旧版 HTTP `8790` 的 `/v1/call`、`/v1/answer`、`/v1/end`、`/v1/incoming` 等接口。
- 旧接口、结果回调、IP 白名单和限流均已删除；`docs/openapi.yaml` 仅作为历史存档。
- 设备端实现见 `D:\project\Arduino\esp32-c3\wifi_keypad_hotpoint_ble_led`。
