using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Windows;

namespace Rafale;

/// Petite fenêtre « Lien capturé » quand l'extension (ou un lien magnet) envoie un fichier.
public partial class ConfirmWindow : Window
{
    static readonly List<ConfirmWindow> open = [];
    readonly AddRequest req;
    string dir;

    public static void Show(AddRequest r)
    {
        var w = new ConfirmWindow(r);
        if (open.LastOrDefault() is { } last)
        {
            w.WindowStartupLocation = WindowStartupLocation.Manual;
            w.Left = last.Left + 24; w.Top = last.Top + 24;
        }
        open.Add(w);
        w.Closed += (_, _) => open.Remove(w);
        w.Show();
        w.Activate();
    }

    ConfirmWindow(AddRequest r)
    {
        InitializeComponent();
        Theme.DarkTitleBar(this, Theme.Bg);
        KeyDown += (_, e) => { if (e.Key == System.Windows.Input.Key.Escape) Close(); };
        req = r;
        dir = Store.Shared.Settings.DefaultDir;
        DirText.Text = dir;
        ConnText.Text = L10n.P("%lld connexions", Store.Shared.Settings.Connections);
        string guess = "";
        if (Uri.TryCreate(r.Url, UriKind.Absolute, out var u) && u.Scheme.StartsWith("http"))
            guess = Uri.UnescapeDataString(Path.GetFileName(u.AbsolutePath));
        NameBox.Text = string.IsNullOrEmpty(r.Filename) ? guess : r.Filename;
        Destinations.Fill(Dest, DestRow);
        Loaded += (_, _) => { NameBox.Focus(); NameBox.SelectAll(); };
    }

    Category Cat => req.Kind == "hls" ? Category.Video : Categories.Of(NameBox.Text);

    void Name_TextChanged(object s, RoutedEventArgs e)
    {
        if (!IsInitialized) return;
        NamePlaceholder.Visibility = NameBox.Text == "" ? Visibility.Visible : Visibility.Collapsed;
        var c = Cat.Color();
        Tile.Background = Theme.Brush(c, 0.14); Tile.BorderBrush = Theme.Brush(c, 0.28);
        TileGlyph.Text = Cat.Glyph(); TileGlyph.Foreground = Theme.Brush(c);
        var ext = Path.GetExtension(NameBox.Text).TrimStart('.').ToUpperInvariant();
        ExtBadge.Visibility = ext == "" || ext.Length > 6 ? Visibility.Collapsed : Visibility.Visible;
        ExtText.Text = ext; ExtText.Foreground = Theme.Brush(c); ExtBadge.Background = Theme.Brush(c, 0.15);
        var p = new List<string> { Cat.Title() };
        if (req.Size is double sz && sz > 0) p.Add(Fmt.Bytes((long)sz));
        if (Uri.TryCreate(req.Url, UriKind.Absolute, out var u) && u.Host != "") p.Add(u.Host);
        Meta.Text = string.Join("  ·  ", p);
    }

    void Dest_Changed(object s, RoutedEventArgs e) => FolderRow.Visibility = Destinations.Selected(Dest) == null ? Visibility.Visible : Visibility.Collapsed;

    void ChangeDir_Click(object s, RoutedEventArgs e)
    {
        if (Dialogs.ChooseFolder(dir, this) is string d) { dir = d; DirText.Text = d; }
    }

    void Go_Click(object s, RoutedEventArgs e) => Start(false);
    void Later_Click(object s, RoutedEventArgs e) => Start(true);

    async void Start(bool paused)
    {
        req.Filename = NameBox.Text == "" ? null : NameBox.Text;
        req.Dir = dir;
        req.Ask = null;
        req.Paused = paused;
        req.Storage = Destinations.Selected(Dest)?.Id.ToString();
        Close();
        await Store.Shared.Add(req);
    }
}
