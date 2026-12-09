@echo off
setlocal
cd /d "%~dp0"
if not exist classes mkdir classes
"D:\Java\bin\javac.exe" -encoding UTF-8 -d classes ..\..\app\src\main\java\com\example\movir\StreamProxy.java ClockTest.java
if errorlevel 1 exit /b 1
node run.js
exit /b %errorlevel%
