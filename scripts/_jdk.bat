@echo off
REM Configura JAVA_HOME para los builds.
REM 1) Temurin 21 en C:\Users\Harvey\jdk21 (independiente de Android Studio).
REM 2) Fallback: el JBR de Android Studio, si existiera.
set "JAVA_HOME="
for /d %%d in ("C:\Users\Harvey\jdk21\jdk-21*") do set "JAVA_HOME=%%~fd"
if not defined JAVA_HOME if exist "C:\Program Files\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
if not defined JAVA_HOME (
  echo [!] No se encontro un JDK. Instala Temurin 21 en C:\Users\Harvey\jdk21
  exit /b 1
)
set "PATH=%JAVA_HOME%\bin;%PATH%"
echo [i] JAVA_HOME=%JAVA_HOME%
exit /b 0
