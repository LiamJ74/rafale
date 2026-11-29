using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace Rafale;

/// Éditeur d'un stockage (S3, WebDAV, FTP/FTPS, SFTP, SCP, kDrive) : champs, test de connexion, envoi automatique.
public sealed class StorageWindow : Window
{
    readonly CloudStorage s;
    readonly bool isNew;
    readonly PasswordBox secret = new() { BorderThickness = new Thickness(0), Background = Brushes.Transparent, FontSize = 12 };
    readonly TextBlock result = new() { FontSize = 12, TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 12, 0, 0), Visibility = Visibility.Collapsed };
    readonly Button save, test;
    readonly StackPanel autoPanel = new();
    readonly List<Func<bool>> required = [];
    readonly List<Button> browsers = [];

    public StorageWindow(CloudStorage storage)
    {
        isNew = Cloud.Shared.Storage(storage.Id) == null;
        s = storage.Clone();
        Title = L10n.T(s.Kind switch
        {
            StorageKind.S3 => "Stockage S3 compatible", StorageKind.WebDav => "Stockage WebDAV",
            StorageKind.Ftp => "Stockage FTP / FTPS", StorageKind.Sftp => "Stockage SFTP", StorageKind.KDrive => "kDrive (API Infomaniak)", _ => "Stockage SCP (SSH)",
        });
        Width = 540; SizeToContent = SizeToContent.Height; ResizeMode = ResizeMode.NoResize;
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        SetResourceReference(BackgroundProperty, "SheetBg");
        SetResourceReference(ForegroundProperty, "Text");
        SetResourceReference(FontFamilyProperty, "UiFont");
        FontSize = 13; UseLayoutRounding = true;
        TextOptions.SetTextFormattingMode(this, TextFormattingMode.Display);
        Dialogs.Sheet(this);

        var f = new StackPanel();
        f.Children.Add(Field(L10n.T("Nom"), s.Name, v => s.Name = v, L10n.T("Mon stockage")));
        switch (s.Kind)
        {
            case StorageKind.S3:
                f.Children.Add(Field(L10n.T("Endpoint"), s.Endpoint, v => s.Endpoint = v, "https://s3.eu-west-3.amazonaws.com", req: true));
                f.Children.Add(Hint(L10n.T("R2 : https://<compte>.r2.cloudflarestorage.com (région « auto »)  ·  B2 : https://s3.<région>.backblazeb2.com")));
                f.Children.Add(Pair(Field(L10n.T("Région"), s.Region, v => s.Region = v, "us-east-1"), Field(L10n.T("Bucket"), s.Bucket, v => s.Bucket = v, "mon-bucket", req: true)));
                f.Children.Add(Field(L10n.T("Préfixe"), s.Folder, v => s.Folder = v, L10n.T("rafale/ (facultatif)"), browse: true));
                f.Children.Add(Field(L10n.T("Access key"), s.AccessKey, v => s.AccessKey = v, "AKIA…", req: true));
                f.Children.Add(Secret(L10n.T("Clé secrète"), req: true));
                f.Children.Add(Choice(L10n.T("Style d'URL"), [L10n.T("Chemin (endpoint/bucket)"), L10n.T("Virtual-host (bucket.endpoint)")], s.PathStyle ? 0 : 1, i => s.PathStyle = i == 0));
                break;
            case StorageKind.WebDav:
                f.Children.Add(Field(L10n.T("URL"), s.Url, v => s.Url = v, "https://cloud.exemple.fr/remote.php/dav/files/moi", req: true));
                f.Children.Add(Field(L10n.T("Utilisateur"), s.User, v => s.User = v));
                f.Children.Add(Secret(L10n.T("Mot de passe")));
                f.Children.Add(Field(L10n.T("Dossier"), s.Folder, v => s.Folder = v, L10n.T("Rafale (facultatif)"), browse: true));
                break;
            case StorageKind.KDrive:
                f.Children.Add(Field(L10n.T("ID du drive"), s.DriveId, v => s.DriveId = new string(v.Where(char.IsAsciiDigit).ToArray()), "1234567", req: true));
                f.Children.Add(Hint(L10n.T("Le nombre dans l'adresse de kDrive : ksuite.infomaniak.com/kdrive/app/drive/ID")));
                f.Children.Add(Secret(L10n.T("Jeton d'API"), req: true));
                f.Children.Add(Hint(L10n.T("Manager Infomaniak → Développeur → Jetons API : créez un jeton avec la portée « kDrive ».")));
                f.Children.Add(Field(L10n.T("Dossier"), s.Folder, v => s.Folder = v, L10n.T("Rafale (facultatif)"), browse: true));
                break;
            default:
                f.Children.Add(Pair(Field(L10n.T("Hôte"), s.Host, v => s.Host = v, "nas.local", req: true),
                                    Field(L10n.T("Port"), s.Port > 0 ? $"{s.Port}" : "", v => s.Port = int.TryParse(v, out var p) ? p : 0, $"{s.EffectivePort}"), 0.3));
                if (s.Kind == StorageKind.Ftp)
                    f.Children.Add(Choice(L10n.T("Chiffrement"), [L10n.T("FTPS explicite (recommandé)"), L10n.T("FTPS implicite"), L10n.T("Aucun (FTP en clair)")],
                        s.FtpMode switch { "implicit" => 1, "none" => 2, _ => 0 }, i => s.FtpMode = new[] { "explicit", "implicit", "none" }[i]));
                f.Children.Add(Field(L10n.T("Utilisateur"), s.User, v => s.User = v, req: true));
                f.Children.Add(Secret(L10n.T("Mot de passe")));
                if (s.Kind != StorageKind.Ftp)
                {
                    f.Children.Add(Field(L10n.T("Clé privée (facultatif)"), s.KeyPath, v => s.KeyPath = v, @"C:\Users\…\.ssh\id_ed25519"));
                    f.Children.Add(Hint(L10n.T("Avec une clé, le mot de passe sert de phrase secrète.")));
                }
                f.Children.Add(Field(L10n.T("Dossier"), s.Folder, v => s.Folder = v, L10n.T("Rafale (facultatif)"), browse: true));
                f.Children.Add(Hint(L10n.T("L'empreinte du serveur est mémorisée à la première connexion ; si elle change, Rafale refuse de se connecter.")));
                break;
        }
        f.Children.Add(Hint(L10n.T("Le secret est chiffré par Windows (DPAPI) pour ton compte uniquement.")));

        f.Children.Add(new Border { Height = 1, Background = Theme.Brush("stroke"), Margin = new Thickness(0, 14, 0, 12) });
        f.Children.Add(SwitchRow(L10n.T("Envoyer automatiquement les téléchargements terminés"), null, s.AutoUpload, v => { s.AutoUpload = v; Sync(); }));
        autoPanel.Children.Add(new TextBlock { Text = L10n.T("Catégories (aucune cochée = toutes)"), FontSize = 11, Foreground = Theme.Brush("muted"), Margin = new Thickness(0, 10, 0, 6) });
        var chips = new WrapPanel();
        foreach (var c in Categories.All) chips.Children.Add(Chip(c));
        autoPanel.Children.Add(chips);
        autoPanel.Children.Add(SwitchRow(L10n.T("Supprimer le fichier local après envoi"), L10n.T("Seulement une fois l'envoi réussi."), s.DeleteLocal, v => s.DeleteLocal = v));
        f.Children.Add(autoPanel);
        f.Children.Add(Hint(L10n.T("Tu peux aussi choisir ce stockage comme destination dans la fenêtre d'ajout : le fichier y est envoyé puis supprimé du PC.")));

        var scroll = new ScrollViewer { Content = f, MaxHeight = 520, VerticalScrollBarVisibility = ScrollBarVisibility.Auto, Padding = new Thickness(0, 0, 6, 0) };
        var root = new StackPanel { Margin = new Thickness(22) };
        root.Children.Add(new TextBlock { Text = Title, FontSize = 17, FontWeight = FontWeights.Bold, Margin = new Thickness(0, 0, 0, 14) });
        root.Children.Add(scroll);
        root.Children.Add(result);

        var bar = new DockPanel { Margin = new Thickness(0, 16, 0, 0), LastChildFill = false };
        save = Btn(L10n.T("Enregistrer"), "Primary");
        save.IsDefault = true;
        save.Click += (_, _) => { s.Name = s.Name.Trim(); Cloud.Shared.Save(s, secret.Password); Close(); };
        var cancel = Btn(L10n.T("Annuler"), "Secondary");
        cancel.IsCancel = true;
        DockPanel.SetDock(save, Dock.Right); DockPanel.SetDock(cancel, Dock.Right);
        save.Margin = new Thickness(8, 0, 0, 0);
        bar.Children.Add(save); bar.Children.Add(cancel);
        if (!isNew)
        {
            var del = Btn(L10n.T("Supprimer"), "Secondary");
            del.Foreground = Theme.Brush("danger");
            del.Margin = new Thickness(0, 0, 8, 0);
            del.Click += (_, _) => { Cloud.Shared.Remove(storage); Close(); };
            bar.Children.Add(del);
        }
        test = Btn(L10n.T("Tester la connexion"), "Secondary");
        test.Click += async (_, _) =>
        {
            test.IsEnabled = false; test.Content = L10n.T("Test en cours…");
            result.Visibility = Visibility.Collapsed;
            var err = await Cloud.Test(s, secret.Password);
            result.Text = (err == null ? "✓  " : "⚠  ") + (err ?? L10n.T("Connexion réussie : écriture et suppression OK") + "\n"
                + (Cloud.ChunkLabel(s) is { } chunk ? L10n.T("Envoi par morceaux : %@", chunk) : L10n.T("Envoi par morceaux : non pris en charge, copie complète")));
            result.Foreground = Theme.Brush(err == null ? "success" : "danger");
            result.Visibility = Visibility.Visible;
            test.Content = L10n.T("Tester la connexion");
            Sync();
        };
        bar.Children.Add(test);
        root.Children.Add(bar);
        Content = root;

        secret.Password = storage.Secret;
        secret.PasswordChanged += (_, _) => Sync();
        Sync();
    }

    void Sync()
    {
        autoPanel.Visibility = s.AutoUpload ? Visibility.Visible : Visibility.Collapsed;
        var ok = required.All(r => r());
        if (save != null) save.IsEnabled = ok;
        if (test != null) test.IsEnabled = ok && (string)test.Content == L10n.T("Tester la connexion");
        foreach (var b in browsers) b.IsEnabled = ok;
    }

    // MARK: champs

    static Button Btn(string text, string style)
    {
        var b = new Button { Content = text };
        b.SetResourceReference(StyleProperty, style);
        return b;
    }

    static TextBlock Label(string t) => new() { Text = t, FontSize = 11, FontWeight = FontWeights.Medium, Foreground = Theme.Brush("muted"), Margin = new Thickness(0, 0, 0, 4) };
    static TextBlock Hint(string t) => new() { Text = t, FontSize = 10.5, Foreground = Theme.Brush("faint"), TextWrapping = TextWrapping.Wrap, Margin = new Thickness(0, 6, 0, 0) };

    static Border Box(UIElement child)
    {
        var b = new Border { Child = child };
        b.SetResourceReference(StyleProperty, "FieldBox");
        return b;
    }

    StackPanel Field(string label, string value, Action<string> set, string placeholder = "", bool req = false, bool browse = false)
    {
        var tb = new TextBox { Text = value };
        System.Windows.Automation.AutomationProperties.SetName(tb, label);
        var ph = new TextBlock { Text = placeholder, FontSize = 12, Foreground = Theme.Brush("faint"), IsHitTestVisible = false, Margin = new Thickness(2, 0, 0, 0),
            Visibility = value == "" ? Visibility.Visible : Visibility.Collapsed };
        tb.TextChanged += (_, _) => { set(tb.Text.Trim()); ph.Visibility = tb.Text == "" ? Visibility.Visible : Visibility.Collapsed; Sync(); };
        if (req) required.Add(() => tb.Text.Trim() != "");
        var g = new Grid(); g.Children.Add(tb); g.Children.Add(ph);
        var sp = new StackPanel { Margin = new Thickness(0, 0, 0, 10) };
        sp.Children.Add(Label(label));
        if (!browse) { sp.Children.Add(Box(g)); return sp; }
        // « Parcourir » : dossiers du serveur avec les champs en cours (stockage pas encore enregistré)
        var b = Btn(L10n.T("Parcourir"), "Secondary");
        b.Margin = new Thickness(8, 0, 0, 0);
        b.Click += (_, _) => { if (FolderBrowser.Pick(s, secret.Password, tb.Text, this) is string p) tb.Text = p; };
        browsers.Add(b);
        var row = new DockPanel();
        DockPanel.SetDock(b, Dock.Right);
        row.Children.Add(b); row.Children.Add(Box(g));
        sp.Children.Add(row);
        return sp;
    }

    StackPanel Secret(string label, bool req = false)
    {
        System.Windows.Automation.AutomationProperties.SetName(secret, label);
        secret.Foreground = Theme.Brush("text");
        secret.CaretBrush = Theme.Brush("info");
        if (req) required.Add(() => secret.Password != "");
        var sp = new StackPanel { Margin = new Thickness(0, 0, 0, 10) };
        sp.Children.Add(Label(label)); sp.Children.Add(Box(secret));
        return sp;
    }

    static Grid Pair(FrameworkElement a, FrameworkElement b, double second = 1)
    {
        var g = new Grid();
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(second < 1 ? 1 - second : 1, GridUnitType.Star) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(12) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(second, GridUnitType.Star) });
        Grid.SetColumn(b, 2);
        g.Children.Add(a); g.Children.Add(b);
        return g;
    }

    static StackPanel Choice(string label, string[] options, int selected, Action<int> set)
    {
        var cb = new ComboBox { ItemsSource = options, SelectedIndex = selected };
        System.Windows.Automation.AutomationProperties.SetName(cb, label);
        cb.SelectionChanged += (_, _) => set(cb.SelectedIndex);
        var sp = new StackPanel { Margin = new Thickness(0, 0, 0, 10) };
        sp.Children.Add(Label(label)); sp.Children.Add(cb);
        return sp;
    }

    static DockPanel SwitchRow(string title, string? sub, bool value, Action<bool> set)
    {
        var d = new DockPanel { Margin = new Thickness(0, 8, 0, 0) };
        var sw = new CheckBox { IsChecked = value, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(16, 0, 0, 0) };
        sw.SetResourceReference(StyleProperty, "Switch");
        System.Windows.Automation.AutomationProperties.SetName(sw, title);
        sw.Click += (_, _) => set(sw.IsChecked == true);
        DockPanel.SetDock(sw, Dock.Right);
        d.Children.Add(sw);
        var t = new StackPanel();
        t.Children.Add(new TextBlock { Text = title, TextWrapping = TextWrapping.Wrap });
        if (sub != null) t.Children.Add(new TextBlock { Text = sub, FontSize = 11, Foreground = Theme.Brush("muted"), Margin = new Thickness(0, 2, 0, 0) });
        d.Children.Add(t);
        return d;
    }

    Button Chip(Category c)
    {
        var on = s.AutoCategories.Contains(c.ToString());
        var check = new TextBlock { Text = "\uE73E", FontFamily = new FontFamily("Segoe Fluent Icons, Segoe MDL2 Assets"), FontSize = 10, Foreground = Theme.Brush("accentA"), VerticalAlignment = VerticalAlignment.Center };
        var border = new Border { CornerRadius = new CornerRadius(8), Padding = new Thickness(6, 5, 8, 5), Margin = new Thickness(0, 0, 6, 6), Width = 150, BorderThickness = new Thickness(1) };
        var row = new DockPanel();
        DockPanel.SetDock(check, Dock.Right);
        row.Children.Add(check);
        row.Children.Add(new Border
        {
            Width = 20, Height = 20, CornerRadius = new CornerRadius(6), Background = Theme.Brush(c.Token(), 0.14), Margin = new Thickness(0, 0, 8, 0),
            Child = new TextBlock { Text = c.Glyph(), FontFamily = new FontFamily("Segoe Fluent Icons, Segoe MDL2 Assets"), FontSize = 10, Foreground = Theme.Brush(c.Token()), HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center },
        });
        row.Children.Add(new TextBlock { Text = c.Title(), FontSize = 12, VerticalAlignment = VerticalAlignment.Center });
        border.Child = row;
        void Paint()
        {
            border.Background = on ? Theme.Brush("accentA", 0.16) : Theme.Brush("recess");
            border.BorderBrush = on ? Theme.Brush("accentA", 0.4) : Brushes.Transparent;
            check.Visibility = on ? Visibility.Visible : Visibility.Hidden;
        }
        Paint();
        var b = new Button { Content = border, Cursor = System.Windows.Input.Cursors.Hand,
            Template = (ControlTemplate)System.Windows.Markup.XamlReader.Parse(
                "<ControlTemplate TargetType=\"Button\" xmlns=\"http://schemas.microsoft.com/winfx/2006/xaml/presentation\"><ContentPresenter/></ControlTemplate>") };
        System.Windows.Automation.AutomationProperties.SetName(b, c.Title());
        b.Click += (_, _) =>
        {
            on = !on;
            if (on) s.AutoCategories.Add(c.ToString()); else s.AutoCategories.Remove(c.ToString());
            Paint();
        };
        return b;
    }
}

