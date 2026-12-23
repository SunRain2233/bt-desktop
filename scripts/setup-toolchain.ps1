<#
=============================================================================
 setup-toolchain.ps1 -- one-shot portable build toolchain for bt-desktop

 Why this script exists:
   The target PC has NO JDK and NO Android SDK (only a 32-bit JRE 1.8 shipped
   with 3DMark, which has no javac). This script downloads everything into
   <workspace>\_tools\ so Android Studio is never needed, and nothing is written
   to the registry or system PATH.

 What it installs (all into _tools\, delete the folder to uninstall):
   1) Temurin JDK 11          ~190MB  -> _tools\jdk
   2) Android SDK components  ~210MB  -> _tools\sdk
        build-tools;30.0.3 + platforms;android-30 + platform-tools
   3) Gradle 6.7.1            ~105MB  -> _tools\gradle-6.7.1

 Notes:
   * This file is intentionally ASCII-only. Windows PowerShell 5.1 reads
     BOM-less .ps1 files as ANSI (GBK on a Chinese system), which corrupts
     non-ASCII characters and can even break the parser. ASCII avoids that
     class of problem entirely.
   * Downloads try multiple mirrors (Tsinghua / Tencent / official). The GitHub
     releases CDN is frequently reset from mainland China.
   * Every archive is verified: SHA256 for JDK/Gradle, SHA1 for cmdline-tools.

 Usage:
   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup-toolchain.ps1
   powershell ... -File scripts\setup-toolchain.ps1 -Force
   powershell ... -File scripts\setup-toolchain.ps1 -Proxy http://127.0.0.1:7890
   powershell ... -File scripts\setup-toolchain.ps1 -SkipJdk -SkipGradle   (SDK only)

 Reruns are cheap: already-downloaded and already-extracted pieces are skipped.
=============================================================================
#>
[CmdletBinding()]
param(
    [string]$ToolsRoot = "",
    [string]$Proxy = "",
    [switch]$Force,
    [switch]$SkipGradle,
    [switch]$SkipJdk,
    [switch]$SkipSdk
)

$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 -bor [Net.SecurityProtocolType]::Tls11 -bor [Net.SecurityProtocolType]::Tls

# ---------------------------------------------------------------------------
# Paths
# ---------------------------------------------------------------------------
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectDir = Split-Path -Parent $ScriptDir
if ([string]::IsNullOrWhiteSpace($ToolsRoot)) {
    $ToolsRoot = Join-Path (Split-Path -Parent $ProjectDir) "_tools"
}
$ToolsRoot = [System.IO.Path]::GetFullPath($ToolsRoot)
$CacheDir = Join-Path $ToolsRoot "cache"

function Say($msg)  { Write-Host $msg }
function Step($msg) { Write-Host ""; Write-Host "=== $msg ===" -ForegroundColor Cyan }
function Ok($msg)   { Write-Host "  [OK]   $msg" -ForegroundColor Green }
function Warn($msg) { Write-Host "  [WARN] $msg" -ForegroundColor Yellow }
function Die($msg)  { Write-Host "  [FAIL] $msg" -ForegroundColor Red; exit 1 }

Say "Project dir : $ProjectDir"
Say "Tools dir   : $ToolsRoot"
if ($Proxy) {
    Say "Proxy       : $Proxy"
    $env:HTTP_PROXY = $Proxy
    $env:HTTPS_PROXY = $Proxy
}

New-Item -ItemType Directory -Force -Path $ToolsRoot, $CacheDir | Out-Null

# ---------------------------------------------------------------------------
# Checksum helper
# ---------------------------------------------------------------------------
function Test-Checksum([string]$File, [string]$Algo, [string]$Expected) {
    if ([string]::IsNullOrWhiteSpace($Expected)) { return $true }
    $h = (Get-FileHash -Path $File -Algorithm $Algo).Hash.ToLower()
    return ($h -eq $Expected.ToLower())
}

