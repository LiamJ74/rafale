using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace Rafale;

/// Réglages ajoutés en 0.7 (RulesUi.kt côté Android) : planificateur, fin de téléchargement, règles par site ; somme de contrôle.
static class RulesUi
{
    static readonly int[] limits = [0, 512, 1024, 2048, 5120, 10240, 25600];
    static string LimitLabel(int kbs) => kbs == 0 ? L10n.T("Sans limite") : L10n.T("Limité à %@/s", Fmt.Bytes(kbs * 1024L));

    static string FilterLabel(string f) => f switch
    {
        "" => L10n.T("Tout"), "torrent" => L10n.T("Torrents"),
        _ => Enum.TryParse<Category>(f, out var c) ? c.Title() : f,
    };

    /// Petite fenêtre (feuille) au style des autres dialogues.
    public static (Window w, StackPanel root) Sheet(Window? owner, string title, double width = 460)
    {
        var w = new Window
        {
            Title = title, Width = width, SizeToContent = SizeToContent.Height, ResizeMode = ResizeMode.NoResize,
            WindowStartupLocation = owner != null ? WindowStartupLocation.CenterOwner : WindowStartupLocation.CenterScreen,
            Owner = owner, FontSize = 13, UseLayoutRounding = true,
        };
        w.SetResourceReference(Window.BackgroundProperty, "SheetBg");
        w.SetResourceReference(Window.ForegroundProperty, "Text");
        w.SetResourceReference(Window.FontFamilyProperty, "UiFont");
        Dialogs.Sheet(w);
        var root = new StackPanel { Margin = new Thickness(22) };
        root.Children.Add(new TextBlock { Text = title, FontSize = 17, FontWeight = FontWeights.Bold, Margin = new Thickness(0, 0, 0, 8) });
        w.Content = root;
        return (w, root);
    }

