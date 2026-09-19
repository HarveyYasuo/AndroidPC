@echo off
REM Genera el APK debug (para pruebas locales).
setlocal
call "%~dp0_jdk.bat" || exit /b 1
cd /d "%~dp0.."
call gradlew.bat :app:assembleDebug --no-configuration-cache --console=plain
