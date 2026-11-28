# Installe Rafale pour l'utilisateur courant (pas d'admin) : %LOCALAPPDATA%\Programs\Rafale
# Usage : powershell -ExecutionPolicy Bypass -File install.ps1
$ErrorActionPreference = 'Stop'
$src = Split-Path -Parent $MyInvocation.MyCommand.Path
$dst = Join-Path $env:LOCALAPPDATA 'Programs\Rafale'
# arrêt propre de l'instance en cours (aria2 sauvegarde sa session), sinon arrêt forcé
$exe = Join-Path $dst 'Rafale.exe'
if (Test-Path $exe) { Start-Process $exe -ArgumentList '--quit' -Wait; Start-Sleep 3 }
Get-Process Rafale -ErrorAction SilentlyContinue | Where-Object { $_.Path -like "$dst*" } | Stop-Process -Force
Get-Process aria2c -ErrorAction SilentlyContinue | Where-Object { $_.Path -like "$dst*" } | Stop-Process -Force
Start-Sleep -Milliseconds 500
New-Item -ItemType Directory -Force $dst | Out-Null
Copy-Item -Recurse -Force (Join-Path $src '*') $dst -Exclude 'install.ps1'
# Raccourci menu Démarrer
$lnk = Join-Path ([Environment]::GetFolderPath('Programs')) 'Rafale.lnk'
$sh = New-Object -ComObject WScript.Shell
$s = $sh.CreateShortcut($lnk)
$s.TargetPath = Join-Path $dst 'Rafale.exe'
$s.WorkingDirectory = $dst
$s.Save()
# Premier lancement : enregistre rafale://, magnet:, .torrent et le host natif (HKCU)
Start-Process (Join-Path $dst 'Rafale.exe')
Write-Host "Rafale installé dans $dst"