    public static Button Btn(string text, string style, Action click)
    {
        var b = new Button { Content = text, Margin = new Thickness(8, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center };
        b.SetResourceReference(FrameworkElement.StyleProperty, style);
        b.Click += (_, _) => click();
        return b;
    }

    static TextBlock Label(string t) => new() { Text = t, FontSize = 12, Foreground = Theme.Brush("muted"), Margin = new Thickness(0, 12, 0, 4) };

    static DockPanel Bar(params Button[] right)
    {
        var bar = new DockPanel { Margin = new Thickness(0, 20, 0, 0), LastChildFill = false };
        foreach (var b in right) { DockPanel.SetDock(b, Dock.Right); bar.Children.Add(b); }
        return bar;
    }

    static CheckBox Switch(bool on, string name)
    {
        var c = new CheckBox { IsChecked = on, VerticalAlignment = VerticalAlignment.Center };
        c.SetResourceReference(FrameworkElement.StyleProperty, "Switch");
        System.Windows.Automation.AutomationProperties.SetName(c, name);
        return c;
    }

    /// Ligne de liste : titre, sous-titre, boutons à droite.
    static DockPanel Row(string title, string sub, params Button[] actions)
    {
        var row = new DockPanel { Margin = new Thickness(0, 0, 0, 10) };
        foreach (var b in actions.Reverse()) { DockPanel.SetDock(b, Dock.Right); row.Children.Add(b); }
        var t = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        t.Children.Add(new TextBlock { Text = title, FontSize = 13, TextTrimming = TextTrimming.CharacterEllipsis });
        t.Children.Add(new TextBlock { Text = sub, FontSize = 11, Foreground = Theme.Brush("muted"), TextTrimming = TextTrimming.CharacterEllipsis });
        row.Children.Add(t);
        return row;
    }

    // MARK: listes des réglages

    public static void FillSlots(Panel panel, Window owner, Action changed)
    {
        panel.Children.Clear();
        var s = Store.Shared.Settings;
        foreach (var (sl, i) in s.Slots.Select((x, i) => (x, i)))
            panel.Children.Add(Row($"{Rules.Hhmm(sl.Start)} – {Rules.Hhmm(sl.End)}", LimitLabel(sl.LimitKBs),
                Btn(L10n.T("Modifier"), "Secondary", () => { if (SlotDialog(owner, sl) is { } n) Store.Shared.UpdateSettings(x => x.Slots = x.Slots.Select((o, j) => j == i ? n : o).ToList()); changed(); }),
                Btn(L10n.T("Supprimer"), "Secondary", () => { Store.Shared.UpdateSettings(x => x.Slots = x.Slots.Where((_, j) => j != i).ToList()); changed(); })));
    }

    public static void FillRules(Panel panel, Window owner, Action changed)
    {
        panel.Children.Clear();
        var list = Store.Shared.Settings.SiteRules;
        for (int i = 0; i < list.Count; i++)
        {
            var (r, at) = (list[i], i);
            var dest = Guid.TryParse(r.Dest, out var id) && Cloud.Shared.Storage(id) is { } st ? "☁ " + st.DisplayName + (r.Folder != null ? "/" + r.Folder : "")
                : r.Dir ?? L10n.T("Dossier par défaut");
            void Move(int d) { Store.Shared.UpdateSettings(x => { var l = x.SiteRules.ToList(); (l[at], l[at + d]) = (l[at + d], l[at]); x.SiteRules = l; }); changed(); }
            var buttons = new List<Button>();
            Button Arrow(string glyph, string name, int d)
            {
                var b = Btn(glyph, "Secondary", () => Move(d));
                System.Windows.Automation.AutomationProperties.SetName(b, L10n.T(name));
                b.ToolTip = L10n.T(name);
                return b;
            }
            if (at > 0) buttons.Add(Arrow("↑", "Monter", -1));
            if (at < list.Count - 1) buttons.Add(Arrow("↓", "Descendre", 1));
            buttons.Add(Btn(L10n.T("Modifier"), "Secondary", () =>
            {
                var (n, delete) = RuleDialog(owner, r);
                if (delete) Store.Shared.UpdateSettings(x => x.SiteRules = x.SiteRules.Where((_, j) => j != at).ToList());
                else if (n != null) Store.Shared.UpdateSettings(x => x.SiteRules = x.SiteRules.Select((o, j) => j == at ? n : o).ToList());
                changed();
            }));
            panel.Children.Add(Row(r.Domain, string.Join("  ·  ", FilterLabel(r.Filter), dest, L10n.T(r.Auto ? "sans demander" : "avec confirmation")), [.. buttons]));
        }
    }

    // MARK: plage horaire

    public static Slot? SlotDialog(Window owner, Slot? slot)
    {
        var (w, root) = Sheet(owner, L10n.T("Plage horaire"), 400);
        var hours = Enumerable.Range(0, 48).Select(i => Rules.Hhmm(i * 30)).ToList();
        ComboBox Time(int m) => new() { ItemsSource = hours, SelectedIndex = Math.Clamp(m / 30, 0, 47), Width = 110 };
        var start = Time(slot?.Start ?? 60);
        var end = Time(slot?.End ?? 420);
        var limit = new ComboBox { ItemsSource = limits.Select(l => l == 0 ? L10n.T("Aucune") : Fmt.Bytes(l * 1024L) + "/s").ToList(),
                                   SelectedIndex = Math.Max(0, Array.IndexOf(limits, slot?.LimitKBs ?? 0)), Width = 150 };
        foreach (var (label, box) in new[] { ("Début", start), ("Fin", end), ("Limite dans la plage", limit) })
        {
            var row = new DockPanel { Margin = new Thickness(0, 8, 0, 0) };
            DockPanel.SetDock(box, Dock.Right);
            System.Windows.Automation.AutomationProperties.SetName(box, L10n.T(label));
            row.Children.Add(box);
            row.Children.Add(new TextBlock { Text = L10n.T(label), VerticalAlignment = VerticalAlignment.Center });
            root.Children.Add(row);
        }
        Slot? result = null;
        var save = Btn(L10n.T("Enregistrer"), "Primary", () => { result = new Slot(start.SelectedIndex * 30, end.SelectedIndex * 30, limits[limit.SelectedIndex]); w.Close(); });
        save.IsDefault = true;
        var cancel = Btn(L10n.T("Annuler"), "Secondary", w.Close);
        cancel.IsCancel = true;
        root.Children.Add(Bar(save, cancel));
        w.ShowDialog();
        return result;
    }

    // MARK: règle par site

    /// (règle enregistrée, supprimée ?) ; (null, false) = annulé.
    public static (SiteRule? rule, bool delete) RuleDialog(Window owner, SiteRule? rule)
    {
        var (w, root) = Sheet(owner, L10n.T("Règle"), 480);
        root.Children.Add(Label(L10n.T("Domaine (sous-domaines compris)")));
        var domain = new TextBox { Text = rule?.Domain ?? "" };
        System.Windows.Automation.AutomationProperties.SetName(domain, L10n.T("Domaine (sous-domaines compris)"));
        var box = new Border { Child = domain };
        box.SetResourceReference(FrameworkElement.StyleProperty, "FieldBox");
        root.Children.Add(box);

        root.Children.Add(Label(L10n.T("Type")));
        var filters = new List<string> { "", "torrent" }.Concat(Categories.All.Where(c => c != Category.Other).Select(c => c.ToString())).ToList();
        var filter = new ComboBox { ItemsSource = filters.Select(FilterLabel).ToList(), SelectedIndex = Math.Max(0, filters.IndexOf(rule?.Filter ?? "")) };
        System.Windows.Automation.AutomationProperties.SetName(filter, L10n.T("Type"));
        root.Children.Add(filter);

        // destination : ce PC (dossier par défaut ou choisi) ou un stockage + dossier distant
        var dest = new ComboBox();
        System.Windows.Automation.AutomationProperties.SetName(dest, L10n.T("Destination"));
        var destRow = new StackPanel();   // masqué sans stockage
        destRow.Children.Add(Label(L10n.T("Destination")));
        destRow.Children.Add(dest);
        root.Children.Add(destRow);
        string? dir = rule?.Dir;
        var dirText = new TextBlock { FontSize = 12, Foreground = Theme.Brush("muted"), VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis };
        void SyncDir() => dirText.Text = dir ?? L10n.T("Dossier par défaut");
        var folderRow = new DockPanel { Margin = new Thickness(0, 8, 0, 0) };
        var reset = Btn(L10n.T("Par défaut"), "Secondary", () => { dir = null; SyncDir(); });
        var change = Btn(L10n.T("Changer…"), "Secondary", () => { if (Dialogs.ChooseFolder(dir ?? Store.Shared.Settings.DefaultDir, w) is string d) { dir = d; SyncDir(); } });
        DockPanel.SetDock(reset, Dock.Right); DockPanel.SetDock(change, Dock.Right);
        folderRow.Children.Add(reset); folderRow.Children.Add(change); folderRow.Children.Add(dirText);
        root.Children.Add(folderRow);
        var remote = new TextBox();
        System.Windows.Automation.AutomationProperties.SetName(remote, L10n.T("Dossier dans le stockage"));
        var browse = Btn(L10n.T("Parcourir"), "Secondary", () =>
        {
            if (Destinations.Selected(dest) is { } t && FolderBrowser.Pick(t, t.Secret, remote.Text, w) is string p) remote.Text = p;
        });
        var remoteRow = new DockPanel { Margin = new Thickness(0, 8, 0, 0) };
        DockPanel.SetDock(browse, Dock.Right);
        remoteRow.Children.Add(browse);
        var remoteBox = new Border { Child = remote };
        remoteBox.SetResourceReference(FrameworkElement.StyleProperty, "FieldBox");
        remoteRow.Children.Add(remoteBox);
        root.Children.Add(remoteRow);
        dest.SelectionChanged += (_, _) =>
        {
            var t = Destinations.Selected(dest);
            folderRow.Visibility = t == null ? Visibility.Visible : Visibility.Collapsed;
            remoteRow.Visibility = t != null ? Visibility.Visible : Visibility.Collapsed;
            remote.Text = t != null && t.Id.ToString() == rule?.Dest && rule.Folder != null ? rule.Folder : t?.Folder ?? "";
        };
        Destinations.Fill(dest, destRow);
        Destinations.Select(dest, rule?.Dest);
        SyncDir();

        var autoRow = new DockPanel { Margin = new Thickness(0, 16, 0, 0) };
        var auto = Switch(rule?.Auto ?? false, L10n.T("Démarrer sans demander"));
        DockPanel.SetDock(auto, Dock.Right);
        autoRow.Children.Add(auto);
        var at = new StackPanel();
        at.Children.Add(new TextBlock { Text = L10n.T("Démarrer sans demander") });
        at.Children.Add(new TextBlock { Text = L10n.T("Sinon la fenêtre « Lien capturé » s'ouvre avec cette destination"), FontSize = 11, Foreground = Theme.Brush("muted"), TextWrapping = TextWrapping.Wrap });
        autoRow.Children.Add(at);
        root.Children.Add(autoRow);

        (SiteRule?, bool) result = (null, false);
        var save = Btn(L10n.T("Enregistrer"), "Primary", () =>
        {
            var t = Destinations.Selected(dest);
            var f = t != null && CloudStorage.CleanFolder(remote.Text) is var cf && cf != CloudStorage.CleanFolder(t.Folder) ? cf : null;
            result = (new SiteRule(Rules.CleanDomain(domain.Text), filters[filter.SelectedIndex], t?.Id.ToString(), t == null ? dir : null, f, auto.IsChecked == true), false);
            w.Close();
        });
        save.IsDefault = true;
        void Sync() => save.IsEnabled = Rules.CleanDomain(domain.Text) != "";
        domain.TextChanged += (_, _) => Sync();
        Sync();
        var other = rule != null ? Btn(L10n.T("Supprimer"), "Secondary", () => { result = (null, true); w.Close(); }) : Btn(L10n.T("Annuler"), "Secondary", w.Close);
        if (rule != null) other.Foreground = Theme.Brush("danger");
        var bar = Bar(save);
        DockPanel.SetDock(other, Dock.Left);
        other.Margin = new Thickness(0);
        bar.Children.Add(other);
        root.Children.Add(bar);
        w.Loaded += (_, _) => domain.Focus();
        w.ShowDialog();
        return result;
    }
}

/// SHA-256 (calculé à la fin, sinon maintenant) avec copie, et vérification d'une somme collée. Calculs hors du thread UI.
static class SumDialog
{
    public static void Show(Window owner, Finished f)
    {
        var (w, root) = RulesUi.Sheet(owner, L10n.T("Somme de contrôle"), 520);
        root.Children.Add(new TextBlock { Text = f.Name, FontSize = 12, Foreground = Theme.Brush("muted"), TextTrimming = TextTrimming.CharacterEllipsis, ToolTip = f.Name });
        root.Children.Add(new TextBlock { Text = "SHA-256", FontWeight = FontWeights.SemiBold, Margin = new Thickness(0, 14, 0, 4) });
        var mono = new FontFamily("Cascadia Mono, Consolas");
        var sha = new TextBox { IsReadOnly = true, FontFamily = mono, FontSize = 11, TextWrapping = TextWrapping.Wrap, BorderThickness = new Thickness(0), Background = Brushes.Transparent };
        sha.SetResourceReference(Control.ForegroundProperty, "Text");
        var copy = RulesUi.Btn(L10n.T("Copier"), "Secondary", () => MainWindow.Copy(f.Sha256 ?? ""));
        var shaRow = new DockPanel();
        DockPanel.SetDock(copy, Dock.Right);
        shaRow.Children.Add(copy); shaRow.Children.Add(sha);
        root.Children.Add(shaRow);
        root.Children.Add(new Border { Height = 1, Margin = new Thickness(0, 14, 0, 14), Background = Theme.Brush("stroke") });
        root.Children.Add(new TextBlock { Text = L10n.T("Vérifier une somme"), FontWeight = FontWeights.SemiBold, Margin = new Thickness(0, 0, 0, 4) });
        var input = new TextBox { FontFamily = mono, FontSize = 12, AcceptsReturn = false };
        System.Windows.Automation.AutomationProperties.SetName(input, L10n.T("Coller une somme MD5, SHA-1, SHA-256 ou SHA-512"));
        var inputBox = new Border { Child = input };
        inputBox.SetResourceReference(FrameworkElement.StyleProperty, "FieldBox");
        root.Children.Add(inputBox);
        var verdict = new TextBlock { Text = L10n.T("Coller une somme MD5, SHA-1, SHA-256 ou SHA-512"), FontSize = 12, Foreground = Theme.Brush("faint"), Margin = new Thickness(0, 8, 0, 0), TextWrapping = TextWrapping.Wrap };
        root.Children.Add(verdict);
        var close = RulesUi.Btn(L10n.T("Fermer"), "Secondary", w.Close);
        close.IsCancel = true;
        var bar = new DockPanel { Margin = new Thickness(0, 18, 0, 0), LastChildFill = false };
        DockPanel.SetDock(close, Dock.Right);
        bar.Children.Add(close);
        root.Children.Add(bar);

        var size = Math.Max(1, f.Size);
        var cts = new CancellationTokenSource();
        w.Closed += (_, _) => cts.Cancel();
        int version = 0;
        string Pct(long n) => $"{n * 100 / size}";

        /// Somme du fichier, progression affichée dans [show] ; null si le fichier manque (ou fenêtre fermée).
        async Task<string?> Compute(string algo, Action<string> show)
        {
            var ui = SynchronizationContext.Current!;
            string last = "";
            return await Task.Run(() =>
            {
                try
                {
                    return Rules.Digest(f.Path, algo, n =>
                    {
                        cts.Token.ThrowIfCancellationRequested();
                        var p = Pct(n);
                        if (p != last) { last = p; ui.Post(_ => show(L10n.T("Calcul du %@… %@ %", algo, p)), null); }
                    });
                }
                catch { return null; }
            });
        }

        async void Check()
        {
            var v = ++version;
            void Say(string text, string color) { if (v != version) return; verdict.Text = text; verdict.Foreground = Theme.Brush(color); }
            if (input.Text.Trim() == "") { Say(L10n.T("Coller une somme MD5, SHA-1, SHA-256 ou SHA-512"), "faint"); return; }
            if (Rules.ParseSum(input.Text) is not { } parsed) { Say(L10n.T("Somme non reconnue"), "faint"); return; }
            var (algo, hex) = parsed;
            string? got;
            if (algo == "SHA-256") { if (f.Sha256 == null) { Say(L10n.T("Calcul du %@… %@ %", algo, "0"), "muted"); return; } got = f.Sha256; }   // repris à la fin du calcul
            else got = await Compute(algo, t => Say(t, "muted"));
            if (got == null) Say(L10n.T("Fichier local introuvable"), "danger");
            else if (got == hex) Say("✓ " + L10n.T("%@ : correspond", algo), "success");
            else Say("✗ " + L10n.T("%@ : ne correspond pas", algo), "danger");
        }
        input.TextChanged += (_, _) => Check();

        sha.Text = f.Sha256 ?? L10n.T("Calcul du %@… %@ %", "SHA-256", "0");
        copy.IsEnabled = f.Sha256 != null;
        w.Loaded += async (_, _) =>
        {
            input.Focus();
            if (f.Sha256 != null) return;
            var h = await Compute("SHA-256", t => sha.Text = t);
            if (cts.IsCancellationRequested) return;
            if (h == null) { sha.Text = L10n.T("Fichier local introuvable"); sha.Foreground = Theme.Brush("danger"); return; }
            f.Sha256 = h; sha.Text = h; copy.IsEnabled = true;
            Store.Shared.SaveHistory();
            Check();
        };
        w.ShowDialog();
    }
}
