@echo off
setlocal
cd /d "%~dp0"
if not exist "agent\target\megaskill.jar" (echo Build MegaSkill first. & exit /b 1)
if defined JAVA_HOME (
  "%JAVA_HOME%\bin\java.exe" -jar "agent\target\megaskill.jar" --perf-report
) else (
  java -jar "agent\target\megaskill.jar" --perf-report
)
exit /b %errorlevel%
