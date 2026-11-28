# Captures : -Demo relance Rafale sur une copie des données de démo (dossier séparé) ; sans -Demo, revient aux vraies données.
param([switch]$Demo)
$d = Join-Path $env:LOCALAPPDATA 'Programs\Rafale'
$exe = Join-Path $d 'Rafale.exe'
if (Test-Path $exe) { Start-Process $exe -ArgumentList '--quit' -Wait; Start-Sleep 3 }
Get-Process Rafale, aria2c -ErrorAction SilentlyContinue | Where-Object { $_.Path -like "$d*" } | Stop-Process -Force
# met à jour l'exe installé
Copy-Item -Force (Join-Path $PSScriptRoot '..\dist\Rafale.exe') $exe
if ($Demo) {
    $demo = Join-Path $env:TEMP 'rafale-demo'
    Remove-Item -Recurse -Force $demo -ErrorAction SilentlyContinue
    New-Item -ItemType Directory $demo | Out-Null
    Copy-Item (Join-Path $PSScriptRoot 'demo\*') $demo
    $env:RAFALE_SUPPORT_DIR = $demo
}
Start-Process $exe
'ok'