/// Navigateur de dossiers distants : liste les sous-dossiers, « Dossier parent », « Choisir ce dossier ».
sealed class FolderBrowser : Window
{
    readonly CloudStorage s;
    readonly string secret;
    readonly TextBlock where = new() { FontSize = 12, TextTrimming = TextTrimming.CharacterEllipsis, Margin = new Thickness(0, 0, 0, 10) };
    readonly StackPanel rows = new();
    string path = "";
    int gen;

    /// Chemin choisi, null si annulé.
    public static string? Pick(CloudStorage s, string secret, string start, Window owner)
    {
        var w = new FolderBrowser(s, secret, start) { Owner = owner };
        return w.ShowDialog() == true ? w.path : null;
    }

    FolderBrowser(CloudStorage storage, string secret, string start)
    {
        s = storage; this.secret = secret;
        Title = L10n.T("Choisir un dossier");
        Width = 440; SizeToContent = SizeToContent.Height; ResizeMode = ResizeMode.NoResize;
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        SetResourceReference(BackgroundProperty, "SheetBg");
        SetResourceReference(ForegroundProperty, "Text");
        SetResourceReference(FontFamilyProperty, "UiFont");
        FontSize = 13; UseLayoutRounding = true;
        TextOptions.SetTextFormattingMode(this, TextFormattingMode.Display);
        Dialogs.Sheet(this);
        where.Foreground = Theme.Brush("muted");

        var root = new StackPanel { Margin = new Thickness(22) };
        root.Children.Add(new TextBlock { Text = Title, FontSize = 17, FontWeight = FontWeights.Bold, Margin = new Thickness(0, 0, 0, 8) });
        root.Children.Add(where);
        root.Children.Add(new ScrollViewer { Content = rows, Height = 300, VerticalScrollBarVisibility = ScrollBarVisibility.Auto });
        var bar = new DockPanel { Margin = new Thickness(0, 16, 0, 0), LastChildFill = false };
        var pick = new Button { Content = L10n.T("Choisir ce dossier"), IsDefault = true, Margin = new Thickness(8, 0, 0, 0) };
        pick.SetResourceReference(StyleProperty, "Primary");
        pick.Click += (_, _) => DialogResult = true;
        var cancel = new Button { Content = L10n.T("Annuler"), IsCancel = true };
        cancel.SetResourceReference(StyleProperty, "Secondary");
        DockPanel.SetDock(pick, Dock.Right); DockPanel.SetDock(cancel, Dock.Right);
        bar.Children.Add(pick); bar.Children.Add(cancel);
        root.Children.Add(bar);
        Content = root;
        Load(CloudStorage.CleanFolder(start));
    }

