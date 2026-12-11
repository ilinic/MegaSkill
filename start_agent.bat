@echo off
setlocal
cd /d "%~dp0"
if "%~1"=="" (
  powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0setup.ps1" -StartOnly
  if errorlevel 1 (pause & exit /b 1)
  exit /b 0
)
if not exist "agent\target\megaskill.jar" (echo Run build_agent.bat first. & exit /b 1)
java --add-modules jdk.incubator.vector -jar "agent\target\megaskill.jar" --serve %*
exit /b %errorlevel%
