$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
python -m PyInstaller --noconfirm --clean --name LeanMirror --windowed `
  --collect-all av --collect-all pyaudiowpatch --collect-all sounddevice app.py
Write-Host "Built dist\LeanMirror\LeanMirror.exe"
