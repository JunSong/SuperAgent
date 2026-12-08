@echo off
rem Starts SuperAgent in the background and opens it in the browser. "superagent-start.cmd force" restarts it.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0superagent-start.ps1" %*
set RC=%ERRORLEVEL%
if not defined SUPERAGENT_NO_PAUSE pause
exit /b %RC%
