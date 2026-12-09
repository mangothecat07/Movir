@echo off
rem Runs the shipped StreamProxy and Subtitles classes on the desktop JVM.
rem Neither imports Android, so this exercises exactly the bytecode in the APK.
setlocal
set "JAVA_HOME=D:\Java"
set "OUT=%TEMP%\movir-sim"
if exist "%OUT%" rmdir /s /q "%OUT%"
mkdir "%OUT%\src\com\example\movir"
copy "%~dp0..\app\src\main\java\com\example\movir\Subtitles.java"     "%OUT%\src\com\example\movir\" >nul
copy "%~dp0..\app\src\main\java\com\example\movir\Segments.java"      "%OUT%\src\com\example\movir\" >nul
copy "%~dp0..\app\src\main\java\com\example\movir\StreamProxy.java"   "%OUT%\src\com\example\movir\" >nul
copy "%~dp0Harness.java"                                             "%OUT%\src\com\example\movir\" >nul
"%JAVA_HOME%\bin\javac.exe" -encoding UTF-8 -d "%OUT%\classes" ^
  "%OUT%\src\com\example\movir\Subtitles.java" ^
  "%OUT%\src\com\example\movir\Segments.java" ^
  "%OUT%\src\com\example\movir\StreamProxy.java" ^
  "%OUT%\src\com\example\movir\Harness.java" || exit /b 1
pushd "%OUT%"
"%JAVA_HOME%\bin\java.exe" -cp classes com.example.movir.Harness
popd
