@echo off
rem Measures the loopback proxy's startup cost against a local origin.
rem Uses the shipped StreamProxy.java unchanged: no Android APIs are involved.
setlocal
set "JAVA_HOME=D:\Java"
set "OUT=%TEMP%\movir-latency"
if exist "%OUT%" rmdir /s /q "%OUT%"
mkdir "%OUT%\src\com\example\movir"
copy "%~dp0..\app\src\main\java\com\example\movir\StreamProxy.java" ^
     "%OUT%\src\com\example\movir\" >nul
copy "%~dp0latency\src\com\example\movir\Latency.java"            ^
     "%OUT%\src\com\example\movir\" >nul
"%JAVA_HOME%\bin\javac.exe" -encoding UTF-8 -d "%OUT%\classes" ^
  "%OUT%\src\com\example\movir\StreamProxy.java" ^
  "%OUT%\src\com\example\movir\Latency.java" || exit /b 1
pushd "%OUT%"
"%JAVA_HOME%\bin\java.exe" -cp classes com.example.movir.Latency
popd
