param(
  [int]$Count = 6,
  [int]$AnswerDelayMs = 0,
  [int]$RingTimeoutMs = 15000,
  [int]$EndDelayMs = 2000,
  [int]$EndTimeoutMs = 8000,
  [int]$GapMs = 4000,
  [ValidateSet('awake','sleep')] [string]$Receiver = 'awake',
  [ValidateSet('voice','video')] [string]$Type = 'voice',
  [string]$Tag = 'seq'
)
$ErrorActionPreference = 'Stop'
$adb = 'D:\AndroidSdk\platform-tools\adb.exe'
$mi10 = '192.168.100.6:5555'
$mi10s = '192.168.100.5:5555'
$base = if ($env:XPW_TEST_BASE) { $env:XPW_TEST_BASE } else { 'http://192.168.100.5:5707' }
$art = Join-Path (Split-Path $PSScriptRoot -Parent) 'test-output'
New-Item -ItemType Directory -Force -Path $art | Out-Null
$debugLog = (Join-Path $art 'seq-debug.log')
function Dbg([string]$m) { Add-Content -LiteralPath $debugLog -Value ("{0:HH:mm:ss.fff} {1}" -f (Get-Date), $m) }
Dbg "start count=$Count type=$Type receiver=$Receiver"
$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
Invoke-WebRequest -Uri "$base/login" -Method Post -Body @{pass=$env:XPW_TEST_PASS} -WebSession $session -TimeoutSec 8 > $null
Dbg "login done"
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
    Start-Sleep -Milliseconds 1500
  }
  $elapsed.Value = $sw.ElapsedMilliseconds
  return $last
}
function Focus-Mi10 { (& $adb -s $mi10 shell "dumpsys window | grep mCurrentFocus | head -1") -join '' }
function Open-Chat {
  $f = Focus-Mi10
  if ($f -match 'ChattingUI') { return $true }
  # Get out of an outgoing call page, FTS search or contact card first.
  for ($j = 0; $j -lt 3; $j++) {
    & $adb -s $mi10 shell input keyevent 4 > $null
    Start-Sleep -Milliseconds 450
    $f = Focus-Mi10
    if ($f -match 'LauncherUI') { break }
  }
  # From the chat list, the top search entry is reliable; from other tabs go to the chat tab first.
  & $adb -s $mi10 shell input tap 90 2250 > $null
  Start-Sleep -Milliseconds 400
  & $adb -s $mi10 shell input tap 900 137 > $null
  Start-Sleep -Milliseconds 600
  & $adb -s $mi10 shell input text xiaoxiongzhijia > $null
  Start-Sleep -Milliseconds 2000
  & $adb -s $mi10 shell input tap 540 484 > $null
  Start-Sleep -Milliseconds 1200
  $f = Focus-Mi10
  return ($f -match 'ChattingUI')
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
    Dbg "cycle $i begin"
    if ($Receiver -eq 'awake') {
      & $adb -s $mi10s shell input keyevent 224 > $null
      Start-Sleep -Milliseconds 300
      & $adb -s $mi10s shell wm dismiss-keyguard > $null
      Start-Sleep -Milliseconds 300
      & $adb -s $mi10s shell input keyevent 3 > $null
      Start-Sleep -Milliseconds 600
    } else {
      & $adb -s $mi10s shell input keyevent 223 > $null
      Start-Sleep -Milliseconds 800
    }
    $rec.chat_ok = Open-Chat
    Dbg "cycle $i chat_ok=$($rec.chat_ok)"
    if (-not $rec.chat_ok) { $rec.note = 'chat not opened'; $results += [pscustomobject]$rec; Write-Output "cycle $i chat-fail"; continue }
    & $adb -s $mi10 shell input tap 1002 2248 > $null
    Start-Sleep -Milliseconds 500
    & $adb -s $mi10 shell input tap 648 1648 > $null
    Start-Sleep -Milliseconds 550
    if ($Type -eq 'video') {
      & $adb -s $mi10 shell input tap 540 1944 > $null
      # Video call opens the loudspeaker by default on both sides.
      Start-Sleep -Milliseconds 900
      & $adb -s $mi10 shell input tap 530 1780 > $null
    } else {
      & $adb -s $mi10 shell input tap 540 2080 > $null
    }
    $rec.trigger_ok = $true
    Dbg "cycle $i trigger sent"
    $ringMs = 0
    $v = Wait-ForState @('RINGING') $RingTimeoutMs ([ref]$ringMs)
    Dbg "cycle $i ring wait done $ringMs state=$($v.state)"
    $rec.ring_ms = $ringMs
    if (-not ($v -and $v.incoming -and $v.incoming.state -eq 'RINGING')) {
      $rec.note = 'no ringing'
      $rec.final_state = if ($v -and $v.incoming) { $v.incoming.state } else { '' }
      $results += [pscustomobject]$rec
      Write-Output "cycle $i no-ring"
      & $adb -s $mi10 shell input keyevent 4 > $null
      Start-Sleep -Milliseconds 500
      continue
    }
    $rec.ring_detected = $true
    $rec.call_id = $v.incoming.call_id
    $rec.ring_surface = $v.incoming.surface
    if ($AnswerDelayMs -gt 0) { Start-Sleep -Milliseconds $AnswerDelayMs }
    $ans = Post-Action '/api/answer' $v.incoming.call_id $v.incoming.epoch
    $answerMs = 0
    $after = Wait-ForState @('ANSWERED','ENDED','MISSED','REJECTED') 6000 ([ref]$answerMs)
    $rec.answer_ms = $answerMs
    if (-not ($after -and $after.incoming -and $after.incoming.state -eq 'ANSWERED')) {
      $rec.answer_detail = if ($after -and $after.incoming) { $after.incoming.detail } else { 'no incoming' }
      $rec.final_state = if ($after -and $after.incoming) { $after.incoming.state } else { '' }
      $results += [pscustomobject]$rec
      Write-Output "cycle $i answer-fail state=$($rec.final_state) detail=$($rec.answer_detail)"
      continue
    }
    $rec.answered = $true
    $rec.answer_detail = $after.incoming.detail
    if ($Type -eq 'video') {
      # The receiver also enters video with speaker on; turn its speaker off too.
      Start-Sleep -Milliseconds 400
      & $adb -s $mi10s shell input tap 530 1780 > $null
      Start-Sleep -Milliseconds 400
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
    Write-Output "cycle $i ok=$($rec.ok) ring=$($rec.ring_ms) answer=$($rec.answer_ms) end=$($rec.end_ms) detail=$($rec.end_detail)"
  } catch {
    $rec.note = $_.Exception.Message
    $results += [pscustomobject]$rec
    Write-Output "cycle $i error $($rec.note)"
  } finally {
    Start-Sleep -Milliseconds $GapMs
  }
}
$csv = (Join-Path $art "seq-$Tag.csv")
$json = (Join-Path $art "seq-$Tag.json")
$results | Export-Csv -Path $csv -NoTypeInformation -Encoding UTF8
$results | ConvertTo-Json -Depth 5 | Set-Content -Path $json -Encoding UTF8
$ok = @($results | Where-Object { $_.ok }).Count
Write-Output "WROTE $csv OK=$ok/$Count"
