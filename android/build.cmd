@echo off
rem Builds the debug APK. Uses the Gradle and caches already on drive D:.
setlocal
cd /d "%~dp0"
set "JAVA_HOME=C:\Program Files\Java\jdk-24"
set "ANDROID_HOME=D:\Android\Sdk"
set "GRADLE_USER_HOME=D:\Android\candy-gradle"
for /d %%d in ("%GRADLE_USER_HOME%\wrapper\dists\gradle-8.14.7-bin\*") do set "GRADLE=%%d\gradle-8.14.7\bin\gradle.bat"
call "%GRADLE%" --console=plain -q %* || exit /b 1
