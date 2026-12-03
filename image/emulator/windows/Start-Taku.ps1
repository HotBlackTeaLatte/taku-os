<#
.SYNOPSIS
    Start the Taku OS x86_64 emulator image in this folder on Windows.

.DESCRIPTION
    Checks the Android Emulator, hardware acceleration (WHPX or AEHD) and Python, then runs
    start.py, which verifies every image hash and creates a dedicated AVD for this image.
    It never changes another AVD and never runs "adb kill-server".
#>
[CmdletBinding()]
param(
    [ValidateRange(5554, 5682)][int]$Port = 5590,
    [ValidateRange(2, 16)][int]$Cores = 4,
    [ValidateRange(2048, 16384)][int]$RamMB = 4096,
    [ValidateSet('host', 'auto', 'angle_indirect', 'swiftshader_indirect')][string]$Gpu = 'host',
    [string]$SdkRoot = '',
    [string]$AvdHome = '',
    [string]$Name = '',
    [ValidateRange(0, 3600)][int]$BootTimeoutSeconds = 600,
    [switch]$NoWait
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version 3

function Fail([string]$Message) {
    Write-Host ''
    Write-Host "ERROR: $Message" -ForegroundColor Red
    exit 1
}

# Windows PowerShell 5.1 turns native stderr into terminating errors under 'Stop'.
function Invoke-Native([string]$Exe, [string[]]$Arguments) {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $lines = & $Exe @Arguments 2>&1 | ForEach-Object { "$_" }
        return @{ Code = $LASTEXITCODE; Out = (($lines -join "`n").Trim()) }
    } finally {
        $ErrorActionPreference = $previous
    }
}

$root = $PSScriptRoot
if (-not (Test-Path (Join-Path $root 'images.json')) -or -not (Test-Path (Join-Path $root 'images'))) {
    Fail "images.json and images\ must be next to this script. Extract the whole ZIP first."
}
if (($Port % 2) -ne 0) { Fail '-Port must be an even console port (5554-5682).' }
if (-not [Environment]::Is64BitOperatingSystem -or $env:PROCESSOR_ARCHITECTURE -ne 'AMD64') {
    Fail 'This image needs an x86_64 (AMD64) Windows host.'
}

# 1. Android SDK and emulator.exe
if (-not $SdkRoot) {
    foreach ($candidate in @($env:ANDROID_SDK_ROOT, $env:ANDROID_HOME, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))) {
        if ($candidate -and (Test-Path (Join-Path $candidate 'emulator\emulator.exe'))) { $SdkRoot = $candidate; break }
    }
}
$emulator = if ($SdkRoot) { Join-Path $SdkRoot 'emulator\emulator.exe' } else { '' }
if (-not $emulator -or -not (Test-Path $emulator)) {
    Fail ("Android Emulator not found. Install Android Studio, then in SDK Manager > SDK Tools install " +
          "'Android Emulator' and 'Android SDK Platform-Tools' (or: sdkmanager emulator platform-tools). " +
          "Pass -SdkRoot if the SDK is not in %LOCALAPPDATA%\Android\Sdk.")
}
Write-Host "SDK:      $SdkRoot"

# 2. Hardware acceleration. x86_64 guests need WHPX (Windows Hypervisor Platform) or AEHD.
$check = Invoke-Native $emulator @('-accel-check')
$accel = $check.Out
$accelOk = ($check.Code -eq 0) -and ($accel -match 'WHPX|AEHD|GVM') -and ($accel -match 'usable|installed')
if (-not $accelOk) {
    Write-Host $accel
    Fail ("No usable hypervisor. Enable virtualization (Intel VT-x / AMD-V, SVM) in BIOS/UEFI, then in an " +
          "Administrator PowerShell run:`n  Enable-WindowsOptionalFeature -Online -FeatureName HypervisorPlatform -All`n" +
          "and reboot. (Alternatively install the Android Emulator hypervisor driver, AEHD, from SDK Manager.)")
}
Write-Host ("Accel:    " + (($accel -split "`n" | Where-Object { $_ -match 'WHPX|AEHD|GVM' } | Select-Object -First 1)).Trim())

