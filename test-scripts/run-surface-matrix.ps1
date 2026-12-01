param(
  [int]$PerCell = 10,
  [int]$PauseEvery = 3,
  [int]$PauseMs = 120000,
  [int]$RingTimeoutMs = 20000,
  [int]$ActionTimeoutMs = 8000,
  [int]$EndDelayMs = 4000,
  [int]$GapMs = 60000,
  [int]$SurfacePrepTimeoutMs = 12000,
  [string]$Tag = 'surface120',
  [switch]$Smoke,
  [string[]]$Shapes = @('full','banner','mini'),
  [string[]]$Types = @('voice','video'),
  [string[]]$Modes = @('answer','reject')
)
$ErrorActionPreference = 'Stop'
$Shapes = @($Shapes | ForEach-Object { $_ -split ',' } | Where-Object { $_ })
$Types = @($Types | ForEach-Object { $_ -split ',' } | Where-Object { $_ })
$Modes = @($Modes | ForEach-Object { $_ -split ',' } | Where-Object { $_ })
$adb = 'D:\AndroidSdk\platform-tools\adb.exe'
$mi10 = '192.168.100.6:5555'
$mi10s = '192.168.100.5:5555'
$base = if ($env:XPW_TEST_BASE) { $env:XPW_TEST_BASE } else { 'http://192.168.100.5:5707' }
$art = Join-Path (Split-Path $PSScriptRoot -Parent) 'test-output'
New-Item -ItemType Directory -Force -Path $art | Out-Null
$log = Join-Path $art "matrix-$Tag.log"
$csv = Join-Path $art "matrix-$Tag.csv"
$results = @()
$attemptsSincePause = 0
$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
function Dbg([string]$m) { Add-Content -LiteralPath $log -Value ("{0:HH:mm:ss.fff} {1}" -f (Get-Date), $m) }
function Adb([string]$serial, [string]$cmd) { (& $adb -s $serial shell $cmd 2>&1) -join "`n" }
function Get-Voip {
  try { (Invoke-WebRequest -Uri "$base/api/voip" -WebSession $session -TimeoutSec 5).Content | ConvertFrom-Json }
  catch { return $null }
}
function Get-Surface {
  $v = Get-Voip
  if ($v -and $v.incoming) { return [string]$v.incoming.surface }
  return ''
}
function Get-Focus10 {
  return (Adb $mi10s "dumpsys window | grep mCurrentFocus | head -1").Trim()
}
function Wait-Surface([string]$want, [int]$timeoutMs) {
  $sw = [Diagnostics.Stopwatch]::StartNew()
  $last = ''
  while ($sw.ElapsedMilliseconds -lt $timeoutMs) {
    $last = Get-Surface
    if ($last -eq $want) { return @{ok=$true; ms=$sw.ElapsedMilliseconds; surface=$last} }
    Start-Sleep -Milliseconds 250
  }
  return @{ok=$false; ms=$sw.ElapsedMilliseconds; surface=$last}
}
function Prepare-Surface([string]$want) {
  $s = Get-Surface
  $start = $s
  if ($s -eq $want) { return @{ok=$true; detail="already $want"; start=$start} }
  if ($want -eq 'full') {
    $w = Wait-Surface 'full' $SurfacePrepTimeoutMs
    if ($w.ok) { return @{ok=$true; detail="start=$start end=full"; start=$start} }
    $f = Get-Focus10
    if ($f -match 'VideoActivity') {
      return @{ok=$true; detail="start=$start focus=VideoActivity surface-not-reported"; start=$start}
    }
    return @{ok=$false; detail="start=$start end=$($w.surface) focus=$f"; start=$start}
  }
  if ($want -eq 'mini') {
    # 来电刚响时 surface 可能还没上报，先等它变成 full，再点左上角最小化。
    $w0 = Wait-Surface 'full' 8000
    $s = if ($w0.ok) { 'full' } else { Get-Surface }
    if ($s -ne 'full') {
      $f = Get-Focus10
      if ($f -match 'VideoActivity') { $s = 'full' }
    }
    if ($s -eq 'full') {
      $before = Join-Path $art 'surface-mini-before.png'
      & $adb -s $mi10s exec-out screencap -p > $before
      Adb $mi10s 'input tap 100 185' | Out-Null
      Start-Sleep -Milliseconds 500
      $w = Wait-Surface 'mini' $SurfacePrepTimeoutMs
      if (-not $w.ok) {
        $after = Join-Path $art 'surface-mini-after.png'
        & $adb -s $mi10s exec-out screencap -p > $after
        Adb $mi10s 'input tap 95 180' | Out-Null
        Start-Sleep -Milliseconds 500
        $w = Wait-Surface 'mini' $SurfacePrepTimeoutMs
      }
      return @{ok=$w.ok; detail="start=full end=$($w.surface)"; start='full'}
    }
    return @{ok=$false; detail="start=$s end=$s"; start=$s}
  }
  if ($want -eq 'banner' -and $s -eq 'full') {
    # 微信在前台聊天/列表时来电会走顶部横幅；先从全屏页退到微信前台再观察。
    Adb $mi10s 'input keyevent 3' | Out-Null
    Start-Sleep -Milliseconds 1000
    $w = Wait-Surface 'banner' $SurfacePrepTimeoutMs
    return @{ok=$w.ok; detail="start=$start end=$($w.surface)"; start=$start}
  }
  if ($want -eq 'banner') {
    $w = Wait-Surface 'banner' $SurfacePrepTimeoutMs
    if ($w.ok) { return @{ok=$true; detail="start=$start end=banner"; start=$start} }
    $f = Get-Focus10
    if ($f -match 'LauncherUI|ChattingUI') {
      # surface 只在形态变化/命令执行时上报；新来电刚响时可能还是空，
      # 但微信已在前台，来电实际走顶部悬浮横幅。
      return @{ok=$true; detail="start=$start focus=wechat-foreground surface-pending"; start=$start}
    }
    return @{ok=$false; detail="start=$start end=$($w.surface) focus=$f"; start=$start}
  }
}
function Wait-State([string[]]$states, [int]$timeoutMs) {
  $sw = [Diagnostics.Stopwatch]::StartNew()
  $last = $null
  while ($sw.ElapsedMilliseconds -lt $timeoutMs) {
    $last = Get-Voip
    if ($last -and $last.incoming -and ($states -contains $last.incoming.state)) {
      $script:lastWaitMs = $sw.ElapsedMilliseconds
      return $last
    }
    $left = 200 - $sw.ElapsedMilliseconds
    if ($left -gt 50) { Start-Sleep -Milliseconds ([math]::Min($left, 150)) }
  }
  $script:lastWaitMs = $sw.ElapsedMilliseconds
  return $last
}
function Post-Action([string]$path, $incoming) {
  $body = @{call_id=$incoming.call_id; epoch=$incoming.epoch} | ConvertTo-Json -Compress
  try {
    return (Invoke-WebRequest -Uri "$base$path" -Method Post -ContentType 'application/json' -Body $body -WebSession $session -TimeoutSec 5).Content
  } catch { return "ERROR: $($_.Exception.Message)" }
}
function Ensure-WeChatAlive([string]$serial) {
  $wpid = (Adb $serial "dumpsys activity processes | grep -E 'ProcessRecord.*com.tencent.mm/u0a' | head -1").Trim()
  if (-not $wpid) {
    Adb $serial 'monkey -p com.tencent.mm 1' | Out-Null
    Start-Sleep -Seconds 3
    $wpid = (Adb $serial "dumpsys activity processes | grep -E 'ProcessRecord.*com.tencent.mm/u0a' | head -1").Trim()
  }
  return [bool]$wpid
}
function Set-ReceiverShape([string]$shape) {
  $alive = Ensure-WeChatAlive $mi10s
  if (-not $alive) { return @{ok=$false; detail='wechat not alive'} }
  if ($shape -in @('full','banner','mini')) {
    # 只有上一通残留通话页时才重启微信；正常结束的通话不重启进程，
    # 避免频繁 force-stop 让微信通知 Hook 还没就绪就错过来电。
    $f = (Adb $mi10s "dumpsys window | grep mCurrentFocus | head -1")
    if ($f -match 'VideoActivity') {
      Adb $mi10s 'am force-stop com.tencent.mm' | Out-Null
      Start-Sleep -Milliseconds 800
      Adb $mi10s 'monkey -p com.tencent.mm 1' | Out-Null
      Start-Sleep -Seconds 3
    }
  }
  if ($shape -eq 'awake' -or $shape -eq 'full' -or $shape -eq 'mini') {
    Adb $mi10s 'input keyevent 224' | Out-Null
    Start-Sleep -Milliseconds 300
    Adb $mi10s 'wm dismiss-keyguard' | Out-Null
    Start-Sleep -Milliseconds 400
    Adb $mi10s 'input keyevent 3' | Out-Null
    Start-Sleep -Milliseconds 700
  } elseif ($shape -eq 'banner') {
    # 微信在前台时来电会走顶部悬浮横幅，而不是全屏 Activity。
    Adb $mi10s 'input keyevent 224' | Out-Null
    Start-Sleep -Milliseconds 300
    Adb $mi10s 'wm dismiss-keyguard' | Out-Null
    Start-Sleep -Milliseconds 400
    Adb $mi10s 'monkey -p com.tencent.mm 1' | Out-Null
    Start-Sleep -Milliseconds 1800
    Adb $mi10s 'input tap 90 2250' | Out-Null
    Start-Sleep -Milliseconds 600
  } elseif ($shape -eq 'locked') {
    # 锁屏形态最容易在长间隔后变成“通知面板+熄屏”：
    # 先确保亮屏，收起通知面板，再重新锁屏并确认 keyguard 真的在。
    for ($k = 0; $k -lt 2; $k++) {
      Adb $mi10s 'input keyevent 224' | Out-Null
      Start-Sleep -Milliseconds 800
      Adb $mi10s 'cmd statusbar collapse' | Out-Null
      Start-Sleep -Milliseconds 300
      Adb $mi10s 'input keyevent 26' | Out-Null
      Start-Sleep -Milliseconds 700
      Adb $mi10s 'input keyevent 224' | Out-Null
      Start-Sleep -Milliseconds 1000
      Adb $mi10s 'cmd statusbar collapse' | Out-Null
      Start-Sleep -Milliseconds 300
      $kg = (Adb $mi10s "dumpsys window | grep -E 'mDreamingLockscreen=true|mShowingLockscreen=true|isKeyguardShowing=true' | head -1")
      if ($kg) { break }
    }
  } else {
    Adb $mi10s 'input keyevent 223' | Out-Null
    Start-Sleep -Milliseconds 1200
  }
  $power = (Adb $mi10s "dumpsys power | grep 'mWakefulness=' | head -1")
  $keyguard = (Adb $mi10s "dumpsys window | grep -E 'mDreamingLockscreen|mShowingLockscreen|isKeyguardShowing' | head -3")
  $awake = $power -match 'mWakefulness=Awake'
  $asleep = $power -match 'mWakefulness=Asleep'
  $lockedNow = ($keyguard -match 'mDreamingLockscreen=true|mShowingLockscreen=true|isKeyguardShowing=true')
  if ($shape -eq 'awake' -or $shape -eq 'full' -or $shape -eq 'banner' -or $shape -eq 'mini') {
    $ok = $awake -and (-not $lockedNow)
  } elseif ($shape -eq 'locked') { $ok = $awake -and $lockedNow }
  else { $ok = $asleep }
  return @{ok=$ok; detail="power=$([regex]::Match($power,'mWakefulness=\w+').Value); keyguard=$($lockedNow)"}
}
function Ensure-Mi10Ready {
  Adb $mi10 'input keyevent 224' | Out-Null
  Start-Sleep -Milliseconds 300
  Adb $mi10 'wm dismiss-keyguard' | Out-Null
  Start-Sleep -Milliseconds 300
  # 每轮从干净的微信主界面开始：清掉上一轮残留的通话页/搜索页，
  # 也避免上一通未结束的去电把下一通顶掉。
  Adb $mi10 'am force-stop com.tencent.mm' | Out-Null
  Start-Sleep -Milliseconds 800
  Adb $mi10 'monkey -p com.tencent.mm 1' | Out-Null
  Start-Sleep -Milliseconds 2800
}
function Focus-Mi10 { (Adb $mi10 "dumpsys window | grep mCurrentFocus | head -1").Trim() }
function Open-Chat {
  $f = Focus-Mi10
  if ($f -match 'ChattingUI') { return $true }
  if ($f -match 'VideoActivity') {
    # 上一轮异常留在通话页：先用 D 等价命令结束远端通话，再强制重启微信。
    $v = Get-Voip
    if ($v -and $v.incoming -and ($v.incoming.state -in @('RINGING','ANSWERED'))) {
      Post-Action '/api/end' $v.incoming | Out-Null
      Start-Sleep -Milliseconds 2000
    }
    Adb $mi10 'am force-stop com.tencent.mm' | Out-Null
    Start-Sleep -Milliseconds 800
    Adb $mi10 'monkey -p com.tencent.mm 1' | Out-Null
    Start-Sleep -Milliseconds 2500
  }
  for ($j = 0; $j -lt 3; $j++) {
    Adb $mi10 'input keyevent 4' | Out-Null
    Start-Sleep -Milliseconds 450
    $f = Focus-Mi10
    if ($f -match 'LauncherUI') { break }
  }
  # 必须先把微信拉到前台；桌面左下角 (90,2250) 是电话图标，不是微信 Tab。
  Adb $mi10 'monkey -p com.tencent.mm 1' | Out-Null
  Start-Sleep -Milliseconds 1500
  Adb $mi10 'input tap 90 2250' | Out-Null
  Start-Sleep -Milliseconds 400
  Adb $mi10 'input tap 900 137' | Out-Null
  Start-Sleep -Milliseconds 600
  Adb $mi10 'input text xiaoxiongzhijia' | Out-Null
  Start-Sleep -Milliseconds 2000
  Adb $mi10 'input tap 540 484' | Out-Null
  Start-Sleep -Milliseconds 1300
  $f = Focus-Mi10
  if ($f -match 'ChattingUI') { return $true }
  # one retry: return to list, reopen search
  Adb $mi10 'input keyevent 4' | Out-Null
  Start-Sleep -Milliseconds 500
  Adb $mi10 'input tap 90 2250' | Out-Null
  Start-Sleep -Milliseconds 400
  Adb $mi10 'input tap 900 137' | Out-Null
  Start-Sleep -Milliseconds 500
  Adb $mi10 'input text xiaoxiongzhijia' | Out-Null
  Start-Sleep -Milliseconds 1600
  Adb $mi10 'input tap 540 484' | Out-Null
  Start-Sleep -Milliseconds 1200
  $f = Focus-Mi10
  return ($f -match 'ChattingUI')
}
function VideoSpeakerOffMi10 {
  Start-Sleep -Milliseconds 1200
  $dump = Adb $mi10 'uiautomator dump /sdcard/win.xml >/dev/null 2>&1; cat /sdcard/win.xml'
  if ($dump -match '扬声器已关') { return $true }
  Adb $mi10 'input tap 530 1780' | Out-Null
  Start-Sleep -Milliseconds 500
  $dump = Adb $mi10 'uiautomator dump /sdcard/win.xml >/dev/null 2>&1; cat /sdcard/win.xml'
  if ($dump -match '扬声器已关') { return $true }
  if ($dump -match '扬声器已开') {
    Adb $mi10 'input tap 530 1780' | Out-Null
    Start-Sleep -Milliseconds 500
    $dump = Adb $mi10 'uiautomator dump /sdcard/win.xml >/dev/null 2>&1; cat /sdcard/win.xml'
  }
  return ($dump -match '扬声器已关')
}
function TriggerCall([string]$type) {
  Adb $mi10 'input tap 1002 2248' | Out-Null
  Start-Sleep -Milliseconds 500
  Adb $mi10 'input tap 648 1648' | Out-Null
  Start-Sleep -Milliseconds 550
  if ($type -eq 'video') {
    Adb $mi10 'input tap 540 1944' | Out-Null
    $spk = VideoSpeakerOffMi10
    return @{ok=$true; detail="speaker_off=$spk"}
  } else {
    Adb $mi10 'input tap 540 2080' | Out-Null
    return @{ok=$true; detail='voice'}
  }
}
function Save-Results {
  $results | Export-Csv -Path $csv -NoTypeInformation -Encoding UTF8
  $results | ConvertTo-Json -Depth 6 | Set-Content -Path ($csv -replace '\.csv$','.json') -Encoding UTF8
}
Dbg "START PerCell=$PerCell Smoke=$Smoke PauseEvery=$PauseEvery PauseMs=$PauseMs"
Invoke-WebRequest -Uri "$base/login" -Method Post -Body @{pass=$env:XPW_TEST_PASS} -WebSession $session -TimeoutSec 8 > $null
Dbg 'login done'
$shapes = $Shapes
$types = $Types
$modes = $Modes
foreach ($shape in $shapes) {
  foreach ($type in $types) {
    foreach ($mode in $modes) {
      for ($i = 1; $i -le $PerCell; $i++) {
        $rec = [ordered]@{
          index=$i; tag=$Tag; shape=$shape; type=$type; mode=$mode;
          ok=$false; screen_ok=$false; screen_detail=''; chat_ok=$false; alive=$false;
          trigger_ok=$false; trigger_detail=''; ring_detected=$false; ring_ms=0;
          call_id=''; ring_surface=''; surface_target=$shape; surface_at_ring='';
          surface_prep_ok=$false; surface_prep_detail='';
          pressed_c=$false; pressed_d=$false;
          answered=$false; answer_ms=0; answer_detail='';
          rejected=$false; ended=$false; end_ms=0; end_detail=''; final_state=''; note=''
        }
        Dbg "BEGIN $shape/$type/$mode #$i"
        try {
          $alive = Ensure-WeChatAlive $mi10s
          $rec.alive = $alive
          if (-not $alive) { $rec.note='receiver wechat dead'; Dbg 'receiver wechat dead'; continue }
          $sc = Set-ReceiverShape $shape
          $rec.screen_ok = [bool]$sc.ok
          $rec.screen_detail = $sc.detail
          if (-not $sc.ok) { $rec.note="screen shape not confirmed: $($sc.detail)"; Dbg $rec.note; continue }
          Ensure-Mi10Ready
          $rec.chat_ok = Open-Chat
          if (-not $rec.chat_ok) { $rec.note='chat not opened'; Dbg 'chat not opened'; continue }
          $tr = TriggerCall $type
          $rec.trigger_ok = [bool]$tr.ok
          $rec.trigger_detail = $tr.detail
          Dbg "trigger $shape/$type/$mode #$i $($tr.detail)"
          $ring = Wait-State @('RINGING') $RingTimeoutMs
          if (-not ($ring -and $ring.incoming -and $ring.incoming.state -eq 'RINGING')) {
            $rec.final_state = if ($ring -and $ring.incoming) { $ring.incoming.state } else { '' }
            $rec.note = 'no ringing'
            Dbg "no ringing $shape/$type/$mode #$i state=$($rec.final_state)"
            continue
          }
          $rec.ring_detected = $true
          $rec.ring_ms = $script:lastWaitMs
          $rec.call_id = $ring.incoming.call_id
          $rec.ring_surface = $ring.incoming.surface
          $rec.surface_at_ring = [string]$ring.incoming.surface
          if ($shape -in @('full','banner','mini')) {
            $sp = Prepare-Surface $shape
            $rec.surface_prep_ok = [bool]$sp.ok
            $rec.surface_prep_detail = $sp.detail
            if (-not $sp.ok) {
              $rec.note = "surface prep failed: $($sp.detail)"
              Dbg "surface prep failed target=$shape start=$($sp.start) detail=$($sp.detail)"
              Post-Action '/api/end' $ring.incoming | Out-Null
              Start-Sleep -Milliseconds 1500
              continue
            }
            Dbg "surface ready target=$shape detail=$($sp.detail)"
          }
          if ($mode -eq 'answer') {
            $rec.pressed_c = $true
            $ans = Post-Action '/api/answer' $ring.incoming
            $after = Wait-State @('ANSWERED','ENDED','MISSED','REJECTED') $ActionTimeoutMs
            $rec.answer_ms = $script:lastWaitMs
            if (-not ($after -and $after.incoming -and $after.incoming.state -eq 'ANSWERED')) {
              $rec.final_state = if ($after -and $after.incoming) { $after.incoming.state } else { '' }
              $rec.answer_detail = if ($after -and $after.incoming) { $after.incoming.detail } else { 'no state' }
              $rec.note = "answer failed: $($rec.answer_detail)"
              Dbg "answer failed $shape/$type #$i state=$($rec.final_state) detail=$($rec.answer_detail)"
              continue
            }
            $rec.answered = $true
            $rec.answer_detail = $after.incoming.detail
            if ($type -eq 'video') {
              Start-Sleep -Milliseconds 1200
              Adb $mi10s 'input tap 530 1780' | Out-Null
              Start-Sleep -Milliseconds 700
              if ($i -eq 1) {
                $shot = Join-Path $art "matrix-$shape-video-answered.png"
                & $adb -s $mi10s exec-out screencap -p > $shot
              }
            }
            Start-Sleep -Milliseconds $EndDelayMs
            $rec.pressed_d = $true
            $end = Post-Action '/api/end' $after.incoming
            $ended = Wait-State @('ENDED','MISSED','REJECTED') $ActionTimeoutMs
            $rec.end_ms = $script:lastWaitMs
            if ($ended -and $ended.incoming) {
              $rec.final_state = $ended.incoming.state
              $rec.end_detail = $ended.incoming.detail
              $rec.ended = ($ended.incoming.state -eq 'ENDED')
            }
            $rec.ok = ($rec.answered -and $rec.ended)
            Dbg "answer/hangup $shape/$type #$i ok=$($rec.ok) final=$($rec.final_state) detail=$($rec.end_detail)"
          } else {
            $rec.pressed_d = $true
            $rej = Post-Action '/api/end' $ring.incoming
            $ended = Wait-State @('REJECTED','ENDED','MISSED') $ActionTimeoutMs
            if ($ended -and $ended.incoming) {
              $rec.final_state = $ended.incoming.state
              $rec.end_detail = $ended.incoming.detail
              $rec.rejected = ($ended.incoming.state -eq 'REJECTED')
              $rec.ended = ($ended.incoming.state -eq 'ENDED')
            }
            # 拒接成功：必须从 RINGING 直接进入 REJECTED，且没有 ANSWERED
            $rec.ok = $rec.rejected
            Dbg "reject $shape/$type #$i ok=$($rec.ok) final=$($rec.final_state) detail=$($rec.end_detail)"
          }
        } catch {
          $rec.note = $_.Exception.Message
          Dbg "ERROR $shape/$type/$mode #$i $($rec.note)"
        } finally {
          $results += [pscustomobject]$rec
          Save-Results
          $attemptsSincePause++
          if ($shape -eq 'locked' -and $mode -eq 'reject') {
            # 锁屏拒接后，微信偶尔停在“已拒绝”的锁屏通话页，
            # 下一通会静默不响铃；重启微信进程，保证下一通从干净状态进入。
            Adb $mi10s 'am force-stop com.tencent.mm' | Out-Null
            Start-Sleep -Milliseconds 800
            Adb $mi10s 'monkey -p com.tencent.mm 1' | Out-Null
            Start-Sleep -Seconds 3
          }
          if ($type -eq 'video') {
            # 视频通话的 VideoActivity 更容易留在活动栈里，复用旧 Activity
            # 会让下一通没有新的生命周期事件，App 可能一直等不到 RINGING。
            Adb $mi10s 'am force-stop com.tencent.mm' | Out-Null
            Start-Sleep -Milliseconds 800
            Adb $mi10s 'monkey -p com.tencent.mm 1' | Out-Null
            Start-Sleep -Seconds 3
          }
          Start-Sleep -Milliseconds $GapMs
          if ($attemptsSincePause -ge $PauseEvery) {
            $attemptsSincePause = 0
            Dbg "PAUSE $PauseMs ms for wechat call rate limit"
            Start-Sleep -Milliseconds $PauseMs
          }
        }
      }
    }
  }
}
$ok = @($results | Where-Object { $_.ok }).Count
$delivered = @($results | Where-Object { $_.ring_detected }).Count
Dbg "END rows=$($results.Count) delivered=$delivered ok=$ok"
Write-Output "WROTE $csv rows=$($results.Count) delivered=$delivered ok=$ok"
