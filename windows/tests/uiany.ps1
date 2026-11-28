# Diagnostic UIA : liste les fenêtres de premier niveau, ou clique un élément par nom (tout type) dans toute fenêtre.
param([string]$Click = '', [switch]$Select)
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
$A = [System.Windows.Automation.AutomationElement]
$root = $A::RootElement
if (-not $Click) {
  foreach ($w in $root.FindAll([System.Windows.Automation.TreeScope]::Children, [System.Windows.Automation.Condition]::TrueCondition)) { Write-Host ("fenetre : '{0}' ({1})" -f $w.Current.Name, $w.Current.ClassName) }
  exit 0
}
$cond = New-Object System.Windows.Automation.PropertyCondition ($A::NameProperty), $Click
$e = $root.FindFirst([System.Windows.Automation.TreeScope]::Descendants, $cond)
if (-not $e) { Write-Host "introuvable : $Click"; exit 1 }
foreach ($p in $e.GetSupportedPatterns()) {
  if ($Select -and $p.ProgrammaticName -like 'SelectionItem*') { $e.GetCurrentPattern($p).Select(); Write-Host "selection : $Click"; exit 0 }
  if (-not $Select -and $p.ProgrammaticName -like 'Invoke*') { $e.GetCurrentPattern($p).Invoke(); Write-Host "clic : $Click"; exit 0 }
}
Write-Host ("pas de pattern adapte : " + (($e.GetSupportedPatterns() | % ProgrammaticName) -join ','))
