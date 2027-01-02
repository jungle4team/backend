@echo off
setlocal
cd /d "%~dp0" || exit /b 1
if "%~1"=="" (
  echo Drag a completed compare_... folder onto report.cmd.
  pause
  exit /b 1
)
set "OUT=%~dp0reports\%~nx1_%RANDOM%"
py -3 -B relay.py "%~f1" --output "%OUT%"
if not exist "%OUT%\report.html" (
  pause
  exit /b 1
)
start "" "%OUT%\report.html"
