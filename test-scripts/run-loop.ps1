param(
  [int]$Count = 10,
  [int]$AnswerDelayMs = 0,
  [int]$RingTimeoutMs = 25000,
  [int]$EndDelayMs = 2000,
  [int]$EndTimeoutMs = 12000,
  [int]$GapMs = 5000,
  [ValidateSet('awake','sleep')] [string]$Receiver = 'awake',
  [ValidateSet('voice','video')] [string]$Type = 'voice',
  [string]$Tag = ''
)
$ErrorActionPreference = 'Stop'
$adb = 'D:\AndroidSdk\platform-tools\adb.exe'
$mi10 = '192.168.100.6:5555'
$mi10s = '192.168.100.5:5555'
$base = if ($env:XPW_TEST_BASE) { $env:XPW_TEST_BASE } else { 'http://192.168.100.5:5707' }
$art = Join-Path (Split-Path $PSScriptRoot -Parent) 'test-output'
New-Item -ItemType Directory -Force -Path $art | Out-Null
$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
Invoke-WebRequest -Uri "$base/login" -Method Post -Body @{pass=$env:XPW_TEST_PASS} -WebSession $session -TimeoutSec 8 > $null
function Get-Voip { (Invoke-WebRequest -Uri "$base/api/voip" -WebSession $session -TimeoutSec 8).Content | ConvertFrom-Json }
function Post-Action([string]$path, [string]$callId, [long]$epoch) {
  $body = @{call_id=$callId; epoch=$epoch} | ConvertTo-Json -Compress
  (Invoke-WebRequest -Uri "$base$path" -Method Post -ContentType 'application/json' -Body $body -WebSession $session -TimeoutSec 8).Content
}
function Wait-ForState([string[]]$states, [int]$timeoutMs, [ref]$elapsed) {
  $sw = [Diagnostics.Stopwatch]::StartNew()
  $last = $null
  while ($sw.ElapsedMilliseconds -lt $timeoutMs) {
    try { $last = Get-Voip } catch { Start-Sleep -Milliseconds 300; continue }
    if ($last.incoming -and ($states -contains $last.incoming.state)) {
      $elapsed.Value = $sw.ElapsedMilliseconds
      return $last
    }
    Start-Sleep -Milliseconds 250
  }
  $elapsed.Value = $sw.ElapsedMilliseconds
  return $last
}
function Focus-Mi10 { (& $adb -s $mi10 shell "dumpsys window | grep mCurrentFocus | head -1") -join '' }
function Ensure-Chat {
  $focus = Focus-Mi10
  if ($focus -match 'ChattingUI') { return $true }
  & $adb -s $mi10 shell input keyevent 4 > $null
  Start-Sleep -Milliseconds 400
  & $adb -s $mi10 shell "am force-stop com.tencent.mm" > $null
  Start-Sleep -Milliseconds 400
  & $adb -s $mi10 shell "am start -n com.tencent.mm/.ui.LauncherUI -f 0x04000000" > $null
  Start-Sleep -Milliseconds 1500
  # land on the chat tab, otherwise search may open the Channels webview
  & $adb -s $mi10 shell input tap 90 2250 > $null
  Start-Sleep -Milliseconds 500
  & $adb -s $mi10 shell input tap 900 137 > $null
  Start-Sleep -Milliseconds 700
  & $adb -s $mi10 shell input text xiaoxiongzhijia > $null
  Start-Sleep -Milliseconds 2000
  & $adb -s $mi10 shell input tap 540 484 > $null
  Start-Sleep -Milliseconds 1200
  $focus = Focus-Mi10
  return ($focus -match 'ChattingUI')
}

