@echo off
REM Run once: puts a "ClaudeBot" icon on your Desktop that starts the robot brain.
cd /d "%~dp0"
powershell -NoProfile -Command "$s=(New-Object -ComObject WScript.Shell).CreateShortcut([Environment]::GetFolderPath('Desktop')+'\ClaudeBot.lnk'); $s.TargetPath='%~dp0ClaudeBot.bat'; $s.WorkingDirectory='%~dp0'; $s.IconLocation='%SystemRoot%\System32\SHELL32.dll,43'; $s.Save()"
echo Done! Double-click "ClaudeBot" on your Desktop to start the robot brain.
pause
