@echo off
setlocal
rem Run from this script's folder and use the project wrapper (Gradle 9.6.1).
set "PROJECT_DIR=%~dp0"
set "GRADLE=%PROJECT_DIR%gradlew.bat"
if not defined ADB if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" set "ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"
if not defined ADB if defined ANDROID_HOME if exist "%ANDROID_HOME%\platform-tools\adb.exe" set "ADB=%ANDROID_HOME%\platform-tools\adb.exe"
if not defined JAVA_HOME if exist "C:\Program Files\Unity\Hub\Editor\6000.3.17f1\Editor\Data\PlaybackEngines\AndroidPlayer\OpenJDK\bin\java.exe" set "JAVA_HOME=C:\Program Files\Unity\Hub\Editor\6000.3.17f1\Editor\Data\PlaybackEngines\AndroidPlayer\OpenJDK"
if defined JAVA_HOME set "PATH=%JAVA_HOME%\bin;%PATH%"
cd /d "%PROJECT_DIR%"
if errorlevel 1 (
    echo CD FAILED
    exit /b 1
)
echo === BUILDING APK ===
call "%GRADLE%" assembleDebug --no-daemon
if errorlevel 1 (
    echo BUILD FAILED
    exit /b 1
)
copy /y app\build\outputs\apk\debug\app-debug.apk shell-debug.apk
for %%I in (shell-debug.apk) do echo APK SIZE: %%~zI bytes
echo === INSTALLING ON DEVICE ===
"%ADB%" install -r shell-debug.apk
if errorlevel 1 (
    echo INSTALL FAILED
    exit /b 1
)
echo INSTALL SUCCESSFUL
echo === LAUNCHING SHELL ===
"%ADB%" shell am force-stop com.redundantstudios.arcade
"%ADB%" shell monkey -p com.redundantstudios.arcade -c android.intent.category.LAUNCHER 1 >nul 2>&1
ping -n 5 127.0.0.1 >nul
echo LAUNCHED
endlocal