@echo off
rem Commit, push and create GitHub release from WORKLOG.md  (double-click, or: release.bat -DryRun / -GitOnly / -Yes)
chcp 65001 >nul
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\release.ps1" %*
set "SCRIPT_EXIT_CODE=%errorlevel%"
echo.
pause
exit /b %SCRIPT_EXIT_CODE%
