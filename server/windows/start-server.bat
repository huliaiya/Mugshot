@echo off
cd /d "%~dp0"
title Mugshot Server
echo Starting Mugshot server (Windows 10+)...
echo Config: %cd%\config.json  (created on first run with a random token)
mugshot-server.exe
echo.
echo Server exited. Press any key to close.
pause >nul
