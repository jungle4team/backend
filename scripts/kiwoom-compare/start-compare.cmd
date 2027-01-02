@echo off
setlocal
cd /d "%~dp0" || exit /b 1
call build.cmd || goto fail
build\x86\VenueTest.exe || goto fail
build\x86\VenueCapture.exe || goto fail
exit /b 0
:fail
pause
exit /b 1
