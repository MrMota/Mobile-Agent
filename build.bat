@echo off
rem Mobile Agent - build the signed release APK on Windows.
rem Usage: build.bat            (assembles + runs unit tests)
rem        build.bat install    (also installs on a USB-connected phone with adb)
setlocal EnableExtensions EnableDelayedExpansion
cd /d "%~dp0"
set "LOG=%~dp0build-log.txt"
echo Mobile Agent build started %date% %time% > "%LOG%"

rem ---------- JDK (17 or 21) ----------
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" goto havejava
for %%D in ("%ProgramFiles%\Android\Android Studio\jbr" "%LOCALAPPDATA%\Programs\Android Studio\jbr" "%ProgramFiles%\Android\Android Studio1\jbr") do (
  if exist "%%~D\bin\java.exe" (set "JAVA_HOME=%%~D" & goto havejava)
)
for /d %%D in ("%USERPROFILE%\.jdks\*17*" "%USERPROFILE%\.jdks\*21*" "%ProgramFiles%\Java\jdk-17*" "%ProgramFiles%\Java\jdk-21*" "%ProgramFiles%\Eclipse Adoptium\jdk-17*" "%ProgramFiles%\Eclipse Adoptium\jdk-21*" "%ProgramFiles%\Microsoft\jdk-17*" "%ProgramFiles%\Microsoft\jdk-21*") do (
  if exist "%%~D\bin\java.exe" (set "JAVA_HOME=%%~D" & goto havejava)
)
echo BUILD FAILED: no JDK 17/21 found. Install Android Studio or set JAVA_HOME. >> "%LOG%"
echo BUILD FAILED: no JDK 17/21 found. Install Android Studio or set JAVA_HOME.
exit /b 1
:havejava
echo JAVA_HOME=%JAVA_HOME% >> "%LOG%"

rem ---------- Android SDK ----------
set "SDK="
if defined ANDROID_HOME if exist "%ANDROID_HOME%\platforms" set "SDK=%ANDROID_HOME%"
if not defined SDK if defined ANDROID_SDK_ROOT if exist "%ANDROID_SDK_ROOT%\platforms" set "SDK=%ANDROID_SDK_ROOT%"
if not defined SDK if exist "%LOCALAPPDATA%\Android\Sdk\platforms" set "SDK=%LOCALAPPDATA%\Android\Sdk"
if not defined SDK (
  echo BUILD FAILED: Android SDK not found. Install Android Studio or set ANDROID_HOME. >> "%LOG%"
  echo BUILD FAILED: Android SDK not found. Install Android Studio or set ANDROID_HOME.
  exit /b 1
)
set "SDKF=%SDK:\=/%"
> local.properties echo sdk.dir=%SDKF%
echo ANDROID SDK=%SDK% >> "%LOG%"

rem ---------- Build ----------
echo Building... (first build downloads Gradle and libraries, 3-10 minutes). Log: %LOG%
call gradlew.bat assembleRelease testReleaseUnitTest --console=plain >> "%LOG%" 2>&1
if errorlevel 1 (
  echo BUILD FAILED: see build-log.txt >> "%LOG%"
  echo BUILD FAILED: see build-log.txt
  exit /b 1
)
if not exist output mkdir output
copy /y "app\build\outputs\apk\release\app-release.apk" "output\MobileAgent-1.4.1.apk" >nul
if errorlevel 1 (
  echo BUILD FAILED: APK not found after build >> "%LOG%"
  exit /b 1
)
echo BUILD SUCCESSFUL: %~dp0output\MobileAgent-1.4.1.apk >> "%LOG%"
echo BUILD SUCCESSFUL: %~dp0output\MobileAgent-1.4.1.apk

if /i "%~1"=="install" (
  "%SDK%\platform-tools\adb.exe" install -r "output\MobileAgent-1.4.1.apk"
)
exit /b 0
