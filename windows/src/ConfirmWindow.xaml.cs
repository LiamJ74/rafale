using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Windows;
using System.Windows.Controls;

namespace Rafale;

/// Petite fenêtre « Lien capturé » quand l'extension (ou un lien magnet) envoie un fichier.
public partial class ConfirmWindow : Window
{
    static readonly List<ConfirmWindow> open = [];
    readonly AddRequest req;
    string dir;

    public static void Show(AddRequest r)
    {
        // règle par site : destination pré-remplie ; « sans demander » = départ direct, comme sans confirmation
        if (Store.Shared.ApplyRule(r)?.Auto == true || !Store.Shared.Settings.AskBeforeDownload) { StartedToast.Show(r); return; }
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
        Theme.TitleBar(this, "bg");
        KeyDown += (_, e) => { if (e.Key == System.Windows.Input.Key.Escape) Close(); };
        req = r;
        dir = r.Dir ?? Store.Shared.Settings.DefaultDir;
        DirText.Text = dir;
        ConnText.Text = L10n.P("%lld connexions", Store.Shared.Settings.Connections);
        string guess = "";
        if (Uri.TryCreate(r.Url, UriKind.Absolute, out var u) && u.Scheme.StartsWith("http"))
            guess = Uri.UnescapeDataString(Path.GetFileName(u.AbsolutePath));
        NameBox.Text = string.IsNullOrEmpty(r.Filename) ? guess : r.Filename;
        Destinations.Fill(Dest, DestRow);
        if (Destinations.Select(Dest, r.Storage) && r.RemoteFolder != null) RemoteBox.Text = r.RemoteFolder;
        Loaded += (_, _) => { NameBox.Focus(); NameBox.SelectAll(); };
    }

    Category Cat => req.Kind == "hls" ? Category.Video : Categories.Of(NameBox.Text);

    void Name_TextChanged(object s, RoutedEventArgs e)
    {
        if (!IsInitialized) return;
        NamePlaceholder.Visibility = NameBox.Text == "" ? Visibility.Visible : Visibility.Collapsed;
        var c = Cat.Token();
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

    void Dest_Changed(object s, RoutedEventArgs e)
    {
        var t = Destinations.Selected(Dest);
        FolderRow.Visibility = t == null ? Visibility.Visible : Visibility.Collapsed;
        RemoteRow.Visibility = t != null ? Visibility.Visible : Visibility.Collapsed;
        RemoteBox.Text = t?.Folder ?? "";     // pré-rempli avec le dossier du stockage
    }

    void Browse_Click(object s, RoutedEventArgs e)
    {
        if (Destinations.Selected(Dest) is { } t && FolderBrowser.Pick(t, t.Secret, RemoteBox.Text, this) is string p) RemoteBox.Text = p;
    }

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
        if (req.Storage != null) req.RemoteFolder = RemoteBox.Text;   // ignoré s'il ne change rien (Store.BufferDir)
        Close();
        await Store.Shared.Add(req);
    }
}

/// Mode sans confirmation : le téléchargement part tout de suite, un avis discret (qui ne prend pas le focus) permet de l'annuler.
sealed class StartedToast : Window
{
    static readonly List<StartedToast> open = [];

    [System.Runtime.InteropServices.DllImport("user32.dll")] static extern int GetWindowLong(IntPtr h, int i);
    [System.Runtime.InteropServices.DllImport("user32.dll")] static extern int SetWindowLong(IntPtr h, int i, int v);

    public static async void Show(AddRequest r)
    {
        r.Ask = null;
        var name = !string.IsNullOrEmpty(r.Filename) ? r.Filename
            : Uri.TryCreate(r.Url, UriKind.Absolute, out var u) && u.Scheme.StartsWith("http") ? Uri.UnescapeDataString(Path.GetFileName(u.AbsolutePath)) : r.Url;
        var t = new StartedToast(name);
        t.Show();
        t.id = await Store.Shared.Add(r);
    }

    string? id;

