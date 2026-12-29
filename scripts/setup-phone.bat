@echo off
setlocal
cd /d "%~dp0.."
set PHONE=%~1
if "%PHONE%"=="" (
  for /f "skip=1 tokens=1,2" %%a in ('adb devices') do (
    if "%%b"=="device" if not "%%a"=="192.168.0.80:5555" set PHONE=%%a
  )
)
if "%PHONE%"=="" (
  echo Phone not found. Enable Wireless debugging / connect ADB, or pass the serial:
  echo   scripts\setup-phone.bat 192.168.0.78:PORT
  exit /b 1
)
if not exist "dist\LeanMirror-3.0-universal.apk" (
  echo Building LeanMirror phone app...
  call gradlew.bat assembleRelease || exit /b 1
  copy /Y "app\build\outputs\apk\release\app-release.apk" "dist\LeanMirror-3.0-universal.apk" >nul
)
echo Phone: %PHONE%
adb -s "%PHONE%" install -r "dist\LeanMirror-3.0-universal.apk"
if errorlevel 1 exit /b 1

rem Permissions that cannot be granted from the phone UI:
adb -s "%PHONE%" shell pm grant com.leanhome.mirror android.permission.WRITE_SECURE_SETTINGS
adb -s "%PHONE%" shell appops set com.leanhome.mirror PROJECT_MEDIA allow

rem Enable the TV-remote control accessibility service, keeping any existing services.
set "SVC=com.leanhome.mirror/com.leanhome.mirror.ControlAccessibilityService"
set "EXISTING="
for /f "delims=" %%A in ('adb -s "%PHONE%" shell settings get secure enabled_accessibility_services') do set "EXISTING=%%A"
if /I "%EXISTING%"=="null" set "EXISTING="
echo %EXISTING% | findstr /C:"com.leanhome.mirror/com.leanhome.mirror.ControlAccessibilityService" >nul
if errorlevel 1 (
  if defined EXISTING (
    adb -s "%PHONE%" shell settings put secure enabled_accessibility_services "%EXISTING%:%SVC%"
  ) else (
    adb -s "%PHONE%" shell settings put secure enabled_accessibility_services "%SVC%"
  )
)
adb -s "%PHONE%" shell settings put secure accessibility_enabled 1
adb -s "%PHONE%" shell settings put system screen_off_timeout 30000

rem Build + start the audio helper daemon (loopback audio: phone speaker muted while casting).
call scripts\phone-audio-helper.bat "%PHONE%"
echo.
echo Phone is ready. Open LeanMirror on the TV (LeanHome tile) and tap Start mirroring.
