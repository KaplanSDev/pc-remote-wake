@echo off
setlocal enabledelayedexpansion
chcp 65001 >nul
echo ============================================================
echo   PC Kapatma Ajani - Kilit Ekraninda Bile Calisacak Sekilde Kurulum
echo ============================================================
echo.

set "SCRIPT=%~dp0pc_power_agent.py"
set "ENVFILE=%~dp0.env"

if not exist "%ENVFILE%" (
    echo [UYARI] "%ENVFILE%" bulunamadi!
    echo         Lutfen once .env.example dosyasini .env olarak kopyalayip doldurun.
    echo.
)

set "PYW="
for /f "delims=" %%I in ('where pythonw.exe 2^>nul') do (
    if not defined PYW set "PYW=%%I"
)
if not defined PYW (
    for /f "delims=" %%I in ('where pyw.exe 2^>nul') do (
        if not defined PYW set "PYW=%%I"
    )
)
if not defined PYW (
    for /d %%D in ("%LOCALAPPDATA%\Programs\Python\Python3*") do (
        if exist "%%D\pythonw.exe" if not defined PYW set "PYW=%%D\pythonw.exe"
    )
)

if not defined PYW (
    echo [HATA] pythonw.exe bulunamadi! Lutfen Python 3 kurup PATH'e ekleyin.
    pause
    exit /b 1
)

echo Kullanilan Python: "%PYW%"
echo Ajan Betigi      : "%SCRIPT%"
echo.

:: Varsa eski kullanici oturumundaki kopyayi kapat
powershell -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name='pythonw.exe' OR Name='python.exe'\" | Where-Object { $_.CommandLine -like '*pc_power_agent.py*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }"

schtasks /Delete /TN "PCPowerAgent" /F >nul 2>&1
schtasks /Create /TN "PCPowerAgent" /TR "\"%PYW%\" \"%SCRIPT%\"" /SC ONSTART /RU SYSTEM /RL HIGHEST /F
if %ERRORLEVEL% EQU 0 (
    echo [OK] Zamanlanmis gorev SYSTEM olarak kuruldu!
    echo      Artik bilgisayar acildigi an Windows girisi yapmadan once bile telefondan yonetebilirsiniz.
    schtasks /Run /TN "PCPowerAgent"
    echo [OK] Ajan baslatildi!
) else (
    echo [HATA] Lutfen bu dosyaya sag tiklayip "Yonetici olarak calistir" secin!
)
echo.
pause
