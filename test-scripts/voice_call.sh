#!/system/bin/sh
# 小米10 快捷发起微信语音通话（不负责接听/挂断）
# 用法：adb shell sh /data/local/tmp/voice_call.sh
# 可选：CONTACT=xiaoxiongzhijia 覆盖搜索拼音
CONTACT="${CONTACT:-xiaoxiongzhijia}"

# 亮屏，避免锁屏状态下点击无效
input keyevent 224 2>/dev/null
wm dismiss-keyguard 2>/dev/null
sleep 0.4

# 回到微信聊天列表：连续返回，清掉搜索页/聊天页/通话页
i=0
while [ $i -lt 3 ]; do
  case "$(dumpsys window 2>/dev/null | grep mCurrentFocus | head -1)" in
    *LauncherUI*) break ;;
  esac
  input keyevent 4
  sleep 0.45
  i=$((i+1))
done

# 如果已经在小熊之家聊天页，直接使用；否则搜索进入
if ! dumpsys window 2>/dev/null | grep mCurrentFocus | head -1 | grep -q ChattingUI; then
  input tap 90 2250
  sleep 0.4
  input tap 900 137
  sleep 0.6
  input text "$CONTACT"
  sleep 2
  input tap 540 484
  sleep 1.2
fi

# 打开 + 面板 -> 视频通话图标 -> 底部“语音通话”
input tap 1002 2248
sleep 0.5
# 加号面板可能停在上次翻到的第二页，先回到第一页
input swipe 200 1750 900 1750 250
sleep 0.3
input tap 648 1648
sleep 1.2
input tap 540 2090
sleep 0.4

echo "voice call triggered"
