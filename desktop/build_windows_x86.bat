@echo off
setlocal
cd /d "%~dp0"
py -3.11-32 -m venv .venv-x86
if errorlevel 1 goto :error
.venv-x86\Scripts\python.exe -m pip install --upgrade pip
if errorlevel 1 goto :error
.venv-x86\Scripts\python.exe -m pip install -r requirements-windows-x86.txt
if errorlevel 1 goto :error
.venv-x86\Scripts\pyinstaller.exe --noconfirm --clean --onefile --windowed --name MalekPlayer-Desktop-X86 --paths . malekplayer_desktop.py
if errorlevel 1 goto :error
echo.
echo Build complete: dist\MalekPlayer-Desktop-X86.exe
pause
exit /b 0
:error
echo.
echo Build failed. Check the error shown above.
pause
exit /b 1
