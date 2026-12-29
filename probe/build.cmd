@echo off
rem Builds the probe and lays out an installable package folder in probe\build\package.
setlocal
cd /d "%~dp0"

set "VSWHERE=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
for /f "usebackq delims=" %%i in (`"%VSWHERE%" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "VSDIR=%%i"
if not defined VSDIR (
  echo C++ build tools not found.
  exit /b 1
)
call "%VSDIR%\VC\Auxiliary\Build\vcvars64.bat" >nul || exit /b 1

if not exist build\obj mkdir build\obj
if not exist build\package\Assets mkdir build\package\Assets

cl /nologo /std:c++20 /EHsc /W4 /WX /permissive- /utf-8 /O2 /MT /DUNICODE /D_UNICODE /DNOMINMAX ^
   /Fo:build\obj\ /Fe:build\package\phone-probe.exe main.cpp call_audio.cpp realtime_session.cpp voice_bridge.cpp /link windowsapp.lib ole32.lib cfgmgr32.lib advapi32.lib || exit /b 1

copy /y AppxManifest.xml build\package\ >nul || exit /b 1
copy /y Assets\*.png build\package\Assets\ >nul || exit /b 1
echo Build OK: %CD%\build\package
