using System;
using System.Diagnostics;
using System.Linq;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Media;

namespace Rafale;

public partial class SettingsWindow : Window
{
    readonly Store store = Store.Shared;
    // paliers de limite de vitesse (Ko/s)
    static readonly int[] limits = [256, 512, 1024, 2048, 5120, 10240, 25600, 51200, 102400];
    bool loading = true;

    public SettingsWindow()
    {
        InitializeComponent();
        VersionText.Text = "Rafale " + System.Reflection.Assembly.GetExecutingAssembly().GetName().Version!.ToString(3);
        Dialogs.Sheet(this);
        var s = store.Settings;
        DirText.Text = s.DefaultDir.Replace(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "~");
        Concurrent.Value = s.MaxConcurrent;
        Connections.Value = s.Connections;
        Concurrent.ValueChanged += v => store.UpdateSettings(x => x.MaxConcurrent = v);
        Connections.ValueChanged += v => store.UpdateSettings(x => x.Connections = v);
        AskOn.IsChecked = s.AskBeforeDownload;
        RoutedEventHandler ask = (_, _) => store.UpdateSettings(x => x.AskBeforeDownload = AskOn.IsChecked == true);
        AskOn.Checked += ask; AskOn.Unchecked += ask;   // pas Click : suit aussi le clavier et l'accessibilité
        LimitOn.IsChecked = s.SpeedLimitKBs != null;
        OrganizeOn.IsChecked = s.Organize;
        // planificateur, fin de téléchargement (pas Click : suit aussi le clavier)
        void Toggle(CheckBox c, bool on, Action<AppSettings, bool> set)
        {
            c.IsChecked = on;
            RoutedEventHandler h = (_, _) => { store.UpdateSettings(x => set(x, c.IsChecked == true)); SyncExtras(); };
            c.Checked += h; c.Unchecked += h;
        }
        Toggle(OffPeakOn, s.OffPeakOnly, (x, v) => x.OffPeakOnly = v);
        Toggle(HashOn, s.HashOnDone, (x, v) => x.HashOnDone = v);
        Toggle(ExtractOn, s.AutoExtract, (x, v) => x.AutoExtract = v);
        Toggle(ExtractDeleteOn, s.ExtractDelete, (x, v) => x.ExtractDelete = v);
        SyncExtras();
        foreach (var c in Categories.All.Where(c => c != Category.Other))
        {
            var chip = new Border { Background = Theme.Brush("recess"), CornerRadius = new CornerRadius(8), Padding = new Thickness(6), Margin = new Thickness(0, 0, 8, 8), Width = 150 };
            var row = new StackPanel { Orientation = Orientation.Horizontal };
            row.Children.Add(new Border
            {
                Width = 22, Height = 22, CornerRadius = new CornerRadius(6), Background = Theme.Brush(c.Token(), 0.14),
                BorderBrush = Theme.Brush(c.Token(), 0.28), BorderThickness = new Thickness(1),
                Child = new TextBlock { Text = c.Glyph(), Style = (Style)FindResource("Icon"), FontSize = 10, Foreground = Theme.Brush(c.Token()) },
            });
            row.Children.Add(new TextBlock { Text = c.Title(), FontSize = 12, Margin = new Thickness(8, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center });
            chip.Child = row;
            Chips.Children.Add(chip);
        }
        BuildThemes();
        SyncLimit();
        RemoveModeBox.ItemsSource = new[] { L10n.T("Demander"), L10n.T("Garder le fichier"), L10n.T("Supprimer le fichier") };
        RemoveModeBox.SelectedIndex = Array.IndexOf(removeModes, s.RemoveMode) is var rm and >= 0 ? rm : 0;
        foreach (var (kind, label) in new[] { (StorageKind.S3, "Ajouter S3"), (StorageKind.WebDav, "Ajouter WebDAV"), (StorageKind.Ftp, "Ajouter FTP"),
                                              (StorageKind.Sftp, "Ajouter SFTP"), (StorageKind.Scp, "Ajouter SCP"), (StorageKind.KDrive, "Ajouter kDrive") })
        {
            var b = new Button { Content = "+  " + L10n.T(label), Margin = new Thickness(0, 0, 8, 8) };
            b.SetResourceReference(StyleProperty, "Secondary");
            b.Click += (_, _) => new StorageWindow(new CloudStorage { Kind = kind }) { Owner = this }.ShowDialog();
            AddStorageButtons.Children.Add(b);
        }
        Cloud.Shared.Changed += SyncStorages;
        Closed += (_, _) => Cloud.Shared.Changed -= SyncStorages;
        SyncStorages();
        loading = false;
        Loaded += async (_, _) => AriaVersion.Text = await Task.Run(Aria2.Version);
    }

    // MARK: apparence

    /// Vignettes « Automatique » puis les thèmes de themes.json ; un clic applique tout de suite et mémorise.
    void BuildThemes()
    {
        foreach (var id in Theme.Presets.Select(p => p.Id).Prepend("auto"))
        {
            var name = id == "auto" ? L10n.T("Automatique") : Theme.Get(id).Title;
            var rb = new RadioButton { GroupName = "theme", IsChecked = Theme.Choice == id, Content = Swatch(id, name) };
            if (id == "auto") rb.ToolTip = L10n.T("Suit le thème de Windows : %@ en sombre, %@ en clair", Theme.Get("nuit").Title, Theme.Get("clair").Title);
            rb.SetResourceReference(StyleProperty, "ThemeTile");
            AutomationProperties.SetName(rb, name);
            rb.Checked += (_, _) =>
            {
                if (loading || store.Settings.Theme == id) return;
                store.UpdateSettings(x => x.Theme = id);
                Theme.Apply(id);
            };
            Themes.Children.Add(rb);
        }
    }

    static FrameworkElement Swatch(string id, string name)
    {
        var preview = new Grid { Height = 58 };
        if (id == "auto")
        {
            // les deux thèmes suivis, côte à côte
            preview.ColumnDefinitions.Add(new ColumnDefinition());
            preview.ColumnDefinitions.Add(new ColumnDefinition());
            var right = Mini(Theme.Get("clair"), new CornerRadius(0, 9, 9, 0), new Thickness(0, 11, 9, 11), new CornerRadius(0, 5, 5, 0));
            Grid.SetColumn(right, 1);
            preview.Children.Add(Mini(Theme.Get("nuit"), new CornerRadius(9, 0, 0, 9), new Thickness(9, 11, 0, 11), new CornerRadius(5, 0, 0, 5)));
            preview.Children.Add(right);
        }
        else preview.Children.Add(Mini(Theme.Get(id), new CornerRadius(9), new Thickness(9, 11, 9, 11), new CornerRadius(5)));
        var sp = new StackPanel { Width = 92 };
        sp.Children.Add(preview);
        sp.Children.Add(new TextBlock { Text = name, FontSize = 12, Margin = new Thickness(2, 6, 0, 1) });
        return sp;
    }

    /// Mini-aperçu aux couleurs propres du thème : fond, carte (surface), ligne de texte, barre en dégradé.
    static Border Mini(Theme.Preset p, CornerRadius outer, Thickness cardMargin, CornerRadius card)
    {
        SolidColorBrush B(string k) { var b = new SolidColorBrush(p.C[k]); b.Freeze(); return b; }
        var col = new StackPanel();
        col.Children.Add(new Border { Height = 4, Width = 30, HorizontalAlignment = HorizontalAlignment.Left, CornerRadius = new CornerRadius(2), Background = B("text") });
        col.Children.Add(new Border { Height = 3, Width = 20, HorizontalAlignment = HorizontalAlignment.Left, CornerRadius = new CornerRadius(1.5), Background = B("muted"), Margin = new Thickness(0, 3, 0, 0) });
        col.Children.Add(new Border { Height = 5, CornerRadius = new CornerRadius(2.5), Margin = new Thickness(0, 5, 0, 0),
            Background = new LinearGradientBrush(p.C["accentA"], p.C["accentB"], 0) });
        return new Border
        {
            Background = B("bg"), BorderBrush = B("stroke"), BorderThickness = new Thickness(1), CornerRadius = outer,
            Child = new Border { Background = B("surface"), BorderBrush = B("stroke"), BorderThickness = new Thickness(1), CornerRadius = card,
                Padding = new Thickness(6, 5, 6, 5), Margin = cardMargin, VerticalAlignment = VerticalAlignment.Center, Child = col },
        };
    }

    void SyncLimit()
    {
        var cur = store.Settings.SpeedLimitKBs;
        LimitPanel.Visibility = cur != null ? Visibility.Visible : Visibility.Collapsed;
        Chips.Visibility = store.Settings.Organize ? Visibility.Visible : Visibility.Collapsed;
        if (cur is int k)
        {
            var i = Array.FindIndex(limits, l => l >= k);
            LimitSlider.Value = i < 0 ? limits.Length - 1 : i;
            LimitValue.Text = Fmt.Bytes(k * 1024L) + "/s";
        }
    }

    void SyncStorages()
    {
        var list = Cloud.Shared.Storages;
        CloudIntro.Visibility = list.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        StoragesPanel.Children.Clear();
        foreach (var st in list)
        {
            var row = new DockPanel { Margin = new Thickness(0, 0, 0, 10) };
            var edit = new Button { Content = L10n.T("Modifier"), VerticalAlignment = VerticalAlignment.Center };
            edit.SetResourceReference(StyleProperty, "Secondary");
            var cur = st;
            edit.Click += (_, _) => new StorageWindow(cur) { Owner = this }.ShowDialog();
            DockPanel.SetDock(edit, Dock.Right);
            row.Children.Add(edit);
            row.Children.Add(new Border
            {
                Width = 26, Height = 26, CornerRadius = new CornerRadius(7), Background = Theme.Brush("info", 0.14), Margin = new Thickness(0, 0, 10, 0),
                Child = new TextBlock { Text = "\uE753", Style = (Style)FindResource("Icon"), FontSize = 11, Foreground = Theme.Brush("info") },
            });
            var t = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
            t.Children.Add(new TextBlock { Text = st.DisplayName, FontSize = 13 });
            t.Children.Add(new TextBlock
            {
                Text = st.KindTitle + (st.AutoUpload ? "  ·  " + L10n.T("envoi automatique") : ""), FontSize = 11,
                Foreground = Theme.Brush(st.AutoUpload ? "success" : "muted"),
            });
            row.Children.Add(t);
            StoragesPanel.Children.Add(row);
        }
    }

    void SyncExtras()
    {
        var s = store.Settings;
        OffPeakRow.Visibility = s.Slots.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        ExtractDeleteRow.Visibility = s.AutoExtract ? Visibility.Visible : Visibility.Collapsed;
        RulesUi.FillSlots(SlotsPanel, this, SyncExtras);
        RulesUi.FillRules(RulesPanel, this, SyncExtras);
    }

    void AddSlot_Click(object s, RoutedEventArgs e)
    {
        if (RulesUi.SlotDialog(this, null) is { } sl) store.UpdateSettings(x => x.Slots = [.. x.Slots, sl]);
        SyncExtras();
    }

    void AddRule_Click(object s, RoutedEventArgs e)
    {
        if (RulesUi.RuleDialog(this, null).rule is { } r) store.UpdateSettings(x => x.SiteRules = [.. x.SiteRules, r]);
        SyncExtras();
    }

    static readonly string[] removeModes = ["ask", "keep", "delete"];
    void RemoveMode_Changed(object s, RoutedEventArgs e)
    {
        if (loading || RemoveModeBox.SelectedIndex < 0) return;
        var m = removeModes[RemoveModeBox.SelectedIndex];
        if (m != store.Settings.RemoveMode) store.UpdateSettings(x => x.RemoveMode = m);
    }

    void ChangeDir_Click(object s, RoutedEventArgs e)
    {
        if (Dialogs.ChooseFolder(store.Settings.DefaultDir, this) is not string d) return;
        store.UpdateSettings(x => x.DefaultDir = d);
        DirText.Text = d.Replace(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "~");
    }

    void LimitOn_Click(object s, RoutedEventArgs e)
    {
        store.UpdateSettings(x => x.SpeedLimitKBs = LimitOn.IsChecked == true ? 2048 : null);
        SyncLimit();
    }

    void LimitSlider_ValueChanged(object s, RoutedPropertyChangedEventArgs<double> e)
    {
        if (loading || store.Settings.SpeedLimitKBs == null) return;
        var v = limits[(int)Math.Round(e.NewValue)];
        if (v == store.Settings.SpeedLimitKBs) return;
        store.UpdateSettings(x => x.SpeedLimitKBs = v);
        LimitValue.Text = Fmt.Bytes(v * 1024L) + "/s";
    }

    void Organize_Click(object s, RoutedEventArgs e)
    {
        store.UpdateSettings(x => x.Organize = OrganizeOn.IsChecked == true);
        SyncLimit();
    }

    void Reinstall_Click(object s, RoutedEventArgs e) => Integration.Register();
    void ShowExt_Click(object s, RoutedEventArgs e) => MainWindow.Reveal(Integration.ExtensionDir);
    void Data_Click(object s, RoutedEventArgs e) => Process.Start(new ProcessStartInfo(Store.Support) { UseShellExecute = true });
}
