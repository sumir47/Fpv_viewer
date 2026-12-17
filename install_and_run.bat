@echo off
rem FPV Viewer - one-click setup and start for Windows.
rem First run creates a private Python environment next to this file and installs
rem the packages into it (nothing is installed system-wide). Later runs just start.
rem Any extra arguments are passed through, e.g.:  install_and_run.bat --check
setlocal
cd /d "%~dp0"

where python >nul 2>&1
if errorlevel 1 (
  echo Python was not found. Install Python 3.9 or newer from https://www.python.org/downloads/
  echo and tick "Add python.exe to PATH" in the installer, then run this again.
  pause
  exit /b 1
)

if not exist ".venv\Scripts\python.exe" (
  echo Creating a private Python environment...
  python -m venv .venv
  if errorlevel 1 (
    echo Could not create the environment.
    pause
    exit /b 1
  )
)

if not exist ".venv\.installed" (
  echo Installing packages - first run only, this can take a minute...
  ".venv\Scripts\python.exe" -m pip install --upgrade pip >nul 2>&1
  ".venv\Scripts\python.exe" -m pip install -r requirements.txt
  if errorlevel 1 (
    echo.
    echo Package installation failed - check your internet connection and try again.
    pause
    exit /b 1
  )
  echo installed> ".venv\.installed"
)

".venv\Scripts\python.exe" fpv_viewer.py %*
echo.
pause
