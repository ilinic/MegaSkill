@echo off
setlocal
cd /d "%~dp0"
powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0setup.ps1" %*
if errorlevel 1 (
  echo MegaSkill setup failed. See the message above.
  pause
  exit /b 1
)
exit /b 0
