$ErrorActionPreference = 'Stop'
$adb = 'D:\AndroidSdk\platform-tools\adb.exe'
$serial = '192.168.100.5:5555'
$art = Join-Path (Split-Path $PSScriptRoot -Parent) 'test-output'
New-Item -ItemType Directory -Force -Path $art | Out-Null
$csv = Join-Path $art 'matrix-full120.csv'
$log = Join-Path $art 'restore-sound.log'
$testPid = 27232
function W([string]$m) { Add-Content -LiteralPath $log -Value ("{0:HH:mm:ss} {1}" -f (Get-Date), $m) }
$deadline = (Get-Date).AddHours(6)
W "watcher start pid=$testPid"
while ((Get-Date) -lt $deadline) {
  $rows = 0
  if (Test-Path $csv) { $rows = @(Import-Csv $csv).Count }
  $proc = Get-Process -Id $testPid -ErrorAction SilentlyContinue
  if ($rows -ge 120) { W "rows=$rows reached 120"; break }
  if (-not $proc) { W "test process exited, rows=$rows"; break }
  Start-Sleep -Seconds 120
}
W 'stopping app to edit prefs'
& $adb -s $serial shell "am force-stop com.cdtubear.xpwechatcall" | Out-Null
Start-Sleep -Milliseconds 800
$cmd = 'run-as com.cdtubear.xpwechatcall sed -i ''s/name="voip_sound" value="false"/name="voip_sound" value="true"/'' shared_prefs/trigger_config.xml'
& $adb -s $serial shell $cmd
Start-Sleep -Milliseconds 800
& $adb -s $serial shell "am start -n com.cdtubear.xpwechatcall/.MainActivity" | Out-Null
Start-Sleep -Seconds 2
$check = (& $adb -s $serial shell "run-as com.cdtubear.xpwechatcall grep -E 'voip_sound' shared_prefs/trigger_config.xml") -join "`n"
W "verify: $check"
Write-Output "RESTORE_DONE rows=$rows check=$check"
