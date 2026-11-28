# Active l'élément nommé $Name dans la fenêtre Rafale (UI Automation) : sélection, bouton ou clic.
param([string]$Name)
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
$root = [System.Windows.Automation.AutomationElement]::RootElement
$win = $root.FindFirst([System.Windows.Automation.TreeScope]::Children,
    (New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::NameProperty, 'Rafale')))
if (-not $win) { 'fenêtre introuvable'; exit 1 }
$el = $win.FindFirst([System.Windows.Automation.TreeScope]::Descendants,
    (New-Object System.Windows.Automation.PropertyCondition([System.Windows.Automation.AutomationElement]::NameProperty, $Name)))
if (-not $el) { "élément introuvable : $Name"; exit 1 }
# remonte jusqu'à un parent sélectionnable / cliquable
$walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker
for ($e = $el; $e; $e = $walker.GetParent($e)) {
    foreach ($p in @([System.Windows.Automation.SelectionItemPattern]::Pattern, [System.Windows.Automation.InvokePattern]::Pattern)) {
        $o = $null
        if ($e.TryGetCurrentPattern($p, [ref]$o)) {
            if ($o -is [System.Windows.Automation.SelectionItemPattern]) { $o.Select() } else { $o.Invoke() }
            "ok : $Name"; exit 0
        }
    }
}
"aucune action possible : $Name"; exit 1
