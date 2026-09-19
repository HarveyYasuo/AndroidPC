@echo off
REM Genera el APK release firmado (instalacion directa).
setlocal
call "%~dp0_jdk.bat" || exit /b 1
cd /d "%~dp0.."
call gradlew.bat :app:assembleRelease --no-configuration-cache --console=plain
