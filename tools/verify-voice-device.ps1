param(
    [string]$Serial = $env:XIAOD_ADB_SERIAL,
    [string]$Apk = "app/build/outputs/apk/debug/app-debug.apk",
    [string]$AdbPath = "",
    [switch]$NonInteractive
)

$ErrorActionPreference = "Stop"
if (-not $Serial) {
    throw "Pass -Serial <adb_device_serial> or set XIAOD_ADB_SERIAL."
}
$root = Split-Path -Parent $PSScriptRoot

function Resolve-Adb {
    param([string]$Explicit)
    if ($Explicit -and (Test-Path -LiteralPath $Explicit)) {
        return $Explicit
    }
    $fromPath = Get-Command adb -ErrorAction SilentlyContinue
    if ($fromPath) {
        return $fromPath.Source
    }
    $candidates = @(
        $(if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME "platform-tools\adb.exe" }),
        $(if ($env:ANDROID_SDK_ROOT) { Join-Path $env:ANDROID_SDK_ROOT "platform-tools\adb.exe" }),
        "E:\android-sdk\platform-tools\adb.exe"
    ) | Where-Object { $_ }
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) {
            return $candidate
        }
    }
    throw "adb executable not found. Pass -AdbPath or add platform-tools to PATH."
}

$adb = Resolve-Adb -Explicit $AdbPath
if (-not (Test-Path -LiteralPath (Join-Path $root $Apk))) {
    throw "APK not found: $(Join-Path $root $Apk)"
}

$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$evidence = Join-Path $root "build\voice-device-evidence\$stamp"
New-Item -ItemType Directory -Force -Path $evidence | Out-Null
$apkPath = (Resolve-Path (Join-Path $root $Apk)).Path
$localHash = (Get-FileHash -LiteralPath $apkPath -Algorithm SHA256).Hash

function Invoke-Adb {
    & $adb -s $Serial @args 2>&1
}

$devices = (& $adb devices 2>&1 | Out-String)
if ($devices -notmatch "(?m)^$([regex]::Escape($Serial))\s+device\b") {
    Write-Host "Device $Serial not connected. Connect USB debugging and retry." -ForegroundColor Yellow
    Write-Host "adb devices output:"
    $devices
    exit 2
}

Write-Host "Installing $apkPath ..."
Invoke-Adb install -r $apkPath | Tee-Object -FilePath (Join-Path $evidence "install.txt")

$installedPathLine = (Invoke-Adb shell pm path com.xiaod.agent | Out-String).Trim()
$installedPath = ($installedPathLine -split "`n" | Select-Object -First 1) -replace '^package:', '' -replace "`r", "" -replace "`n", ""
if ($installedPath) {
    Invoke-Adb pull $installedPath (Join-Path $evidence "device-base.apk") | Out-Null
    $deviceApk = Join-Path $evidence "device-base.apk"
    $deviceHash = (Get-FileHash -LiteralPath $deviceApk -Algorithm SHA256).Hash
    @"
local_sha256=$localHash
device_sha256=$deviceHash
installed_path=$installedPath
byte_identical=$($localHash -eq $deviceHash)
"@ | Set-Content -LiteralPath (Join-Path $evidence "sha256.txt") -Encoding UTF8
    Write-Host "local=$localHash"
    Write-Host "device=$deviceHash"
    if ($localHash -ne $deviceHash) {
        Write-Warning "APK hashes differ. Do not record a passed matrix yet."
    }
}

Invoke-Adb shell pm grant com.xiaod.agent android.permission.RECORD_AUDIO | Out-Null
Invoke-Adb shell pm grant com.xiaod.agent android.permission.POST_NOTIFICATIONS | Out-Null
Invoke-Adb shell appops set --uid com.xiaod.agent RECORD_AUDIO foreground | Out-Null
Invoke-Adb shell appops set com.xiaod.agent RECORD_AUDIO allow | Out-Null
Invoke-Adb logcat -c | Out-Null
Invoke-Adb shell am start -W --activity-clear-task -n com.xiaod.agent/.ui.MainActivity | Tee-Object -FilePath (Join-Path $evidence "launch.txt")
Start-Sleep -Seconds 2

