@echo off
call "%~dp0start-plus.cmd" --mysql %*
exit /b %errorlevel%
