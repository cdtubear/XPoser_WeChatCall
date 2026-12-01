param(
  [int]$Index = 1,
  [int]$AnswerDelayMs = 0,
  [int]$RowY = 300,
  [int]$RingTimeoutMs = 35000,
  [int]$EndDelayMs = 700,
  [ValidateSet('sleep','home')] [string]$Receiver = 'sleep',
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
if ($Receiver -eq 'home') {
  & $adb -s $mi10s shell input keyevent 224 > $null
  Start-Sleep -Milliseconds 400
  & $adb -s $mi10s shell input keyevent 3 > $null
  Start-Sleep -Milliseconds 700
} else {
  & $adb -s $mi10s shell input keyevent 223 > $null
  Start-Sleep -Milliseconds 800
}
# Screen-off is the realistic idle state, and forces WeChat through its call notification path
& $adb -s $mi10 shell "am force-stop com.tencent.mm" > $null
Start-Sleep -Milliseconds 400
& $adb -s $mi10 shell "am start -n com.tencent.mm/.ui.LauncherUI -f 0x04000000" > $null
Start-Sleep -Milliseconds 1400
# Search by pinyin; independent of chat-list ordering
& $adb -s $mi10 shell input tap 900 137
Start-Sleep -Milliseconds 600
& $adb -s $mi10 shell "input text xiaoxiongzhijia"
Start-Sleep -Milliseconds 1300
& $adb -s $mi10 shell input tap 540 470
Start-Sleep -Milliseconds 800
& $adb -s $mi10 shell input tap 1002 2248
Start-Sleep -Milliseconds 450
& $adb -s $mi10 shell input tap 676 1635
Start-Sleep -Milliseconds 500
& $adb -s $mi10 shell input tap 540 2040

$rec = [ordered]@{
  index=$Index; tag=$Tag; ring_detected=$false; ring_ms=0; call_id=''; ring_surface='';
  answered=$false; answer_ms=0; answer_detail='';
  ended=$false; end_ms=0; end_detail=''; final_state=''
}
$ringMs = 0
$v = Wait-ForState @('RINGING') $RingTimeoutMs ([ref]$ringMs)
$rec.ring_ms = $ringMs
if ($v -and $v.incoming -and $v.incoming.state -eq 'RINGING') {
  $rec.ring_detected = $true
  $rec.call_id = $v.incoming.call_id
  $rec.ring_surface = $v.incoming.surface
  if ($AnswerDelayMs -gt 0) { Start-Sleep -Milliseconds $AnswerDelayMs }
  $ansResponse = Post-Action '/api/answer' $v.incoming.call_id $v.incoming.epoch
  $answerMs = 0
  $after = Wait-ForState @('ANSWERED','ENDED','MISSED','REJECTED') 8000 ([ref]$answerMs)
  $rec.answer_ms = $answerMs
  if ($after -and $after.incoming -and $after.incoming.state -eq 'ANSWERED') {
    $rec.answered = $true
    $rec.answer_detail = $after.incoming.detail
    if ($EndDelayMs -gt 0) { Start-Sleep -Milliseconds $EndDelayMs }
    $endResponse = Post-Action '/api/end' $after.incoming.call_id $after.incoming.epoch
    $endMs = 0
    $ended = Wait-ForState @('ENDED','MISSED','REJECTED') 8000 ([ref]$endMs)
    $rec.end_ms = $endMs
    if ($ended -and $ended.incoming -and $ended.incoming.state -eq 'ENDED') {
      $rec.ended = $true
      $rec.end_detail = $ended.incoming.detail
      $rec.final_state = $ended.incoming.state
    } elseif ($ended -and $ended.incoming) {
      $rec.final_state = $ended.incoming.state
      $rec.end_detail = $ended.incoming.detail
    }
  } else {
    $rec.answer_detail = if ($after -and $after.incoming) { $after.incoming.detail } else { 'no incoming' }
    $rec.final_state = if ($after -and $after.incoming) { $after.incoming.state } else { '' }
  }
}
if (-not $rec.ended) {
  & $adb -s $mi10 shell input tap 540 2025
  Start-Sleep -Milliseconds 400
  & $adb -s $mi10 shell input tap 540 2110
  Start-Sleep -Milliseconds 500
}
[pscustomobject]$rec | ConvertTo-Json -Compress | Tee-Object -FilePath (Join-Path $art "cycle-$Index.json")
