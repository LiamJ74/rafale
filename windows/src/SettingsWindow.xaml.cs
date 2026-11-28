using System;
using System.Diagnostics;
using System.Linq;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;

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
        Dialogs.Sheet(this);
        var s = store.Settings;
        DirText.Text = s.DefaultDir.Replace(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "~");
        Concurrent.Value = s.MaxConcurrent;
        Connections.Value = s.Connections;
        Concurrent.ValueChanged += v => store.UpdateSettings(x => x.MaxConcurrent = v);
        Connections.ValueChanged += v => store.UpdateSettings(x => x.Connections = v);
        LimitOn.IsChecked = s.SpeedLimitKBs != null;
        OrganizeOn.IsChecked = s.Organize;
        foreach (var c in Categories.All.Where(c => c != Category.Other))
        {
            var chip = new Border { Background = Theme.Brush(System.Windows.Media.Colors.Black, 0.2), CornerRadius = new CornerRadius(8), Padding = new Thickness(6), Margin = new Thickness(0, 0, 8, 8), Width = 150 };
            var row = new StackPanel { Orientation = Orientation.Horizontal };
            row.Children.Add(new Border
            {
                Width = 22, Height = 22, CornerRadius = new CornerRadius(6), Background = Theme.Brush(c.Color(), 0.14),
                BorderBrush = Theme.Brush(c.Color(), 0.28), BorderThickness = new Thickness(1),
                Child = new TextBlock { Text = c.Glyph(), Style = (Style)FindResource("Icon"), FontSize = 10, Foreground = Theme.Brush(c.Color()) },
            });
            row.Children.Add(new TextBlock { Text = c.Title(), FontSize = 12, Margin = new Thickness(8, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center });
            chip.Child = row;
            Chips.Children.Add(chip);
        }
        SyncLimit();
        RemoveModeBox.ItemsSource = new[] { L10n.T("Demander"), L10n.T("Garder le fichier"), L10n.T("Supprimer le fichier") };
        RemoveModeBox.SelectedIndex = Array.IndexOf(removeModes, s.RemoveMode) is var rm and >= 0 ? rm : 0;
        foreach (var (kind, label) in new[] { (StorageKind.S3, "Ajouter S3"), (StorageKind.WebDav, "Ajouter WebDAV"), (StorageKind.Ftp, "Ajouter FTP"),
                                              (StorageKind.Sftp, "Ajouter SFTP"), (StorageKind.Scp, "Ajouter SCP") })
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
                Width = 26, Height = 26, CornerRadius = new CornerRadius(7), Background = Theme.Brush(Theme.Cyan, 0.14), Margin = new Thickness(0, 0, 10, 0),
                Child = new TextBlock { Text = "\uE753", Style = (Style)FindResource("Icon"), FontSize = 11, Foreground = Theme.Brush(Theme.Cyan) },
            });
            var t = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
            t.Children.Add(new TextBlock { Text = st.DisplayName, FontSize = 13 });
            t.Children.Add(new TextBlock
            {
                Text = st.KindTitle + (st.AutoUpload ? "  ·  " + L10n.T("envoi automatique") : ""), FontSize = 11,
                Foreground = Theme.Brush(st.AutoUpload ? Theme.Green : Theme.Muted),
            });
            row.Children.Add(t);
            StoragesPanel.Children.Add(row);
        }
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
