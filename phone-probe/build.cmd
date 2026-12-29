@echo off
rem Compiles the phone probe into build\call-audio-probe.jar. Does not touch the phone.
setlocal
cd /d "%~dp0"
set "SDK=D:\Android\Sdk"
set "ANDROID_JAR=%SDK%\platforms\android-36\android.jar"

if exist build\classes rmdir /s /q build\classes
mkdir build\classes || exit /b 1
javac -nowarn --release 17 -encoding UTF-8 -cp "%ANDROID_JAR%" -d build\classes src\CallAudioProbe.java || exit /b 1
call "%SDK%\build-tools\36.1.0\d8.bat" --min-api 33 --lib "%ANDROID_JAR%" --output build\call-audio-probe.jar build\classes\*.class || exit /b 1
echo Build OK: %CD%\build\call-audio-probe.jar