    StartedToast(string name)
    {
        WindowStyle = WindowStyle.None; AllowsTransparency = true; Background = System.Windows.Media.Brushes.Transparent;
        ResizeMode = ResizeMode.NoResize; ShowInTaskbar = false; Topmost = true; ShowActivated = false;
        Width = 360; SizeToContent = SizeToContent.Height;
        FontFamily = (System.Windows.Media.FontFamily)FindResource("UiFont"); FontSize = 13;
        SetResourceReference(ForegroundProperty, "Text");

        var cat = Categories.Of(name);
        var tile = new Border
        {
            Width = 40, Height = 40, CornerRadius = new CornerRadius(11), BorderThickness = new Thickness(1),
            Background = Theme.Brush(cat.Token(), 0.14), BorderBrush = Theme.Brush(cat.Token(), 0.28),
            Child = new TextBlock { Text = cat.Glyph(), Style = (Style)FindResource("Icon"), FontSize = 17, Foreground = Theme.Brush(cat.Token()) },
        };
        var head = new StackPanel { Orientation = Orientation.Horizontal };
        head.Children.Add(new System.Windows.Shapes.Ellipse { Width = 7, Height = 7, Fill = Theme.Brush("success"), VerticalAlignment = VerticalAlignment.Center });
        head.Children.Add(new TextBlock { Text = L10n.T("Téléchargement lancé"), FontSize = 11, FontWeight = FontWeights.SemiBold, Foreground = Theme.Brush("success"), Margin = new Thickness(6, 0, 0, 0) });
        var text = new StackPanel { Margin = new Thickness(12, 0, 12, 0), VerticalAlignment = VerticalAlignment.Center };
        text.Children.Add(head);
        text.Children.Add(new TextBlock { Text = name, FontWeight = FontWeights.Bold, TextTrimming = TextTrimming.CharacterEllipsis, Margin = new Thickness(0, 3, 0, 0) });
        var cancel = new Button { Content = L10n.T("Annuler"), VerticalAlignment = VerticalAlignment.Center };
        cancel.SetResourceReference(StyleProperty, "Secondary");
        cancel.Click += async (_, _) =>
        {
            Close();
            // id inconnu si aria2 n'était pas encore prêt : on retombe sur le nom
            var j = Store.Shared.Jobs.LastOrDefault(x => id != null ? x.Id == id : x.Name == name);
            if (j != null) await Store.Shared.Remove(j, deleteFile: true);
        };
        var row = new DockPanel();
        DockPanel.SetDock(tile, Dock.Left); DockPanel.SetDock(cancel, Dock.Right);
        row.Children.Add(tile); row.Children.Add(cancel); row.Children.Add(text);
        var card = new Border { CornerRadius = new CornerRadius(14), BorderThickness = new Thickness(1), Padding = new Thickness(14), Margin = new Thickness(12), Child = row,
            Effect = new System.Windows.Media.Effects.DropShadowEffect { BlurRadius = 16, ShadowDepth = 3, Direction = 270, Opacity = 0.3 } };
        card.SetResourceReference(Border.BackgroundProperty, "Popup");
        card.SetResourceReference(Border.BorderBrushProperty, "Stroke");
        Content = card;

        // en haut à droite (le bas est pris par les notifications Windows) ; les suivants s'empilent dessous
        var wa = SystemParameters.WorkArea;
        Left = wa.Right - Width - 4;
        Top = wa.Top + 4;
        Loaded += (_, _) => Top = wa.Top + 4 + open.IndexOf(this) * ActualHeight;
        SourceInitialized += (_, _) =>
        {
            var h = new System.Windows.Interop.WindowInteropHelper(this).Handle;
            SetWindowLong(h, -20, GetWindowLong(h, -20) | 0x08000000 | 0x80);   // WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW
        };
        open.Add(this);
        Closed += (_, _) => open.Remove(this);
        new System.Windows.Threading.DispatcherTimer(TimeSpan.FromSeconds(6), System.Windows.Threading.DispatcherPriority.Normal, (s, _) =>
        {
            ((System.Windows.Threading.DispatcherTimer)s!).Stop();
            if (IsLoaded) Close();
        }, Dispatcher).Start();
    }
}
