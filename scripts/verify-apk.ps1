<#
=============================================================================
 verify-apk.ps1 -- check that the APK carries a v1 (JAR) signature

 Why this matters:
   Android 4.4's PackageParser only accepts v1 (JAR) signatures. AGP 4.2 signs
   with both v1 and v2 by default, so this normally just passes -- but if
   v1SigningEnabled ever gets removed from app/build.gradle, the head unit will
   fail with a "parse error" and you would waste a trip out to the car.

   This file is intentionally ASCII-only: Windows PowerShell 5.1 reads BOM-less
   .ps1 files as ANSI and would corrupt non-ASCII text.

 Usage:
   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\verify-apk.ps1
   powershell ... -File scripts\verify-apk.ps1 -ApkDir app\build\outputs\apk\release
   powershell ... -File scripts\verify-apk.ps1 -AlsoDumpBadging
=============================================================================
#>
[CmdletBinding()]
param(
    [string]$ApkDir = "dist",
    [switch]$AlsoDumpBadging
)

$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectDir = Split-Path -Parent $ScriptDir
if (-not [System.IO.Path]::IsPathRooted($ApkDir)) {
    $ApkDir = Join-Path $ProjectDir $ApkDir
}

if (-not (Test-Path $ApkDir)) {
    Write-Host "  [WARN] directory not found: $ApkDir" -ForegroundColor Yellow
    exit 0
}

$apks = @(Get-ChildItem -Path $ApkDir -Filter *.apk -File -ErrorAction SilentlyContinue)
if ($apks.Count -eq 0) {
    Write-Host "  [WARN] no APK in $ApkDir" -ForegroundColor Yellow
    exit 0
}

Add-Type -AssemblyName System.IO.Compression.FileSystem
$bad = 0

foreach ($apk in $apks) {
    $zip = $null
    try {
        $zip = [System.IO.Compression.ZipFile]::OpenRead($apk.FullName)
        $entries = @($zip.Entries)
        $sf  = @($entries | Where-Object { $_.FullName -match '^META-INF/.*\.SF$' })
        $rsa = @($entries | Where-Object { $_.FullName -match '^META-INF/.*\.(RSA|DSA|EC)$' })
        $mf  = @($entries | Where-Object { $_.FullName -eq 'META-INF/MANIFEST.MF' })
        $sizeKB = [math]::Round($apk.Length / 1KB, 1)

        if ($sf.Count -gt 0 -and $rsa.Count -gt 0 -and $mf.Count -gt 0) {
            Write-Host ("  [OK]   {0}  {1} KB" -f $apk.Name, $sizeKB) -ForegroundColor Green
            Write-Host ("         v1 signature: {0} | {1}" -f $sf[0].FullName, $rsa[0].FullName) -ForegroundColor DarkGray
            Write-Host ("         META-INF has {0} entries -> installable on Android 4.4" -f $entries.Count) -ForegroundColor DarkGray
        } else {
            $bad++
            Write-Host ("  [FAIL] {0}  {1} KB  MISSING v1 signature; the head unit will report a parse error" -f $apk.Name, $sizeKB) -ForegroundColor Red
            Write-Host ("         MANIFEST.MF={0}  .SF={1}  .RSA={2}" -f $mf.Count, $sf.Count, $rsa.Count) -ForegroundColor Red
            Write-Host  "         check signingConfigs.release.v1SigningEnabled = true in app/build.gradle" -ForegroundColor Red
        }
    } catch {
        $bad++
        Write-Host ("  [FAIL] cannot read {0}: {1}" -f $apk.Name, $_.Exception.Message) -ForegroundColor Red
    } finally {
        if ($zip) { $zip.Dispose() }
    }
}

if ($AlsoDumpBadging) {
    $sdk = $env:ANDROID_HOME
    if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
    if (-not $sdk) {
        $cand = Join-Path (Split-Path -Parent $ProjectDir) "_tools\sdk"
        if (Test-Path $cand) { $sdk = $cand }
    }
    if ($sdk -and (Test-Path $sdk)) {
        $aapt2 = Join-Path $sdk "build-tools\30.0.3\aapt2.exe"
        if (Test-Path $aapt2) {
            foreach ($apk in $apks) {
                Write-Host ""
                Write-Host "  --- aapt2 dump badging: $($apk.Name) ---" -ForegroundColor Cyan
                & $aapt2 dump badging $apk.FullName 2>&1 |
                    Select-String -Pattern 'package:|sdkVersion|targetSdkVersion|compileSdkVersion|launchable-activity' |
                    ForEach-Object { Write-Host ("      " + $_.ToString()) }
            }
        }
    } else {
        Write-Host "  [INFO] SDK not found, skipping aapt2 cross-check" -ForegroundColor DarkGray
    }
}

if ($bad -gt 0) {
    Write-Host ""
    Write-Host "  === $bad APK(s) failed the v1 signature check ===" -ForegroundColor Red
    exit 1
}
Write-Host ""
Write-Host "  === v1 signature check passed ===" -ForegroundColor Green
exit 0
