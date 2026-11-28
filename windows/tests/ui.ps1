# Petit pilote UI Automation pour les tests : clique un bouton par son nom dans une fenêtre Rafale.
# Usage : powershell -File ui.ps1 -Button "Suspendre" [-Window "Rafale"] [-List] | -Window "Réglages" -Close
param([string]$Button, [string]$Window = 'Rafale', [switch]$List, [switch]$Close)
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
$root = [System.Windows.Automation.AutomationElement]::RootElement
$cond = New-Object System.Windows.Automation.PropertyCondition ([System.Windows.Automation.AutomationElement]::NameProperty), $Window
# les fenêtres possédées (feuilles, popups) sont des enfants de la fenêtre principale dans l'arbre UIA
$isWin = New-Object System.Windows.Automation.PropertyCondition ([System.Windows.Automation.AutomationElement]::ControlTypeProperty), ([System.Windows.Automation.ControlType]::Window)
$wins = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, (New-Object System.Windows.Automation.AndCondition $cond, $isWin))
foreach ($w in $wins) {
  if ($Close) { $w.GetCurrentPattern([System.Windows.Automation.WindowPattern]::Pattern).Close(); Write-Host "fermee : $Window"; exit 0 }
  $btnCond = New-Object System.Windows.Automation.PropertyCondition ([System.Windows.Automation.AutomationElement]::ControlTypeProperty), ([System.Windows.Automation.ControlType]::Button)
  $btns = $w.FindAll([System.Windows.Automation.TreeScope]::Descendants, $btnCond)
  foreach ($b in $btns) {
    if ($List) { Write-Host ("bouton : '{0}'" -f $b.Current.Name) }
    elseif ($b.Current.Name -eq $Button) {
      $b.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
      Write-Host "clic : $Button"; exit 0
    }
  }
}
if (-not $List) { Write-Host "introuvable : $Button"; exit 1 }