    async void Load(string p)
    {
        path = p;
        var my = ++gen;
        where.Text = $"{s.DisplayName} / {(p == "" ? L10n.T("Racine") : p)}";
        rows.Children.Clear();
        if (p is not ("" or "/")) rows.Children.Add(Row("\uE74A", L10n.T("Dossier parent"), CloudStorage.ParentFolder(p)));
        var wait = Note("…", "faint");
        rows.Children.Add(wait);
        List<string> dirs = [];
        string? err = null;
        try { dirs = await Cloud.Dirs(s, p, secret); } catch (Exception e) { err = Cloud.Describe(e); }
        if (my != gen) return;   // on a changé de dossier entre-temps
        rows.Children.Remove(wait);
        if (err != null) rows.Children.Add(Note(err, "danger"));
        else if (dirs.Count == 0) rows.Children.Add(Note(L10n.T("Aucun sous-dossier"), "faint"));
        else foreach (var d in dirs) rows.Children.Add(Row("\uE8B7", d, CloudStorage.ChildFolder(p, d)));
    }

    static TextBlock Note(string t, string color) => new() { Text = t, FontSize = 12, Foreground = Theme.Brush(color), TextWrapping = TextWrapping.Wrap, Margin = new Thickness(4, 10, 4, 10) };

    Button Row(string glyph, string text, string target)
    {
        var icon = new TextBlock { Text = glyph, FontFamily = new FontFamily("Segoe Fluent Icons, Segoe MDL2 Assets"), FontSize = 13, Foreground = Theme.Brush("accentA"),
                                   VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 10, 0) };
        var row = new DockPanel();
        DockPanel.SetDock(icon, Dock.Left);
        row.Children.Add(icon);
        row.Children.Add(new TextBlock { Text = text, TextTrimming = TextTrimming.CharacterEllipsis, VerticalAlignment = VerticalAlignment.Center });
        var b = new Button { Content = row, HorizontalContentAlignment = HorizontalAlignment.Stretch, Margin = new Thickness(0, 0, 0, 4) };
        b.SetResourceReference(StyleProperty, "Secondary");
        System.Windows.Automation.AutomationProperties.SetName(b, text);
        b.Click += (_, _) => Load(target);
        return b;
    }
}
