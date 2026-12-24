@echo off
setlocal
cd /d "%~dp0"
where python.exe >nul 2>&1
if errorlevel 1 (
    echo Python 3.11 or newer is required. Install Python and add it to PATH.
    exit /b 1
)
python -X utf8 start_plus.py %*
exit /b %errorlevel%
