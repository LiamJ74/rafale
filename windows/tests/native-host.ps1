# Simule Chrome : lance Rafale.exe comme host natif, envoie un message (4 octets + JSON), lit la réponse.
# Usage : powershell -File native-host.ps1 [-Json '{"action":"ping"}'] [-B64 <json en base64>]
param([string]$Json = '{"action":"ping"}', [string]$B64 = '',
      [string]$Exe = "$env:LOCALAPPDATA\Programs\Rafale\Rafale.exe")
if ($B64) { $Json = [System.Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($B64)) }
$psi = New-Object System.Diagnostics.ProcessStartInfo $Exe
$psi.Arguments = 'chrome-extension://dkiljjhljialmobebpknmeofpdcilllm/ --parent-window=0'
$psi.UseShellExecute = $false
$psi.RedirectStandardInput = $true
$psi.RedirectStandardOutput = $true
$psi.RedirectStandardError = $true
$p = [System.Diagnostics.Process]::Start($psi)
$body = [System.Text.Encoding]::UTF8.GetBytes($Json)
$in = $p.StandardInput.BaseStream
$in.Write([BitConverter]::GetBytes([uint32]$body.Length), 0, 4)
$in.Write($body, 0, $body.Length)
$in.Flush()
$out = $p.StandardOutput.BaseStream
$len = New-Object byte[] 4
$n = 0; while ($n -lt 4) { $r = $out.Read($len, $n, 4 - $n); if ($r -le 0) { break }; $n += $r }
if ($n -lt 4) { $p.WaitForExit(5000) | Out-Null; Write-Host ("PAS DE REPONSE, code {0} : {1}" -f $p.ExitCode, $p.StandardError.ReadToEnd()); exit 1 }
$size = [BitConverter]::ToUInt32($len, 0)
$buf = New-Object byte[] $size
$n = 0; while ($n -lt $size) { $n += $out.Read($buf, $n, $size - $n) }
$p.WaitForExit(5000) | Out-Null
Write-Host ("reponse ({0} octets) : {1}  | code de sortie {2}" -f $size, [System.Text.Encoding]::UTF8.GetString($buf), $p.ExitCode)
