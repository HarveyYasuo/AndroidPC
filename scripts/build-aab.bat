@echo off
REM Genera el App Bundle firmado para Google Play.
REM Requiere: JDK (Temurin 21) + Android SDK (ver local.properties).
setlocal
call "%~dp0_jdk.bat" || exit /b 1
cd /d "%~dp0.."
call gradlew.bat :app:bundleRelease --no-configuration-cache --console=plain
