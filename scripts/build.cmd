@echo off
rem ===========================================================================
rem  build.cmd -- build the APK for the Android 4.4.3 head unit
rem
rem  What it does:
rem    1) locate JDK / Android SDK (portable _tools\ first, then env vars)
rem    2) run scripts\setup-toolchain.ps1 if anything is missing
rem    3) create the signing keystore if needed
rem    4) build the release APK
rem    5) verify the v1 (JAR) signature and copy APKs into dist\
rem
rem  Usage:
rem      scripts\build.cmd            build release
rem      scripts\build.cmd clean      clean then build
rem      scripts\build.cmd debug      build the debug variant
rem
rem  ASCII-only on purpose: cmd.exe reads .bat files with the system ANSI
rem  codepage, so UTF-8 Chinese comments can be mis-decoded and executed.
rem ===========================================================================
setlocal enabledelayedexpansion
set "PROJ=%~dp0.."
cd /d "%PROJ%"
set "PROJ=%CD%"
set "TOOLS=%PROJ%\..\_tools"

echo ============================================================
echo  bt-desktop  ^|  car head-unit bluetooth lyric desktop
echo  project: %PROJ%
echo ============================================================

rem ---------------------------------------------------------------------------
rem 1) JAVA_HOME
rem ---------------------------------------------------------------------------
if not "%JAVA_HOME%"=="" (
  if exist "%JAVA_HOME%\bin\java.exe" (
    echo [JDK] using existing JAVA_HOME=%JAVA_HOME%
    goto :jdk_ready
  )
)
if exist "%TOOLS%\jdk\bin\java.exe" (
  set "JAVA_HOME=%TOOLS%\jdk"
  echo [JDK] using portable JDK: %TOOLS%\jdk
  goto :jdk_ready
)
where java >nul 2>nul
if not errorlevel 1 (
  echo [JDK] using java from PATH
  goto :jdk_ready
)
echo [JDK] no JDK found, running setup-toolchain.ps1 ...
powershell -NoProfile -ExecutionPolicy Bypass -File "scripts\setup-toolchain.ps1"
if errorlevel 1 ( echo [ERROR] toolchain setup failed & exit /b 1 )
if exist "%TOOLS%\jdk\bin\java.exe" set "JAVA_HOME=%TOOLS%\jdk"
:jdk_ready

rem ---------------------------------------------------------------------------
rem 2) Android SDK
rem ---------------------------------------------------------------------------
if exist "%TOOLS%\sdk\platforms\android-30\android.jar" (
  set "ANDROID_HOME=%TOOLS%\sdk"
  set "ANDROID_SDK_ROOT=%TOOLS%\sdk"
  echo [SDK] using portable SDK: %TOOLS%\sdk
  goto :sdk_ready
)
if not "%ANDROID_HOME%"=="" (
  if exist "%ANDROID_HOME%\platforms\android-30\android.jar" (
    echo [SDK] using existing ANDROID_HOME=%ANDROID_HOME%
    goto :sdk_ready
  )
)
echo [SDK] android-30 platform not found, running setup-toolchain.ps1 ...
powershell -NoProfile -ExecutionPolicy Bypass -File "scripts\setup-toolchain.ps1"
if errorlevel 1 ( echo [ERROR] toolchain setup failed & exit /b 1 )
if exist "%TOOLS%\sdk\platforms\android-30\android.jar" (
  set "ANDROID_HOME=%TOOLS%\sdk"
  set "ANDROID_SDK_ROOT=%TOOLS%\sdk"
)
:sdk_ready

rem ---------------------------------------------------------------------------
rem 3) signing keystore
rem ---------------------------------------------------------------------------
if not exist "keystore\release.jks" (
  echo [SIGN] keystore\release.jks missing, generating one ...
  call "scripts\gen-keystore.bat"
)

rem ---------------------------------------------------------------------------
rem 4) Gradle
rem ---------------------------------------------------------------------------
set "GRADLE_CMD="
if exist "%TOOLS%\gradle-6.7.1\bin\gradle.bat" set "GRADLE_CMD=%TOOLS%\gradle-6.7.1\bin\gradle.bat"
if "%GRADLE_CMD%"=="" (
  where gradle >nul 2>nul
  if not errorlevel 1 set "GRADLE_CMD=gradle"
)
if "%GRADLE_CMD%"=="" (
  echo [Gradle] falling back to the wrapper ^(gradlew.bat^), it downloads gradle-6.7.1 on first use
  set "GRADLE_CMD=gradlew.bat"
)

rem Gradle needs a writable home + temp dir; keeping them inside the workspace
rem also avoids sandbox/ACL problems with %USERPROFILE%\.gradle
if "%GRADLE_USER_HOME%"=="" set "GRADLE_USER_HOME=%PROJ%\..\_gradle-home"
if not exist "%GRADLE_USER_HOME%" mkdir "%GRADLE_USER_HOME%"
if "%TMP%"=="" set "TMP=%PROJ%\..\_tmp"
if not exist "%TMP%" mkdir "%TMP%"

rem AGP writes telemetry to %USERPROFILE%\.android; if that is not writable it
rem prints a scary "AnalyticsSettings call failed" stack trace (harmless, but
rem confusing). Disabling telemetry keeps the build log clean.
set "ANDROID_ENABLE_ANALYTICS_SALT=0"

set "TASK=assembleRelease"
if /i "%~1"=="clean" set "TASK=clean assembleRelease"
if /i "%~1"=="debug" set "TASK=assembleDebug"

echo.
echo [BUILD] %GRADLE_CMD% --no-daemon %TASK%
echo ------------------------------------------------------------
call "%GRADLE_CMD%" --no-daemon --console=plain %TASK%
if errorlevel 1 (
  echo.
  echo [ERROR] build failed. common causes:
  echo    * cannot download android-30 / build-tools 30.0.3 -^> rerun setup-toolchain.ps1 -Proxy ...
  echo    * JAVA_HOME points at JDK 16+ -^> AGP 4.2.2 only supports JDK 8..15
  exit /b 1
)

rem ---------------------------------------------------------------------------
rem 5) collect artifacts + verify v1 signature
rem ---------------------------------------------------------------------------
echo.
echo [OUT] collecting APKs ...
if not exist dist mkdir dist
set "FOUND=0"
for %%F in ("app\build\outputs\apk\release\*.apk") do (
  if exist "%%~fF" (
    copy /y "%%~fF" "dist\" >nul
    echo    %%~nxF  ^(%%~zF bytes^)
    set "FOUND=1"
  )
)
if "%FOUND%"=="0" (
  echo [WARN] no APK found, check the build output above
  exit /b 1
)

echo.
echo [VERIFY] v1 ^(JAR^) signature -- the only scheme Android 4.4 accepts
powershell -NoProfile -ExecutionPolicy Bypass -File "scripts\verify-apk.ps1" -ApkDir "dist"

echo.
echo ============================================================
echo  done. APKs are in: %PROJ%\dist\
echo  install: copy the APK to a USB stick and open it on the head unit,
  echo           or use: adb install -r dist\bt-desktop-<version>-release.apk
echo ============================================================
endlocal
