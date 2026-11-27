@echo off
title ClaudeBot brain
cd /d "%~dp0"
echo.
echo   ClaudeBot is waking up...
echo   Dashboard: http://localhost:8766   (opens in a few seconds)
echo   To stop: close this window.
echo.
start "" /min cmd /c "timeout /t 8 /nobreak >nul & start http://localhost:8766"
claude --model sonnet --settings claudebot_settings.json "Wake up! Start your life loop."
