@echo off
setlocal
cd /d "%~dp0" || exit /b 1
set "VSWHERE=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
if not exist "%VSWHERE%" goto missing
for /f "usebackq tokens=*" %%i in (`"%VSWHERE%" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "VSPATH=%%i"
if not defined VSPATH goto missing
call "%VSPATH%\Common7\Tools\VsDevCmd.bat" -no_logo -arch=x86 -host_arch=x64 || exit /b 1
if not exist "%VCToolsInstallDir%atlmfc\include\atlhost.h" (
    echo Install ATL for the current x86/x64 MSVC tools in Visual Studio Installer.
    exit /b 1
)
set "TOOLS=%VSPATH%\Common7\IDE\CommonExtensions\Microsoft\CMake"
set "PATH=%TOOLS%\CMake\bin;%TOOLS%\Ninja;%PATH%"
cmake -S . -B build\x86 -G Ninja -DCMAKE_BUILD_TYPE=RelWithDebInfo -DCMAKE_CXX_COMPILER=cl || exit /b 1
cmake --build build\x86 || exit /b 1
echo Ready: build\x86\VenueCapture.exe
exit /b 0
:missing
echo Install Visual Studio Build Tools with C++ x86/x64, Windows SDK, CMake and ATL.
exit /b 1
