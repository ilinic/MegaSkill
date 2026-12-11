@echo off
setlocal
cd /d "%~dp0"
call mvn -B -f agent\pom.xml test
if errorlevel 1 exit /b 1
cd gateway
call npm ci
if errorlevel 1 exit /b 1
call npm run check
if errorlevel 1 exit /b 1
call npm test
exit /b %errorlevel%
