@echo off
setlocal
set "ROOT=%~dp0"
if exist "%ROOT%python-win\python.exe" (
    "%ROOT%python-win\python.exe" "%ROOT%sensor_lab.py" %*
) else (
    py -3 "%ROOT%sensor_lab.py" %*
)
if errorlevel 1 pause
