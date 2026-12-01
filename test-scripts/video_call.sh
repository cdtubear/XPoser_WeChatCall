#!/system/bin/sh
# 小米10 快捷发起微信视频通话（拨出后自动关扬声器）
# 用法：adb shell sh /data/local/tmp/video_call.sh
CONTACT="${CONTACT:-xiaoxiongzhijia}"

input keyevent 224 2>/dev/null
wm dismiss-keyguard 2>/dev/null
sleep 0.4

i=0
while [ $i -lt 3 ]; do
  case "$(dumpsys window 2>/dev/null | grep mCurrentFocus | head -1)" in
    *LauncherUI*) break ;;
  esac
  input keyevent 4
  sleep 0.45
  i=$((i+1))
done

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

input tap 1002 2248
sleep 0.5
# 加号面板可能停在上次翻到的第二页，先回到第一页再点“视频通话”
input swipe 200 1750 900 1750 250
sleep 0.3
input tap 648 1648
sleep 0.55
input tap 540 1944
sleep 2

# 视频通话页：扬声器按钮在底部中间（540,1780）。默认外放，点一次切听筒。
# 用 uiautomator 的文本状态判断，避免盲目点成“开扬声器”。
input tap 530 1780
sleep 0.5
uiautomator dump /data/local/tmp/voip_ui.xml >/dev/null 2>&1
if grep -q "扬声器已开" /data/local/tmp/voip_ui.xml 2>/dev/null; then
  input tap 530 1780
fi
sleep 0.4

echo "video call triggered; speaker toggled to earpiece"
