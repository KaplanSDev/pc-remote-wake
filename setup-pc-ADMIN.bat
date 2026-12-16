@echo off
chcp 65001 >nul
echo ============================================================
echo   PC Uzaktan Erisim + Wake-on-LAN Kurulumu (Yonetici)
echo ============================================================
echo.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0setup-pc.ps1"
echo.
echo Islem tamamlandi!
pause