# 3. Host capacity (warnings only).
try {
    $memGB = [math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory / 1GB, 1)
    if ($memGB -lt ($RamMB / 1024 + 4)) {
        Write-Host "WARNING: host has $memGB GB RAM; a $RamMB MiB guest may be slow. Close other apps or pass -RamMB 3072." -ForegroundColor Yellow
    }
} catch { }
if ([Environment]::ProcessorCount -lt ($Cores + 2)) {
    Write-Host "WARNING: host has $([Environment]::ProcessorCount) logical CPUs; consider -Cores 2." -ForegroundColor Yellow
}

# 4. Python 3.8+ runs start.py (hash verification, AVD creation, launch).
# The Microsoft Store 'python' alias fails --version and is skipped.
$python = $null
$candidates = @(
    @{ Exe = 'py'; Prefix = @('-3') },
    @{ Exe = 'python'; Prefix = @() },
    @{ Exe = 'python3'; Prefix = @() }
)
foreach ($candidate in $candidates) {
    if (-not (Get-Command $candidate.Exe -ErrorAction SilentlyContinue)) { continue }
    $version = Invoke-Native $candidate.Exe ($candidate.Prefix + @('--version'))
    if ($version.Code -eq 0 -and $version.Out -match 'Python 3\.(\d+)' -and [int]$Matches[1] -ge 8) {
        $python = $candidate; break
    }
}
if (-not $python) {
    Fail "Python 3.8+ not found. Install it (winget install Python.Python.3.12) and open a new terminal."
}

# 5. A dedicated AVD per image identity and folder; moving the folder creates a fresh AVD.
if (-not $AvdHome) { $AvdHome = Join-Path $env:LOCALAPPDATA 'Taku\Emulator\avds' }
if (-not $Name) {
    $receipt = (Get-FileHash -Algorithm SHA256 (Join-Path $root 'images.json')).Hash.Substring(0, 12).ToLower()
    $sha = [Security.Cryptography.SHA256]::Create()
    $pathHash = -join ($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($root.ToLower())) |
        Select-Object -First 3 | ForEach-Object { $_.ToString('x2') })
    $Name = "Taku_x86_64_${receipt}_$pathHash"
}
Write-Host "AVD:      $Name ($AvdHome)"
Write-Host "Guest:    $Cores vCPU, $RamMB MiB RAM, GPU $Gpu, console port $Port"
Write-Host 'Verifying image hashes and starting the emulator (this can take a minute)...'

$startArgs = $python.Prefix + @((Join-Path $root 'start.py'), '--images', $root, '--avd-home', $AvdHome,
    '--name', $Name, '--port', "$Port", '--sdk', $SdkRoot, '--cores', "$Cores", '--ram', "$RamMB", '--gpu', $Gpu)
$start = Invoke-Native $python.Exe $startArgs
$output = $start.Out
if ($start.Code -ne 0) {
    Write-Host $output
    Fail "start.py failed. If the GPU is the problem, retry with -Gpu swiftshader_indirect."
}
$launch = ($output -split "`n" | Select-Object -Last 1) | ConvertFrom-Json
Write-Host "Serial:   $($launch.serial)"
Write-Host "Log:      $($launch.log)"
if ($NoWait) { exit 0 }

# 6. Wait for boot completion over the explicit serial.
$adb = Join-Path $SdkRoot 'platform-tools\adb.exe'
if (-not (Test-Path $adb)) {
    Write-Host 'platform-tools (adb.exe) not installed; not waiting for boot.' -ForegroundColor Yellow
    exit 0
}
$deadline = (Get-Date).AddSeconds($BootTimeoutSeconds)
$emulatorProcess = Get-Process -Id $launch.pid -ErrorAction SilentlyContinue
while ((Get-Date) -lt $deadline) {
    if ($emulatorProcess -and $emulatorProcess.HasExited) { Fail "Emulator exited; see $($launch.log)" }
    $booted = Invoke-Native $adb @('-s', $launch.serial, 'shell', 'getprop', 'sys.boot_completed')
    if ($booted.Code -eq 0 -and $booted.Out -eq '1') {
        Write-Host "Taku OS booted on $($launch.serial). Use: adb -s $($launch.serial) <command>" -ForegroundColor Green
        exit 0
    }
    Start-Sleep -Seconds 5
}
Fail "Boot did not complete within $BootTimeoutSeconds s; see $($launch.log)"
