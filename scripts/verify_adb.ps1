param(
    [string]$Serial = "",
    [string]$PairAddr = "",
    [string]$PairCode = "",
    [string]$ConnectAddr = "",
    [string]$ApkPath = ""
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoDir = Split-Path -Parent $ScriptDir
if (-not $ApkPath) {
    $ApkPath = Join-Path $RepoDir "app\build\outputs\apk\debug\app-debug.apk"
}

$Adb = if (Test-Path "C:\Tools\Android\platform-tools\adb.exe") {
    "C:\Tools\Android\platform-tools\adb.exe"
} else {
    (Get-Command adb -ErrorAction Stop).Source
}

function Invoke-Adb {
    $allArgs = @()
    if ($Serial) { $allArgs += @("-s", $Serial) }
    foreach ($a in $args) { $allArgs += "$a" }
    $output = & $Adb @allArgs 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "adb $($allArgs -join ' ') failed (exit=$LASTEXITCODE):`n$($output -join "`n")"
    }
    return ($output -join "`n")
}

function Invoke-BroadcastJson {
    param([string]$Component, [string]$Action)
    # Include FLAG_INCLUDE_STOPPED_PACKAGES (0x01000020) so freshly installed apps wake immediately.
    $raw = Invoke-Adb shell am broadcast -n $Component -a $Action -f 0x01000020
    $m = [regex]::Match($raw, 'data="(\{.*\})"')
    if (-not $m.Success) {
        throw "Broadcast $Action did not return JSON data=... payload. Raw output:`n$raw"
    }
    $unescaped = $m.Groups[1].Value -replace '\\"', '"'
    return ($unescaped | ConvertFrom-Json)
}

function Wait-ForCoreState {
    param([string]$TargetState, [int]$TimeoutSeconds = 10)
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    $lastStatus = $null
    while ((Get-Date) -lt $deadline) {
        $lastStatus = Invoke-BroadcastJson -Component "com.neoclash/.debug.DebugBootstrapReceiver" -Action "com.neoclash.debug.STATUS"
        if ($lastStatus.state -eq $TargetState) {
            return $lastStatus
        }
        Start-Sleep -Milliseconds 300
    }
    throw "Timed out waiting for state=$TargetState. Last status: $($lastStatus | ConvertTo-Json -Compress)"
}

function Get-TunFdCount {
    param([string]$ProcessPid)
    if (-not $ProcessPid) { return 0 }
    $allArgs = @()
    if ($Serial) { $allArgs += @("-s", $Serial) }
    $allArgs += @("shell", "run-as", "com.neoclash", "ls", "-l", "/proc/$ProcessPid/fd")
    $lsOut = (& $Adb @allArgs 2>$null) -join "`n"
    $matches = [regex]::Matches($lsOut, '(/dev/(net/)?tun\b|anon_inode:\[?tun\]?)')
    return $matches.Count
}

function Get-TotalPssKb {
    $mem = Invoke-Adb shell dumpsys meminfo com.neoclash
    $m = [regex]::Match($mem, 'TOTAL PSS:\s+(\d+)')
    if ($m.Success) { return [int]$m.Groups[1].Value }
    $m2 = [regex]::Match($mem, 'TOTAL\s+(\d+)')
    if ($m2.Success) { return [int]$m2.Groups[1].Value }
    return -1
}

if ($PairAddr -and $PairCode) {
    Write-Host "[0/5] Pairing wireless ADB at $PairAddr..." -ForegroundColor Cyan
    & $Adb pair $PairAddr $PairCode
    if ($LASTEXITCODE -ne 0) { throw "adb pair failed" }
}
if ($ConnectAddr) {
    Write-Host "[0/5] Connecting wireless ADB at $ConnectAddr..." -ForegroundColor Cyan
    & $Adb connect $ConnectAddr
    if ($LASTEXITCODE -ne 0) { throw "adb connect failed" }
}

$devicesRaw = (& $Adb devices) -join "`n"
$onlineSerials = @()
foreach ($line in ($devicesRaw -split "`r?`n")) {
    if ($line -match '^(\S+)\s+device$') {
        $onlineSerials += $Matches[1]
    }
}
if ($onlineSerials.Count -eq 0) {
    Write-Host "No online ADB device detected." -ForegroundColor Yellow
    Write-Host "Enable Developer Options -> Wireless Debugging on S25 Edge / Tab S10+, then run:" -ForegroundColor Yellow
    Write-Host "  .\scripts\verify_adb.ps1 -PairAddr <IP:PORT> -PairCode <CODE> -ConnectAddr <IP:PORT>" -ForegroundColor Gray
    exit 1
}
if (-not $Serial) {
    if ($onlineSerials.Count -gt 1) {
        throw "Multiple ADB devices connected ($($onlineSerials -join ', ')); pass -Serial explicitly."
    }
    $Serial = $onlineSerials[0]
}
if (-not (Test-Path $ApkPath)) {
    throw "APK not found at $ApkPath. Run .\gradlew.bat :app:assembleDebug first."
}

Write-Host "Target device: $Serial" -ForegroundColor Green

Write-Host "[1/5] Installing Debug APK & provisioning zero-dialog permissions..." -ForegroundColor Cyan
Invoke-Adb install -r $ApkPath | Out-Null
Invoke-Adb shell pm grant com.neoclash android.permission.POST_NOTIFICATIONS | Out-Null
Invoke-Adb shell dumpsys deviceidle whitelist +com.neoclash | Out-Null
Invoke-Adb shell cmd appops set com.neoclash ACTIVATE_VPN allow | Out-Null
# Launch MainActivity once to clear Android's initial stopped/notLaunched package state after install.
Invoke-Adb shell am start -W -n com.neoclash/.ui.MainActivity | Out-Null
Invoke-Adb logcat -b crash -c | Out-Null

Write-Host "[2/5] Bootstrapping test profile & verifying App Shortcuts..." -ForegroundColor Cyan
$boot = Invoke-BroadcastJson -Component "com.neoclash/.debug.DebugBootstrapReceiver" -Action "com.neoclash.debug.BOOTSTRAP"
$token = $boot.token
if (-not $token) { throw "Bootstrap returned empty broadcast token" }

$shortcutsDump = Invoke-Adb shell cmd shortcut get-shortcuts --user 0 com.neoclash
foreach ($pattern in @(
    '(vpn_connect|shortcut_connect_short)',
    '(vpn_disconnect|shortcut_disconnect_short)',
    '(vpn_toggle|shortcut_toggle_short)'
)) {
    if ($shortcutsDump -notmatch $pattern) {
        throw "Missing registered App Shortcut ($pattern) in cmd shortcut get-shortcuts"
    }
}

Write-Host "[3/5] Triggering black-box CONNECT & verifying kernel tun interface..." -ForegroundColor Cyan
Invoke-Adb shell am broadcast -n com.neoclash/.service.AutomationReceiver -a com.neoclash.action.CONNECT --es token $token | Out-Null
$activeStatus = Wait-ForCoreState -TargetState "ACTIVE" -TimeoutSeconds 12
if ($activeStatus.port -le 0 -or -not $activeStatus.goRunning -or $activeStatus.error) {
    throw "Invalid ACTIVE status: $($activeStatus | ConvertTo-Json -Compress)"
}

$ipAddr = Invoke-Adb shell ip -4 addr
if ($ipAddr -notmatch '198\.18\.0\.1/30') {
    throw "Expected kernel TUN address 198.18.0.1/30 missing from ip -4 addr:`n$ipAddr"
}

Write-Host "[4/5] Running 5x hot-reload FD leak audit & measuring ACTIVE PSS..." -ForegroundColor Cyan
$appPid = (Invoke-Adb shell pidof com.neoclash).Trim()
if (-not $appPid) { throw "Failed to resolve pidof com.neoclash" }
$baselineTunFds = Get-TunFdCount -ProcessPid $appPid
if ($baselineTunFds -lt 1) {
    throw "Expected >= 1 /dev/tun FD in /proc/$appPid/fd while ACTIVE, found $baselineTunFds"
}

for ($i = 1; $i -le 5; $i++) {
    Invoke-Adb shell am broadcast -n com.neoclash/.service.AutomationReceiver -a com.neoclash.action.RELOAD --es token $token | Out-Null
    Start-Sleep -Milliseconds 800
    $st = Wait-ForCoreState -TargetState "ACTIVE" -TimeoutSeconds 6
    if ($st.error) { throw "Reload #$i reported error: $($st.error)" }
}

$afterReloadTunFds = Get-TunFdCount -ProcessPid $appPid
if ($afterReloadTunFds -gt $baselineTunFds) {
    throw "TUN FD leak detected after 5 reloads! baseline=$baselineTunFds after=$afterReloadTunFds"
}
$activePssKb = Get-TotalPssKb

Write-Host "[5/5] Testing DISCONNECT + duplicate STOPPED disconnect (6s FGS timeout survival)..." -ForegroundColor Cyan
Invoke-Adb shell am broadcast -n com.neoclash/.service.AutomationReceiver -a com.neoclash.action.DISCONNECT --es token $token | Out-Null
$stoppedStatus = Wait-ForCoreState -TargetState "STOPPED" -TimeoutSeconds 8
if ($stoppedStatus.goRunning) {
    throw "goRunning still true after DISCONNECT"
}

Start-Sleep -Milliseconds 400
$ipAfterStop = Invoke-Adb shell ip -4 addr
if ($ipAfterStop -match '198\.18\.0\.1/30') {
    throw "Kernel TUN address 198.18.0.1/30 still present after DISCONNECT"
}
$afterStopPid = ((& $Adb -s $Serial shell pidof com.neoclash 2>$null) -join "").Trim()
$afterStopTunFds = Get-TunFdCount -ProcessPid $afterStopPid
if ($afterStopTunFds -ne 0) {
    throw "Expected 0 /dev/tun FDs after DISCONNECT, found $afterStopTunFds"
}

# Fire duplicate DISCONNECT while already STOPPED and wait past Android's 5s FGS timeout window.
Invoke-Adb shell am broadcast -n com.neoclash/.service.AutomationReceiver -a com.neoclash.action.DISCONNECT --es token $token | Out-Null
Start-Sleep -Seconds 6

$crashLog = Invoke-Adb shell logcat -b crash -d
if ($crashLog -match 'com\.neoclash|ForegroundServiceDidNotStartInTimeException|FATAL EXCEPTION') {
    throw "Crash detected in logcat:`n$crashLog"
}
$stoppedPssKb = Get-TotalPssKb

Write-Host ""
Write-Host "=== NeoClash Wireless ADB Verification PASSED ===" -ForegroundColor Green
Write-Host ("  Controller Port   : 127.0.0.1:{0}" -f $activeStatus.port)
Write-Host ("  TUN FDs (base/5x/stop): {0} -> {1} -> {2}" -f $baselineTunFds, $afterReloadTunFds, $afterStopTunFds)
Write-Host ("  ACTIVE TOTAL PSS  : {0:N1} MiB ({1} KB)" -f ($activePssKb / 1024.0), $activePssKb)
Write-Host ("  STOPPED TOTAL PSS : {0:N1} MiB ({1} KB)" -f ($stoppedPssKb / 1024.0), $stoppedPssKb)