# ---------------------------------------------------------------------------
# Download transport 2: Node helper (scripts\dl-helper.js)
#   PowerShell 5.1 uses Schannel for Invoke-WebRequest; in some hardened or
#   sandboxed environments the TLS handshake fails outright. Node's TLS stack
#   usually still works, and the helper also does streaming checksum checks
#   plus ZIP extraction (see transport 3).
# ---------------------------------------------------------------------------
$script:DlHelper = Join-Path $ScriptDir "dl-helper.js"

function Test-Node {
    try {
        $v = @(& node --version 2>$null)
        if ($LASTEXITCODE -ne 0 -or $v.Count -eq 0) { return $false }
        # do NOT use "return (expr)": a native command inside the expression
        # clobbers $LASTEXITCODE and the return value gets polluted
        $matched = ([string]$v[0]) -match '^v\d+'
        return $matched
    } catch {
        return $false
    }
}

function Get-FileViaNode([string]$Url, [string]$Dest, [string]$Sha256, [string]$Sha1) {
    if (-not (Test-Path $script:DlHelper)) { return $false }
    $a = @($script:DlHelper, "download", "--url", $Url, "--out", $Dest)
    if ($Sha256) { $a += @("--sha256", $Sha256) }
    elseif ($Sha1) { $a += @("--sha1", $Sha1) }
    & node @a
    # node @a also clobbers $LASTEXITCODE; capture the expression first
    $code = $LASTEXITCODE
    return ($code -eq 0)
}

function Get-File([string]$Url, [string]$Name, [string]$Sha256 = "", [string]$Sha1 = "") {
    $dest = Join-Path $CacheDir $Name
    if ((Test-Path $dest) -and -not $Force) {
        if ($Sha256 -and -not (Test-Checksum $dest "SHA256" $Sha256)) {
            Warn "cached file failed checksum, re-downloading: $Name"
            Remove-Item $dest -Force
        } elseif ($Sha1 -and -not (Test-Checksum $dest "SHA1" $Sha1)) {
            Warn "cached file failed checksum, re-downloading: $Name"
            Remove-Item $dest -Force
        } else {
            Ok "cached $Name ($([math]::Round((Get-Item $dest).Length/1MB,1)) MB)"
            return $dest
        }
    }
    Say "  download $Url"
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $psFailed = $false

    try {
        Invoke-WebRequest -Uri $Url -OutFile $dest -UseBasicParsing -TimeoutSec 1800
    } catch {
        $psFailed = $true
        Warn "PowerShell download failed: $($_.Exception.Message)"
        if (Test-Path $dest) { Remove-Item $dest -Force -ErrorAction SilentlyContinue }
    }

    if ($psFailed) {
        if (Test-Node) {
            Say "  retrying via Node helper (dl-helper.js) ..."
            if (-not (Get-FileViaNode $Url $dest $Sha256 $Sha1)) {
                Die "Node download failed too: $Url`n         if you need a proxy, rerun with -Proxy http://127.0.0.1:7890"
            }
        } else {
            Die "download failed: $Url`n         $($_.Exception.Message)`n         Node.js is not available either. You can download the file manually to:`n           $dest`n         then rerun this script."
        }
    }

    $sw.Stop()
    $len = (Get-Item $dest).Length
    Ok ("$Name  $([math]::Round($len/1MB,1)) MB  $([math]::Round($sw.Elapsed.TotalSeconds,1))s")
    if ($Sha256 -and -not (Test-Checksum $dest "SHA256" $Sha256)) { Die "SHA256 mismatch: $Name" }
    if ($Sha1   -and -not (Test-Checksum $dest "SHA1"   $Sha1))   { Die "SHA1 mismatch: $Name" }
    return $dest
}