if ($NonInteractive) {
    Invoke-Adb shell uiautomator dump /sdcard/xiaod-ui.xml | Out-Null
    $uiXmlRaw = (Invoke-Adb shell cat /sdcard/xiaod-ui.xml | Out-String)
    Invoke-Adb shell rm -f /sdcard/xiaod-ui.xml | Out-Null
    $uiXmlRaw | Set-Content -LiteralPath (Join-Path $evidence "ui-before.xml") -Encoding UTF8

    $standbyTriggered = $false
    try {
        [xml]$uiDoc = $uiXmlRaw
        $micNode = $uiDoc.SelectNodes("//node") |
            Where-Object { $_.GetAttribute("content-desc") -like "*点按直接说话*" } |
            Select-Object -First 1
        if ($micNode -and ($micNode.GetAttribute("bounds") -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]')) {
            $cx = [int](([int]$Matches[1] + [int]$Matches[3]) / 2)
            $cy = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
            Write-Host "Activating continuous voice standby via UI long-press at ($cx, $cy) ..."
            Invoke-Adb shell input swipe $cx $cy $cx $cy 900 | Out-Null
            Start-Sleep -Seconds 2
            $standbyTriggered = $true
        } else {
            Write-Warning "Could not locate mic button bounds from uiautomator XML."
        }
    } catch {
        Write-Warning "Failed to parse uiautomator XML: $($_.Exception.Message)"
    }
    "standby_triggered_by_ui=$standbyTriggered" | Set-Content -LiteralPath (Join-Path $evidence "ui-standby.txt") -Encoding UTF8
} else {
    Write-Host ""
    Write-Host "Manual voice matrix (phone unlocked, app visible):" -ForegroundColor Cyan
    Write-Host "1. Settings -> Voice standby -> enable (or long-press mic button); grant microphone."
    Write-Host "2. Switch to another app or video app, keep screen on, say '小 D 小 D', then '帮我回妈妈，说吃过了'."
    Write-Host "3. Confirm TTS reads 妈妈 / 吃过了 and prompts manual tap; tap confirm manually on card/notification (voice never confirms)."
    Write-Host "4. Test bare mic button tap in chat box (no wake word required) and negative phrases."
    Write-Host "Press Enter after manual standby & scenario evidence are ready (or pass -NonInteractive for automated probes) ..."
    Read-Host | Out-Null
}

Invoke-Adb shell dumpsys package com.xiaod.agent > (Join-Path $evidence "package.txt")
Invoke-Adb shell appops get com.xiaod.agent RECORD_AUDIO > (Join-Path $evidence "appops-before.txt")
Invoke-Adb shell dumpsys activity services com.xiaod.agent > (Join-Path $evidence "services-before.txt")
Invoke-Adb shell dumpsys audio > (Join-Path $evidence "audio-before.txt")
Invoke-Adb shell dumpsys notification --noredact > (Join-Path $evidence "notifications-before.txt")
Invoke-Adb logcat -d -v time -s SherpaVoiceEngine:V VoiceStandby:V XiaoDVoice:V XiaoDNotify:V AudioFlinger:W AndroidRuntime:E > (Join-Path $evidence "logcat-before.txt")
$appPidBefore = (Invoke-Adb shell pidof com.xiaod.agent | Out-String).Trim()

function Test-AudioRecordingActive {
    param([string]$AudioPath)
    $lines = Get-Content -LiteralPath $AudioPath | Where-Object { $_ -match 'pack:com\.xiaod\.agent' -and $_ -match '\brec (start|update|stop)\b' }
    if (-not $lines) { return $false }
    $last = ($lines | Select-Object -Last 1).ToString()
    return ($last -notmatch '\brec stop\b')
}

function Get-LastAudioEvent {
    param([string]$AudioPath)
    $lines = Get-Content -LiteralPath $AudioPath | Where-Object { $_ -match 'pack:com\.xiaod\.agent' -and $_ -match '\brec (start|update|stop)\b' }
    if (-not $lines) { return "" }
    return ($lines | Select-Object -Last 1).ToString().Trim()
}

Write-Host "Probing microphone appops revoke while active standby is capturing ..."
$revokeStartWall = Get-Date -Format "yyyy-MM-dd HH:mm:ss.fff"
$revokeDeviceTime = (Invoke-Adb shell date +%m-%dT%H:%M:%S | Out-String).Trim()
Invoke-Adb shell appops set --uid com.xiaod.agent RECORD_AUDIO ignore | Out-Null
Invoke-Adb shell appops set com.xiaod.agent RECORD_AUDIO ignore | Out-Null
Start-Sleep -Seconds 2
$pidAfterRevoke = (Invoke-Adb shell pidof com.xiaod.agent | Out-String).Trim()
Invoke-Adb shell appops get com.xiaod.agent RECORD_AUDIO > (Join-Path $evidence "appops-revoked.txt")
Invoke-Adb shell dumpsys activity services com.xiaod.agent > (Join-Path $evidence "services-permission-revoked.txt")
Invoke-Adb shell dumpsys notification --noredact > (Join-Path $evidence "notifications-revoked.txt")
Invoke-Adb shell dumpsys audio > (Join-Path $evidence "audio-revoked.txt")
Invoke-Adb logcat -d -v time -s SherpaVoiceEngine:V VoiceStandby:V XiaoDVoice:V XiaoDNotify:V AudioFlinger:W AudioSystem:W AndroidRuntime:E > (Join-Path $evidence "logcat-revoked.txt")
if ($appPidBefore) {
    Invoke-Adb logcat -d -v time --pid=$appPidBefore > (Join-Path $evidence "logcat-app.txt")
}

