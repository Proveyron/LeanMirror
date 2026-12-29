@echo off
setlocal
cd /d "%~dp0.."
set SDK=%LOCALAPPDATA%\Android\Sdk
set AJ=%SDK%\platforms\android-37.0\android.jar
set D8=%SDK%\build-tools\37.0.0\d8.bat
if not exist "%AJ%" (
  echo android.jar not found at %AJ%
  exit /b 1
)
if exist build\helper rmdir /s /q build\helper
mkdir build\helper\classes
mkdir build\helper\dex
setlocal EnableDelayedExpansion
set FILES=
for /r "audio-helper\src" %%F in (*.java) do (
  set REL=%%F
  call set REL=%%REL:\=/%%"
  set FILES=!FILES! "%%F"
)
javac -source 8 -target 8 -encoding UTF-8 -classpath "%AJ%" -d build\helper\classes %FILES%
if errorlevel 1 exit /b 1
pushd build\helper\classes
jar cf ..\helper-classes.jar .
popd
call "%D8%" --release --min-api 26 --lib "%AJ%" --output build\helper\dex build\helper\helper-classes.jar
if errorlevel 1 exit /b 1
if not exist dist mkdir dist
if exist dist\LeanMirrorAudioHelper.jar del dist\LeanMirrorAudioHelper.jar
pushd build\helper\dex
jar cfM "%~dp0..\dist\LeanMirrorAudioHelper.jar" classes.dex
popd
echo Built dist\LeanMirrorAudioHelper.jar
