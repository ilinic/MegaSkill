@echo off
setlocal
cd /d "%~dp0"
where java >nul 2>&1 || (echo Java 21+ is required. & exit /b 1)
where mvn >nul 2>&1 || (echo Maven is required. & exit /b 1)
call mvn -B -f agent\pom.xml clean package
if errorlevel 1 exit /b 1
echo Built agent\target\megaskill.jar
