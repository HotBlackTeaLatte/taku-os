@echo off
rem Double-click entry: runs Start-Taku.ps1 without changing the machine execution policy.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0Start-Taku.ps1" %*
if errorlevel 1 pause