Write-Host "Restoring microphone permission and re-activating standby for screen-off probe ..."
Invoke-Adb shell appops set --uid com.xiaod.agent RECORD_AUDIO foreground | Out-Null
Invoke-Adb shell appops set com.xiaod.agent RECORD_AUDIO allow | Out-Null
Start-Sleep -Seconds 1
if ($NonInteractive -and $micNode -and ($micNode.GetAttribute("bounds") -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]')) {
    $cx = [int](([int]$Matches[1] + [int]$Matches[3]) / 2)
    $cy = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
    Invoke-Adb shell input swipe $cx $cy $cx $cy 900 | Out-Null
    Start-Sleep -Seconds 2
}

Write-Host "Probing screen off/on ..."
Invoke-Adb shell input keyevent 223 | Out-Null
Start-Sleep -Seconds 2
Invoke-Adb shell dumpsys activity services com.xiaod.agent > (Join-Path $evidence "services-screenoff.txt")
Invoke-Adb shell dumpsys audio > (Join-Path $evidence "audio-screenoff.txt")
Invoke-Adb shell dumpsys notification --noredact > (Join-Path $evidence "notifications-screenoff.txt")

Invoke-Adb shell input keyevent 224 | Out-Null
Start-Sleep -Milliseconds 1200
Invoke-Adb shell wm dismiss-keyguard | Out-Null
Invoke-Adb shell input swipe 540 2000 540 500 300 | Out-Null
Start-Sleep -Seconds 2
$keyguardAfter = (Invoke-Adb shell "dumpsys window | grep isKeyguardShowing" | Out-String).Trim()
Invoke-Adb shell dumpsys activity services com.xiaod.agent > (Join-Path $evidence "services-screenon.txt")
Invoke-Adb shell dumpsys audio > (Join-Path $evidence "audio-screenon.txt")

if ($NonInteractive) {
    Invoke-Adb shell am force-stop com.xiaod.agent | Out-Null
    Start-Sleep -Milliseconds 300
    if ($keyguardAfter -notmatch 'isKeyguardShowing=true') {
        Invoke-Adb shell am start -W -n com.xiaod.agent/.ui.MainActivity | Out-Null
    }
}
Invoke-Adb shell dumpsys activity services com.xiaod.agent > (Join-Path $evidence "services-after-restore.txt")

$beforeSvc = Get-Content -LiteralPath (Join-Path $evidence "services-before.txt") -Raw
$screenOffSvc = Get-Content -LiteralPath (Join-Path $evidence "services-screenoff.txt") -Raw
$screenOnSvc = Get-Content -LiteralPath (Join-Path $evidence "services-screenon.txt") -Raw
$revokedSvc = Get-Content -LiteralPath (Join-Path $evidence "services-permission-revoked.txt") -Raw
# 撤权/错误态按最新安全口径已摘除麦克风 FGS，只保留普通红通知；红色契约改从 notifications-revoked.txt 读取。
$revokedNotif = Get-Content -LiteralPath (Join-Path $evidence "notifications-revoked.txt") -Raw
$revokedRed = ($revokedNotif -match '0xffef4444') -or ($revokedSvc -match '0xffef4444')
$audioBefore = Test-AudioRecordingActive (Join-Path $evidence "audio-before.txt")
$audioRevoked = Test-AudioRecordingActive (Join-Path $evidence "audio-revoked.txt")
$audioOff = Test-AudioRecordingActive (Join-Path $evidence "audio-screenoff.txt")
$audioOn = Test-AudioRecordingActive (Join-Path $evidence "audio-screenon.txt")
$lastAudioBefore = Get-LastAudioEvent (Join-Path $evidence "audio-before.txt")
$lastAudioRevoked = Get-LastAudioEvent (Join-Path $evidence "audio-revoked.txt")
$lastAudioOff = Get-LastAudioEvent (Join-Path $evidence "audio-screenoff.txt")
@"
pid_after_revoke=$pidAfterRevoke
revoke_host_time=$revokeStartWall
revoke_device_time=$revokeDeviceTime
standby_fgs_before=$($beforeSvc -match '0xff818cf8')
revoked_red=$revokedRed
screenoff_paused_amber=$($screenOffSvc -match '0xfff59e0b')
screenon_resumed_indigo=$($screenOnSvc -match '0xff818cf8')
keyguard_after_wake=$($keyguardAfter -match 'isKeyguardShowing=true')
audio_active_before=$audioBefore
audio_active_revoked=$audioRevoked
audio_active_screenoff=$audioOff
audio_active_screenon=$audioOn
last_audio_before=$lastAudioBefore
last_audio_revoked=$lastAudioRevoked
last_audio_screenoff=$lastAudioOff
"@ | Set-Content -LiteralPath (Join-Path $evidence "permission-revoke.txt") -Encoding UTF8

Write-Host "Evidence saved to $evidence" -ForegroundColor Green
Write-Host "Include sha256.txt, services-*.txt, notifications-*.txt, logcat-*.txt and screenshots in REVIEW.md."
