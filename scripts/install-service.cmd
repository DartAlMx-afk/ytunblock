@echo off
chcp 65001 >nul
powershell -NoProfile -ExecutionPolicy Bypass -Command "Start-Process powershell -Verb RunAs -ArgumentList '-NoProfile','-ExecutionPolicy','Bypass','-File','%~dp0install-service-logged.ps1'"
echo.
echo A UAC window should appear. Confirm it. The installer window will stay open with the result.
pause
