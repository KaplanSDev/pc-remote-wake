#Requires -RunAsAdministrator
$ErrorActionPreference = "Continue"
$proj = $PSScriptRoot
$logFile = Join-Path $proj "setup-pc.log"
Start-Transcript -Path $logFile -Force

Write-Host "=== 1. CP210x ESP32 USB Surucusu Kontrol / Kurulum ===" -ForegroundColor Cyan
$inf = Get-ChildItem (Join-Path $proj "drivers\cp210x") -Recurse -Filter "silabser.inf" -ErrorAction SilentlyContinue | Select-Object -First 1
if ($inf) {
    pnputil /add-driver "$($inf.FullName)" /install
} else {
    Write-Host "Bilgi: Yerel drivers\cp210x klasoru bulunamadi. Gerekirse Silicon Labs CP210x surucusunu resmi sitesinden kurabilirsiniz." -ForegroundColor Yellow
}

Write-Host "`n=== 2. Windows Uzak Masaustu (RDP) Aciliyor ===" -ForegroundColor Cyan
Set-ItemProperty -Path 'HKLM:\System\CurrentControlSet\Control\Terminal Server' -Name "fDenyTSConnections" -Value 0
Set-ItemProperty -Path 'HKLM:\System\CurrentControlSet\Control\Terminal Server\WinStations\RDP-Tcp' -Name "UserAuthentication" -Value 1
Enable-NetFirewallRule -DisplayGroup "Remote Desktop" -ErrorAction SilentlyContinue
Enable-NetFirewallRule -DisplayGroup "Uzak Masaüstü" -ErrorAction SilentlyContinue
netsh advfirewall firewall set rule group="remote desktop" new enable=Yes | Out-Null
Write-Host "RDP etkinlestirildi." -ForegroundColor Green

Write-Host "`n=== 3. Wake-on-LAN icin Hizli Baslatma Kapatiliyor ===" -ForegroundColor Cyan
Set-ItemProperty -Path "HKLM:\SYSTEM\CurrentControlSet\Control\Session Manager\Power" -Name "HiberbootEnabled" -Value 0 -ErrorAction SilentlyContinue
Set-NetAdapterPowerManagement -Name "Ethernet" -WakeOnMagicPacket Enabled -ErrorAction SilentlyContinue
Write-Host "Hizli Baslatma kapatildi ve Ethernet WoL guc yonetimi acildi." -ForegroundColor Green

Write-Host "`n=== 4. Tailscale Kuruluyor (Opsiyonel Uzak Ag Erisimi) ===" -ForegroundColor Cyan
$ts = Get-Command tailscale -ErrorAction SilentlyContinue
if (-not $ts -and -not (Test-Path "C:\Program Files\Tailscale\tailscale.exe")) {
    $wg = Get-Command winget -ErrorAction SilentlyContinue
    if ($wg) {
        winget install --id Tailscale.Tailscale -e --accept-source-agreements --accept-package-agreements
    }
    if (-not (Test-Path "C:\Program Files\Tailscale\tailscale.exe")) {
        Write-Host "Tailscale yukleyici indiriliyor..." -ForegroundColor Yellow
        $tsExe = Join-Path $env:TEMP "tailscale-setup-latest.exe"
        Invoke-WebRequest -Uri "https://pkgs.tailscale.com/stable/tailscale-setup-latest.exe" -OutFile $tsExe -UseBasicParsing
        Start-Process -FilePath $tsExe -ArgumentList "/S" -Wait
    }
} else {
    Write-Host "Tailscale zaten kurulu." -ForegroundColor Green
}

Write-Host "`n=== TAMAMLANDI ===" -ForegroundColor Green
Stop-Transcript
