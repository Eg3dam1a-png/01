@echo off
setlocal
rem ============================================================
rem  QQBiliJump build script (Windows)
rem  Prereqs: JDK 8+ (JAVA_HOME or PATH), Android SDK build-tools
rem  Output : QQBiliJump.apk
rem ============================================================

set "SDK=%LOCALAPPDATA%\Android\Sdk"
if defined ANDROID_HOME set "SDK=%ANDROID_HOME%"
if not exist "%SDK%\build-tools" (
  echo [X] Android SDK build-tools not found: %SDK%
  echo     Install Android SDK or set ANDROID_HOME and retry.
  exit /b 1
)

for /f "delims=" %%d in ('dir /b /ad "%SDK%\build-tools" 2^>nul') do set "BT=%%d"
set "BTDIR=%SDK%\build-tools\%BT%"

set "PLATFORM="
for /f "delims=" %%p in ('dir /b /ad "%SDK%\platforms" 2^>nul') do set "PLATFORM=%SDK%\platforms\%%p\android.jar"

set "XPOSED=%~dp0XposedBridgeApi-82.jar"
if not exist "%XPOSED%" (
  echo [X] Missing XposedBridgeApi-82.jar
  echo     Put it in this folder, then retry.
  exit /b 1
)

rem ---- Prefer javac/keytool/jar from JAVA_HOME ----
set "JAVAC=javac"
set "KEYTOOL=keytool"
set "JARTOOL=jar"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javac.exe" set "JAVAC=%JAVA_HOME%\bin\javac.exe"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\keytool.exe" set "KEYTOOL=%JAVA_HOME%\bin\keytool.exe"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\jar.exe" set "JARTOOL=%JAVA_HOME%\bin\jar.exe"

set "OUT=%~dp0build"
if exist "%OUT%" rmdir /s /q "%OUT%"
mkdir "%OUT%\classes" 2>nul
mkdir "%OUT%\dex" 2>nul

echo [1/4] javac ...
"%JAVAC%" -encoding UTF-8 -source 1.8 -target 1.8 -cp "%XPOSED%;%PLATFORM%" -d "%OUT%\classes" "%~dp0QQBiliJump.java" || exit /b 1

echo [2/4] dex ...
rem feed ALL .class files (incl. inner classes) to d8 one by one via a list
setlocal enabledelayedexpansion
set "FILES="
for /r "%OUT%\classes" %%f in (*.class) do set "FILES=!FILES! "%%f""
if exist "%BTDIR%\d8.bat" (
  call "%BTDIR%\d8.bat" --release --lib "%XPOSED%" --output "%OUT%\dex" %FILES% || exit /b 1
) else (
  call "%BTDIR%\dx.bat" --dex --output="%OUT%\dex\classes.dex" "%OUT%\classes" || exit /b 1
)
endlocal

echo [3/4] package ...
"%BTDIR%\aapt.exe" package -f -M "%~dp0AndroidManifest.xml" -S "%~dp0res" -A "%~dp0assets" -I "%PLATFORM%" -F "%OUT%\unsigned.apk" || exit /b 1
rem classes.dex MUST sit at the APK root (Android requirement)
copy /y "%OUT%\dex\classes.dex" "%OUT%\classes.dex" >nul
cd /d "%OUT%"
"%BTDIR%\aapt.exe" add unsigned.apk classes.dex || exit /b 1

echo [4/4] align + sign ...
if not exist "%~dp0debug.keystore" (
  "%KEYTOOL%" -genkeypair -v -keystore "%~dp0debug.keystore" -alias qqbilijump -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android -dname "CN=QQBiliJump" >nul 2>nul
)
"%BTDIR%\zipalign.exe" -f 4 unsigned.apk aligned.apk || exit /b 1
if exist "%BTDIR%\apksigner.bat" (
  call "%BTDIR%\apksigner.bat" sign --ks "%~dp0debug.keystore" --ks-pass pass:android --key-pass pass:android --out "%~dp0QQBiliJump.apk" aligned.apk || exit /b 1
) else (
  copy /y aligned.apk "%~dp0QQBiliJump.apk" >nul
  echo [W] apksigner not found, APK unsigned.
)
echo.
echo Done: %~dp0QQBiliJump.apk