# ---------------------------------------------------------------------------
# Download transport 3: extraction
# ---------------------------------------------------------------------------
function Expand-Zip([string]$Zip, [string]$Dest) {
    # Prefer the Node helper: handles zip64 and odd filename encodings, and
    # strips the single top-level folder for us.
    if ((Test-Node) -and (Test-Path $script:DlHelper)) {
        & node $script:DlHelper unzip --zip $Zip --dest $Dest --strip-top
        if ($LASTEXITCODE -eq 0) { return }
        Warn "Node unzip failed, falling back to .NET ZipFile"
    }
    if (Test-Path $Dest) { Remove-Item $Dest -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $Dest | Out-Null
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $tmp = "$Dest._tmp"
    if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $tmp | Out-Null
    [System.IO.Compression.ZipFile]::ExtractToDirectory($Zip, $tmp)
    $inner = @(Get-ChildItem $tmp -Directory)
    if ($inner.Count -eq 1 -and @(Get-ChildItem $tmp -File).Count -eq 0) {
        Move-Item $inner[0].FullName $Dest
        Remove-Item $tmp -Recurse -Force
    } else {
        Remove-Item $Dest -Recurse -Force
        Move-Item $tmp $Dest
    }
}

# ---------------------------------------------------------------------------
# Android SDK packages are packaged inconsistently: the real content sometimes
# sits one level deep under android-11\ (platform-30_r03.zip and the
# build-tools zip both do this, with "./" and "android-11/" as the only root
# entries). Move it up so that packages\<ver>\android.jar and
# build-tools\<ver>\aapt2.exe land where the SDK layout expects them.
# ---------------------------------------------------------------------------
function Move-PackageToRoot([string]$Path, [string]$ExpectedFile) {
    if (Test-Path (Join-Path $Path $ExpectedFile)) { return $true }
    $dirs = @(Get-ChildItem $Path -Directory -ErrorAction SilentlyContinue)
    if ($dirs.Count -ne 1) { return $false }
    $inner = $dirs[0].FullName
    if (-not (Test-Path (Join-Path $inner $ExpectedFile))) { return $false }

    $tmp = "$Path.__tmp"
    if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
    Move-Item $inner $tmp
    Remove-Item $Path -Recurse -Force
    Move-Item $tmp $Path
    return (Test-Path (Join-Path $Path $ExpectedFile))
}

# ---------------------------------------------------------------------------
# Resolve one SDK package from Google's repository XML via the Node helper.
# Returns a hashtable @{Url;Sha} or $null.
# ---------------------------------------------------------------------------
function Resolve-SdkPackage([string]$RepoXml, [string]$PackageName) {
    $nodeOut = & node $script:DlHelper xmlurl --file $RepoXml --contains $PackageName --windows
    $code = $LASTEXITCODE
    if ($code -ne 0 -or -not $nodeOut) { return $null }
    $info = @{}
    foreach ($line in @($nodeOut)) {
        $s = [string]$line
        $i = $s.IndexOf('=')
        if ($i -gt 0) { $info[$s.Substring(0, $i)] = $s.Substring($i + 1) }
    }
    if (-not $info.ContainsKey('URL')) { return $null }
    $u = $info['URL']
    if ($u -notmatch '^https?://') {
        $u = "https://dl.google.com/android/repository/" + $u
    }
    $sha = ""
    if ($info.ContainsKey('SHA1')) { $sha = $info['SHA1'] }
    return @{ Url = $u; Sha = $sha }
}

# ===========================================================================
# 1. JDK 11
# ===========================================================================
$JdkDir  = Join-Path $ToolsRoot "jdk"
$JavaExe = Join-Path $JdkDir "bin\java.exe"
$JdkFile = "OpenJDK11U-jdk_x64_windows_hotspot_11.0.32.1_1.zip"
$JdkSha  = "d5008f02174c1ad21c10407cbf104815cb390ec4c263d53946e8d0507d7a77f9"
$JdkUrl  = "https://github.com/adoptium/temurin11-binaries/releases/download/jdk-11.0.32.1%2B1/$JdkFile"
$JdkMirrors = @(
    @{ Url = "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/11/jdk/x64/windows/$JdkFile"; Tag = "Tsinghua TUNA" },
    @{ Url = "https://mirrors.cloud.tencent.com/Adoptium/11/jdk/x64/windows/$JdkFile";    Tag = "Tencent Cloud" },
    @{ Url = $JdkUrl;                                                                    Tag = "Adoptium GitHub" }
)

Step "1/3 JDK"
# Reuse an existing JDK 8..15 if the machine already has a real one (with javac)
$existingJava = Get-Command java -ErrorAction SilentlyContinue
$existingJavaHome = ""
$existingMajor = 0
if ($existingJava) {
    try {
        $verLine = [string](& java -version 2>&1 | Select-Object -First 1)
        if ($verLine -match '"(\d+)\.(\d+)') {
            $existingMajor = [int]$Matches[1]
            if ($existingMajor -eq 1) { $existingMajor = [int]$Matches[2] }   # 1.8.0_91 -> 8
            $candHome = Split-Path -Parent (Split-Path -Parent $existingJava.Source)
            $hasJavac = Test-Path (Join-Path $candHome "bin\javac.exe")
            if (($existingMajor -ge 8) -and ($existingMajor -le 15) -and $hasJavac) {
                $existingJavaHome = $candHome
            } else {
                Warn "java on PATH is $existingMajor ($($existingJava.Source)), javac=$hasJavac -> not usable as build JDK"
            }
        }
    } catch { }
}

if ($SkipJdk -and $existingJavaHome -eq "" -and -not (Test-Path $JavaExe)) {
    Warn "-SkipJdk was given but no usable JDK exists; later Java steps will fail"
} elseif ($existingJavaHome -ne "") {
    $JdkDir = $existingJavaHome
    $JavaExe = Join-Path $JdkDir "bin\java.exe"
    Ok "reusing system JDK $existingMajor : $JdkDir"
} elseif ($SkipJdk) {
    Warn "-SkipJdk: skipping JDK"
} elseif ((Test-Path $JavaExe) -and -not $Force) {
    Ok "portable JDK already present: $JdkDir"
} else {
    $zip = $null
    $lastErr = ""
    foreach ($m in $JdkMirrors) {
        Say "  trying mirror: $($m.Tag)"
        try {
            $zip = Get-File $m.Url $JdkFile -Sha256 $JdkSha
            break
        } catch {
            $lastErr = $_.Exception.Message
            Warn "mirror failed, trying next"
        }
    }
    if (-not $zip) { Die "all JDK mirrors failed. last error: $lastErr" }

    Say "  extracting to $JdkDir"
    Expand-Zip $zip $JdkDir
    if (-not (Test-Path $JavaExe)) {
        # .NET fallback may leave the top-level folder in place; dig one level
        $inner = @(Get-ChildItem $JdkDir -Directory -ErrorAction SilentlyContinue |
                   Where-Object { Test-Path (Join-Path $_.FullName "bin\java.exe") })
        if ($inner.Count -ge 1) {
            $tmp = Join-Path $ToolsRoot "jdk_tmp"
            if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
            Move-Item $inner[0].FullName $tmp
            Remove-Item $JdkDir -Recurse -Force
            Move-Item $tmp $JdkDir
        }
    }
    if (-not (Test-Path $JavaExe)) { Die "no bin\java.exe after extraction, check $JdkDir" }
    Ok "JDK ready: $(& $JavaExe -version 2>&1 | Select-Object -First 1)"
}

# ===========================================================================
# 2. Android SDK
# ===========================================================================
$SdkDir = Join-Path $ToolsRoot "sdk"
$SdkManager = Join-Path $SdkDir "cmdline-tools\latest\bin\sdkmanager.bat"

Step "2/3 Android SDK (build-tools;30.0.3 + platforms;android-30 + platform-tools)"

if ($SkipSdk) {
    Warn "-SkipSdk: skipping SDK"
} else {
    if (-not (Test-Path $SdkManager)) {
        $clUrl = "https://dl.google.com/android/repository/commandlinetools-win-16111833_latest.zip"
        $clSha = "57d04f2d75eb8e8fffc5000a987e5de4b5a63e9d"
        $zip = Get-File $clUrl "commandlinetools-win-latest.zip" -Sha1 $clSha
        $latest = Join-Path $SdkDir "cmdline-tools\latest"
        New-Item -ItemType Directory -Force -Path (Split-Path -Parent $latest) | Out-Null
        # the zip has a top-level cmdline-tools\ folder; strip it so that
        # bin\sdkmanager.bat ends up directly under cmdline-tools\latest\
        Expand-Zip $zip $latest
        if (-not (Test-Path $SdkManager)) {
            $inner = @(Get-ChildItem $latest -Directory -ErrorAction SilentlyContinue |
                       Where-Object { Test-Path (Join-Path $_.FullName "bin\sdkmanager.bat") })
            if ($inner.Count -ge 1) {
                $tmp2 = Join-Path $ToolsRoot "cmdline_tmp2"
                if (Test-Path $tmp2) { Remove-Item $tmp2 -Recurse -Force }
                Move-Item $inner[0].FullName $tmp2
                Remove-Item $latest -Recurse -Force
                Move-Item $tmp2 $latest
            }
        }
        Ok "cmdline-tools ready: $SdkManager"
    } else {
        Ok "cmdline-tools already present"
    }

    if (-not (Test-Path $SdkManager)) { Die "sdkmanager not found, cannot continue" }

    # Pre-accept licenses, otherwise sdkmanager blocks waiting for input
    $licDir = Join-Path $SdkDir "licenses"
    New-Item -ItemType Directory -Force -Path $licDir | Out-Null
    Set-Content -Path (Join-Path $licDir "android-sdk-license") -Value "`n8933bad161af4178b1185d1a37fbf41ea5269c55`nd56f5187479451eabf01fb78af6dfcb131a6481e`n24333f8a63b6825ea9c5514f83c2829b004d1fee" -Encoding ASCII
    Set-Content -Path (Join-Path $licDir "android-sdk-preview-license") -Value "`n84831b9409646a918e30573bab4c9c91346d8abd" -Encoding ASCII

    $env:JAVA_HOME = $JdkDir
    $aapt2      = Join-Path $SdkDir "build-tools\30.0.3\aapt2.exe"
    $androidJar = Join-Path $SdkDir "platforms\android-30\android.jar"
    $installed  = (Test-Path $aapt2) -and (Test-Path $androidJar)

    if ($installed -and -not $Force) {
        Ok "SDK components already present"
    } elseif ((Test-Node) -and (Test-Path $script:DlHelper)) {
        # -------------------------------------------------------------------
        # Primary path: resolve package URLs from Google's repository XML and
        # download them directly with the Node helper.
        #
        # Why not sdkmanager: the current cmdline-tools ships an "Android CLI"
        # shim whose very first action is to create a bin directory; in some
        # environments (restricted ACLs, sandboxing, offline mirror setups) that
        # fails with "Failed to create bin dir / access denied" even for
        # `--help`. Direct download is deterministic and easy to verify.
        # -------------------------------------------------------------------
        Say "  resolving package URLs from repository2-3.xml ..."
        $repoXml = Join-Path $CacheDir "repository2-3.xml"
        $repoUrl = "https://dl.google.com/android/repository/repository2-3.xml"
        if ((-not (Test-Path $repoXml)) -or $Force) {
            if (-not (Get-FileViaNode $repoUrl $repoXml "" "")) { Die "cannot download $repoUrl" }
        } else {
            Ok "cached repository2-3.xml"
        }

        $pkgs = @(
            @{ Name = "platforms;android-30"; Dest = "platforms\android-30"; Check = "android.jar" },
            @{ Name = "build-tools;30.0.3";   Dest = "build-tools\30.0.3";   Check = "aapt2.exe" },
            @{ Name = "platform-tools";       Dest = "platform-tools";       Check = "adb.exe" }
        )

        $failedPkgs = @()
        foreach ($p in $pkgs) {
            $destPath = Join-Path $SdkDir $p.Dest
            $checkPath = Join-Path $destPath $p.Check
            if ((Test-Path $checkPath) -and -not $Force) {
                Ok "$($p.Name) already installed"
                continue
            }
            $meta = Resolve-SdkPackage -RepoXml $repoXml -PackageName $p.Name
            if (-not $meta) {
                Warn "cannot resolve $($p.Name) in repository2-3.xml, skipping"
                $failedPkgs += $p.Name
                continue
            }

            $zipName = Split-Path $meta.Url -Leaf
            $zipPath = Join-Path $CacheDir $zipName
            Say "  downloading $($p.Name)  ($zipName)"
            if (-not (Get-FileViaNode $meta.Url $zipPath $meta.Sha "")) {
                # 单包失败不致命: 已下载的内容会保留, 重跑本脚本即可续上
                Warn "download failed for $($p.Name), skipping (rerun this script to resume)"
                $failedPkgs += $p.Name
                continue
            }

            # Retry wrapper: on Windows a freshly written file can still be
            # briefly locked by the writer, which makes Remove-Item/Move-Item
            # fail with access denied.
            $ok = $false
            for ($try = 1; $try -le 5; $try++) {
                try {
                    if (Test-Path $destPath) { Remove-Item $destPath -Recurse -Force -ErrorAction Stop }
                    New-Item -ItemType Directory -Force -Path $destPath | Out-Null
                    # 注意: 不加 --strip-top —— Android SDK 包里那层 android-11/ 是真内容所在,
                    # 剥掉它会得到空目录; 由下面的 Move-PackageToRoot 负责把结构摆正。
                    & node $script:DlHelper unzip --zip $zipPath --dest $destPath
                    if ($LASTEXITCODE -ne 0) { throw "unzip exit $LASTEXITCODE" }
                    if (-not (Move-PackageToRoot $destPath $p.Check)) {
                        throw "package layout unexpected, $($p.Check) not found in $destPath"
                    }
                    $ok = $true
                    break
                } catch {
                    Warn "extract attempt $try failed: $($_.Exception.Message)"
                    Start-Sleep -Seconds 2
                }
            }
            if (-not $ok) {
                Warn "cannot extract $($p.Name) (zip kept at $zipPath)"
                $failedPkgs += $p.Name
                continue
            }
            if (-not (Test-Path $checkPath)) {
                Warn "$($p.Name) extracted but $($p.Check) is missing"
                $failedPkgs += $p.Name
                continue
            }
            Ok "$($p.Name) installed -> $destPath"
        }

        if ($failedPkgs.Count -gt 0) {
            Warn "these packages are still missing: $($failedPkgs -join ', ')"
            Warn "just rerun: powershell -NoProfile -ExecutionPolicy Bypass -File scripts\setup-toolchain.ps1"
        }
    } else {
        # -------------------------------------------------------------------
        # Fallback: the classic sdkmanager flow (works when the CLI is healthy)
        # -------------------------------------------------------------------
        Warn "Node helper unavailable; falling back to sdkmanager"
        Say "  running sdkmanager (first run downloads ~210MB) ..."
        & $SdkManager --sdk_root="$SdkDir" "platform-tools" "platforms;android-30" "build-tools;30.0.3"
        if ($LASTEXITCODE -ne 0) { Die "sdkmanager failed (exit $LASTEXITCODE)" }
    }

    if (-not (Test-Path $aapt2))      { Die "missing build-tools\30.0.3\aapt2.exe" }
    if (-not (Test-Path $androidJar)) { Die "missing platforms\android-30\android.jar" }
    Ok "SDK ready: build-tools 30.0.3 + platforms;android-30"
}

# ===========================================================================
# 3. Gradle 6.7.1
# ===========================================================================
$GradleDir = Join-Path $ToolsRoot "gradle-6.7.1"
$GradleBat = Join-Path $GradleDir "bin\gradle.bat"

Step "3/3 Gradle 6.7.1"
if ($SkipGradle) {
    Warn "-SkipGradle: skipping Gradle"
} elseif ((Test-Path $GradleBat) -and -not $Force) {
    Ok "Gradle already present: $GradleDir"
} else {
    $gUrl = "https://services.gradle.org/distributions/gradle-6.7.1-bin.zip"
    $gSha = "3239b5ed86c3838a37d983ac100573f64c1f3fd8e1eb6c89fa5f9529b5ec091d"
    $zip = Get-File $gUrl "gradle-6.7.1-bin.zip" -Sha256 $gSha
    Expand-Zip $zip $GradleDir
    if (-not (Test-Path $GradleBat)) {
        $inner = @(Get-ChildItem $GradleDir -Directory -ErrorAction SilentlyContinue |
                   Where-Object { Test-Path (Join-Path $_.FullName "bin\gradle.bat") })
        if ($inner.Count -ge 1) {
            $tmp = Join-Path $ToolsRoot "gradle_tmp"
            if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
            Move-Item $inner[0].FullName $tmp
            Remove-Item $GradleDir -Recurse -Force
            Move-Item $tmp $GradleDir
        }
    }
    if (-not (Test-Path $GradleBat)) { Die "no bin\gradle.bat after extraction" }
    Ok "Gradle ready: $GradleDir"
}

# ===========================================================================
# local.properties
# ===========================================================================
Step "writing local.properties"
$lp = Join-Path $ProjectDir "local.properties"
$sdkProp = ($SdkDir -replace '\\', '\\')
$lines = @()
$lines += "# generated by scripts\setup-toolchain.ps1"
$lines += "# Android SDK location (portable, under $ToolsRoot)"
$lines += "sdk.dir=$sdkProp"
$lines += ""
$lines += "# release signing; if the keystore is missing the build falls back to the debug key"
$releaseKs = Join-Path $ProjectDir "keystore\release.jks"
if (Test-Path $releaseKs) {
    $lines += "BT_KEYSTORE_FILE=keystore/release.jks"
    $lines += "BT_KEYSTORE_PASSWORD=btprobe123"
    $lines += "BT_KEY_ALIAS=btprobe"
    $lines += "BT_KEY_PASSWORD=btprobe123"
    Ok "found keystore\release.jks, signing config written"
} else {
    $lines += "# BT_KEYSTORE_FILE=keystore/release.jks"
    $lines += "# BT_KEYSTORE_PASSWORD=btprobe123"
    $lines += "# BT_KEY_ALIAS=btprobe"
    $lines += "# BT_KEY_PASSWORD=btprobe123"
    Warn "keystore\release.jks not found yet; run scripts\gen-keystore.bat then rerun this script"
}
Set-Content -Path $lp -Value $lines -Encoding UTF8
Ok "wrote $lp"

# ===========================================================================
# Summary
# ===========================================================================
Step "all set"
Say "  JAVA_HOME = $JdkDir"
Say "  SDK       = $SdkDir"
Say "  GRADLE    = $GradleBat"
Say ""
Say "Next steps (either one):"
Say "  scripts\build.cmd                 # build with the portable Gradle"
Say "  set JAVA_HOME=$JdkDir"
Say "  set ANDROID_HOME=$SdkDir"
Say "  gradlew.bat assembleRelease       # build with the wrapper"
Say ""
  Say "Output: app\build\outputs\apk\release\bt-desktop-<version>-release.apk"
