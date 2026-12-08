@echo off
rem Stops SuperAgent.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0superagent-stop.ps1" %*
set RC=%ERRORLEVEL%
if not defined SUPERAGENT_NO_PAUSE pause
exit /b %RC%