$results = @()
for ($i = 1; $i -le $Count; $i++) {
  $rec = [ordered]@{
    index=$i; tag=$Tag; type=$Type; receiver=$Receiver; ok=$false; chat_ok=$false; trigger_ok=$false;
    ring_detected=$false; ring_ms=0; call_id=''; ring_surface='';
    answered=$false; answer_ms=0; answer_detail='';
    ended=$false; end_ms=0; end_detail=''; final_state=''; note=''
  }
  try {
    if ($Receiver -eq 'awake') {
      & $adb -s $mi10s shell input keyevent 224 > $null
      Start-Sleep -Milliseconds 400
      & $adb -s $mi10s shell wm dismiss-keyguard > $null
      Start-Sleep -Milliseconds 400
      & $adb -s $mi10s shell input keyevent 3 > $null
      Start-Sleep -Milliseconds 600
    } else {
      & $adb -s $mi10s shell input keyevent 223 > $null
      Start-Sleep -Milliseconds 800
    }
    $rec.chat_ok = Ensure-Chat
    if (-not $rec.chat_ok) { $rec.note = 'chat not opened'; $results += [pscustomobject]$rec; continue }
    & $adb -s $mi10 shell input tap 1002 2248 > $null
    Start-Sleep -Milliseconds 500
    & $adb -s $mi10 shell input tap 648 1648 > $null
    Start-Sleep -Milliseconds 550
    if ($Type -eq 'video') {
      & $adb -s $mi10 shell input tap 540 1944 > $null
    } else {
      & $adb -s $mi10 shell input tap 540 2080 > $null
    }
    $rec.trigger_ok = $true
    $ringMs = 0
    $v = Wait-ForState @('RINGING') $RingTimeoutMs ([ref]$ringMs)
    $rec.ring_ms = $ringMs
    if (-not ($v -and $v.incoming -and $v.incoming.state -eq 'RINGING')) {
      $rec.note = 'no ringing'
      $rec.final_state = if ($v -and $v.incoming) { $v.incoming.state } else { '' }
      $results += [pscustomobject]$rec
      continue
    }
    $rec.ring_detected = $true
    $rec.call_id = $v.incoming.call_id
    $rec.ring_surface = $v.incoming.surface
    if ($AnswerDelayMs -gt 0) { Start-Sleep -Milliseconds $AnswerDelayMs }
    $ans = Post-Action '/api/answer' $v.incoming.call_id $v.incoming.epoch
    $answerMs = 0
    $after = Wait-ForState @('ANSWERED','ENDED','MISSED','REJECTED') 8000 ([ref]$answerMs)
    $rec.answer_ms = $answerMs
    if (-not ($after -and $after.incoming -and $after.incoming.state -eq 'ANSWERED')) {
      $rec.answer_detail = if ($after -and $after.incoming) { $after.incoming.detail } else { 'no incoming' }
      $rec.final_state = if ($after -and $after.incoming) { $after.incoming.state } else { '' }
      $results += [pscustomobject]$rec
      continue
    }
    $rec.answered = $true
    $rec.answer_detail = $after.incoming.detail
    if ($Type -eq 'video') {
      # WeChat video calls default to speaker; turn it off as soon as the call page appears.
      Start-Sleep -Milliseconds 150
      & $adb -s $mi10 shell input tap 880 2025 > $null
      Start-Sleep -Milliseconds 300
    }
    if ($EndDelayMs -gt 0) { Start-Sleep -Milliseconds $EndDelayMs }
    $end = Post-Action '/api/end' $after.incoming.call_id $after.incoming.epoch
    $endMs = 0
    $ended = Wait-ForState @('ENDED','MISSED','REJECTED') $EndTimeoutMs ([ref]$endMs)
    $rec.end_ms = $endMs
    if ($ended -and $ended.incoming) {
      $rec.final_state = $ended.incoming.state
      $rec.end_detail = $ended.incoming.detail
      $rec.ended = ($ended.incoming.state -eq 'ENDED')
    }
    $rec.ok = ($rec.answered -and $rec.ended)
    $results += [pscustomobject]$rec
  } catch {
    $rec.note = $_.Exception.Message
    $results += [pscustomobject]$rec
  } finally {
    try {
      & $adb -s $mi10 shell input keyevent 4 > $null
      Start-Sleep -Milliseconds 400
      & $adb -s $mi10 shell input keyevent 4 > $null
    } catch {}
    Start-Sleep -Milliseconds $GapMs
  }
}
$stamp = if ($Tag) { $Tag } else { (Get-Date -Format 'yyyyMMdd-HHmmss') }
$csv = (Join-Path $art "loop-$stamp.csv")
$json = (Join-Path $art "loop-$stamp.json")
$results | Export-Csv -Path $csv -NoTypeInformation -Encoding UTF8
$results | ConvertTo-Json -Depth 5 | Set-Content -Path $json -Encoding UTF8
"WROTE $csv"
$results | Format-Table index,ok,ring_ms,answer_ms,end_ms,final_state,note -AutoSize | Out-String
