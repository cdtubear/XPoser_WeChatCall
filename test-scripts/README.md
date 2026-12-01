# 测试脚本归档

这些脚本来自 1.2.4 → 1.3.x 的真机联调，保留用于复现实验，不一定适配当前版本。

## 运行前准备

- Android SDK：脚本默认使用 `D:\AndroidSdk\platform-tools\adb.exe`，换机器时请修改 `$adb`。
- 设备：默认 `.5 = 192.168.100.5:5555`（接收机）、`.6 = 192.168.100.6:5555`（发送机）。
- 旧测试服务：脚本默认访问 `http://192.168.100.5:5707`，这是 1.3.0 之前的内置 HTTP 测试服务；当前 1.3.19 已删除该 HTTP 接口，直接运行会连接失败。
- 登录口令不再写入仓库。运行 PowerShell 脚本前设置：
  ```powershell
  $env:XPW_TEST_PASS = '你的测试口令'
  $env:XPW_TEST_BASE = 'http://192.168.100.5:5707'  # 可选
  ```
- 输出统一写入仓库根目录的 `test-output/`，该目录已被 `.gitignore` 排除。

## 脚本说明

| 脚本 | 作用 |
| --- | --- |
| `run-cycle.ps1` | 跑一轮来电测试：准备接收机页面、用 `.6` 发起语音/视频、等待响铃、按延迟接听或拒绝、等待结束并记录耗时。适合单次冒烟。 |
| `run-loop.ps1` | 连续跑 N 轮来电测试，支持响铃超时、接听延迟、结束等待、轮间隔，以及接收机亮屏/锁屏。用于稳定性回归。 |
| `run-seq.ps1` | 顺序执行 N 轮语音/视频测试，逐轮记录状态和耗时；调试日志写到 `test-output/seq-debug.log`，结果写 CSV/JSON。 |
| `run-matrix.ps1` | 组合矩阵：`awake/locked/sleep` × `voice/video` × `answer/reject`，默认每格 10 次、每 3 格暂停；输出 `matrix-*.csv/json/log`。 |
| `run-surface-matrix.ps1` | 来电界面形态矩阵：`full/banner/mini` × `voice/video` × `answer/reject`，用于验证全屏、悬浮横幅、小窗三种形态的接听/拒绝。 |
| `restore-sound.ps1` | 一次性测试守护：等待矩阵结果达到 120 行或测试进程退出后，停止 App、把 `voip_sound` 改回 `true` 并重启校验。 |
| `ota_upload.py` | 登录旧测试服务并上传固件 bin，走 `/api/ota/upload`；固件路径可用 `XPW_FW_BIN` 覆盖，默认指向 1.4.22。 |
| `video_call.sh` | 不依赖模块 App，直接在 `.5` 上亮屏、回微信首页、打开指定联系人聊天、点“视频通话”；用于对照测试。 |
| `voice_call.sh` | 同上，发起语音通话；不负责接听/挂断。 |

## 已知失效点

`run-cycle.ps1`、`run-loop.ps1`、`run-seq.ps1`、`run-matrix.ps1`、`run-surface-matrix.ps1`、`restore-sound.ps1`、`ota_upload.py` 依赖已删除的 5707 HTTP 服务，只能作为历史测试流程参考。

`video_call.sh`、`voice_call.sh` 依赖微信界面坐标和联系人搜索拼音，微信版本或分辨率变化后需要重新校准。
