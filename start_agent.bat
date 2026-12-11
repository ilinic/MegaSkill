@echo off
setlocal
cd /d "%~dp0"
if not exist "agent\target\megaskill.jar" (echo Run build_agent.bat first. & exit /b 1)
java -jar "agent\target\megaskill.jar" --serve %*
exit /b %errorlevel%
