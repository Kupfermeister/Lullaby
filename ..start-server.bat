@echo off
rem Builds Lullaby and starts the test server in run/ (port 25566, 4 GB). Type "stop" to end it.
cd /d "%~dp0"
call gradlew.bat runServer
pause
