@echo off
rem Build package into dist\  (double-click, or: build.bat -Version 1.2.3 / -SkipTests)
chcp 65001 >nul
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\build.ps1" %*
set "SCRIPT_EXIT_CODE=%errorlevel%"
echo.
pause
exit /b %SCRIPT_EXIT_CODE%
