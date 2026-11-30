using System;
using System.Linq;
using System.Windows;

namespace Rafale;

public partial class AddWindow : Window
{
    readonly Store store = Store.Shared;
    string dir;

    public AddWindow()
    {
        InitializeComponent();
        Dialogs.Sheet(this);
        dir = store.Settings.DefaultDir;
        DirText.Text = dir;
        Conns.Value = store.Settings.Connections;
        // sans ffmpeg, on ne propose pas les flux .m3u8
        Hint.Text = Store.Ffmpeg != null ? L10n.T("Un lien par ligne : http, https, magnet ou flux vidéo .m3u8.")
                                         : L10n.T("Un lien par ligne : http, https ou magnet.");
        Hint.Text += "\n" + L10n.T("Motifs : img[001-200].jpg, [a-z]");
        Sha.TextChanged += (_, _) => ShaPlaceholder.Visibility = Sha.Text == "" ? Visibility.Visible : Visibility.Collapsed;
        try
        {
            var clip = Clipboard.GetText().Trim();
            if (clip.StartsWith("http://") || clip.StartsWith("https://") || clip.StartsWith("magnet:")) Links.Text = clip;
        }
        catch { }
        Destinations.Fill(Dest, DestRow);
        Update();
        Loaded += (_, _) => { Links.Focus(); Links.CaretIndex = Links.Text.Length; };
    }

    /// Liens collés, motifs développés ; null = plus de Rules.BulkMax.
    System.Collections.Generic.List<string>? Expanded => Rules.ExpandLinks(Links.Text);
    string[] Urls => Expanded?.ToArray() ?? [];

    void Update()
    {
        var all = Expanded;
        var n = all?.Count ?? 0;
        Ready.Text = all == null ? L10n.T("Plus de %@ liens : réduisez le motif", Rules.BulkMax) : n == 0 ? L10n.T("Aucun lien valide") : L10n.P("%lld liens prêts", n);
        Ready.Foreground = (System.Windows.Media.Brush)FindResource(all == null ? "Danger" : n == 0 ? "Faint" : "Success");
        Go.IsEnabled = Later.IsEnabled = n > 0;
        ShaBox.Visibility = n <= 1 ? Visibility.Visible : Visibility.Collapsed;
    }

    void Links_TextChanged(object s, RoutedEventArgs e) { if (IsInitialized) Update(); }

    void Dest_Changed(object s, RoutedEventArgs e) => FolderRow.Visibility = Destinations.Selected(Dest) == null ? Visibility.Visible : Visibility.Collapsed;

    void ChangeDir_Click(object s, RoutedEventArgs e)
    {
        if (Dialogs.ChooseFolder(dir, this) is string d) { dir = d; DirText.Text = d; }
    }

    void Go_Click(object s, RoutedEventArgs e) => Start(false);
    void Later_Click(object s, RoutedEventArgs e) => Start(true);

    async void Start(bool paused)
    {
        var list = Urls; var d = dir; var n = Conns.Value; var h = Sha.Text.Trim(); var target = Destinations.Selected(Dest)?.Id.ToString();
        Close();
        // ajout en masse : une seule mise à jour de la liste à la fin
        foreach (var u in list)
            await store.Add(new AddRequest { Url = u, Dir = d, Connections = n, Sha256 = list.Length == 1 && h != "" ? h : null, Paused = paused, Storage = target }, poll: false);
        await store.Poll();
    }
}
