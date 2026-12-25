@echo off
rem Danpung-Only-WiFidriver GitHub release - runs release.ps1 (double-click)
rem Options: release.bat -DryRun / -Yes / -NoRelease / -MoveTag
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0release.ps1" %*
echo.
pause
