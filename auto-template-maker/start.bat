@echo off
rem Auto popup-rule template maker launcher
rem Uses the tool-local .venv (Python 3.11 with Pillow) if present.
cd /d "%~dp0"
set "PYTHON_CMD=python"
if exist ".venv\Scripts\python.exe" set "PYTHON_CMD=.venv\Scripts\python.exe"
"%PYTHON_CMD%" main.py
if errorlevel 1 pause
