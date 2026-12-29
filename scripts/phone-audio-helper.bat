@echo off
setlocal
cd /d "%~dp0.."
set SERIAL=%~1
if "%SERIAL%"=="" (
  for /f "skip=1 tokens=1,2" %%a in ('adb devices') do (
    if "%%b"=="device" if not "%%a"=="192.168.0.80:5555" set SERIAL=%%a
  )
)
if "%SERIAL%"=="" (
  echo Phone not found. Enable Wireless debugging / connect ADB, or pass the serial:
  echo   scripts\phone-audio-helper.bat 192.168.0.78:PORT
  exit /b 1
)
if not exist "dist\LeanMirrorAudioHelper.jar" (
  echo Building helper first...
  call "scripts\build-audio-helper.bat" || exit /b 1
)
echo Phone: %SERIAL%
adb -s "%SERIAL%" push "dist\LeanMirrorAudioHelper.jar" /data/local/tmp/leanmirror-audio.jar
if errorlevel 1 exit /b 1
adb -s "%SERIAL%" shell "kill $(cat /data/local/tmp/leanmirror-audio.pid 2>/dev/null) 2>/dev/null; sleep 0.3; CLASSPATH=/data/local/tmp/leanmirror-audio.jar nohup app_process /system/bin com.leanhome.mirror.helper.AudioHelper >/data/local/tmp/leanmirror-audio.log 2>&1 & echo $! > /data/local/tmp/leanmirror-audio.pid"
timeout /t 2 /nobreak >nul
echo.
echo Done. While casting, the phone speaker is muted and only the TV plays.
echo Also exposes the hotspot control port (5G router switch in the app).
echo Run this again after the phone reboots (the helper lives until reboot).
