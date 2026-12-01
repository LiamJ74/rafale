using System;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace Rafale;

// MARK: - modèles de vue

public abstract class VM : INotifyPropertyChanged
{
    public event PropertyChangedEventHandler? PropertyChanged;
    public void Refresh() => PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(""));
}

public abstract class EntryVM : VM
{
    public abstract string Id { get; }
    public abstract string Name { get; }
    public virtual Category Cat => Categories.Of(Name);
    public string Glyph => Cat.Glyph();
    public Brush CatBrush => Theme.Brush(Cat.Token());
    public Brush CatBg => Theme.Brush(Cat.Token(), 0.14);
    public Brush CatBorder => Theme.Brush(Cat.Token(), 0.28);
}

public sealed class JobVM(Job j) : EntryVM
{
    public Job Job = j;
    public override string Id => Job.Id;
    public override string Name => Job.Name;
    public override Category Cat => Job.IsHLS ? Category.Video : base.Cat;

    static readonly Brush red = Theme.Brush("danger"), amber = Theme.Brush("warning"), faint = Theme.Brush("faint"),
        waitBar = Theme.Brush("text", 0.25), muted = Theme.Brush("muted");
    static Visibility V(bool b) => b ? Visibility.Visible : Visibility.Collapsed;

    bool Active => Job.Status == "active";
    public double Progress => Job.IsHLS ? 1 : Job.Progress;
    public double BarOpacity => Job.IsHLS && Active ? 0.6 : 1;   // ponytail: barre HLS fixe (pas d'animation indéterminée)
    public Brush BarBrush => Job.Status switch { "error" => red, "paused" => amber, "waiting" => waitBar, _ => Theme.Flow };
    public string PercentText => $"{(int)(Job.Progress * 100)} %";
    public Visibility PercentVis => V(Active && !Job.IsHLS);
    public string SpeedText => Fmt.Speed(Job.Speed);
    public Visibility SpeedVis => V(Active);
    public string BadgeText => L10n.T(Job.Held ? "En attente" : Job.Status switch { "paused" => "En pause", "waiting" => "En attente", _ => "Échec" });
    public Brush BadgeBrush => Job.Status switch { "paused" => amber, "waiting" => faint, _ => red };
    public Brush BadgeBg => Theme.Brush(Job.Status switch { "paused" => "warning", "waiting" => "faint", _ => "danger" }, 0.14);
    public Visibility BadgeVis => V(Job.Status is "paused" or "waiting" or "error");
    public Visibility PauseVis => V(Job.Status is "active" or "waiting" && !Job.IsHLS);
    public Visibility ResumeVis => V(Job.Status == "paused");
    public Visibility RetryVis => V(Job.Status == "error");
    public Brush DetailBrush => Job.Status == "error" ? red : muted;

    public string Detail
    {
        get
        {
            var j = Job;
            var size = j.Total > 0 ? L10n.T("%@ sur %@", Fmt.Bytes(j.Done), Fmt.Bytes(j.Total)) : Fmt.Bytes(j.Done);
            switch (j.Status)
            {
                case "error": return j.Error ?? L10n.T("Erreur inconnue");
                case "paused" when j.Held: return L10n.T("En attente des heures creuses");
                case "paused": return size;
                case "waiting": return L10n.T("Démarre dès qu'une place se libère");
            }
            if (j.IsHLS) return L10n.T("Flux vidéo · %@ reçus", Fmt.Bytes(j.Done));
            var p = new List<string> { size };
            if (j.IsTorrent)
            {
                if (j.Total == 0) return L10n.T("Recherche des pairs et des infos du torrent…");
                if (j.Eta is long e) p.Add(L10n.T("reste %@", Fmt.Eta(e)));
                p.Add(L10n.P("%lld pairs", j.Connections) + " · " + L10n.P("%lld sources", j.Seeders));
                if (j.Upload > 0) p.Add("↑ " + Fmt.Speed(j.Upload));
                return string.Join("  ·  ", p);
            }
            if (j.Eta is long e2) p.Add(L10n.T("reste %@", Fmt.Eta(e2)));
            p.Add(L10n.P("%lld connexions", j.Connections));
            return string.Join("  ·  ", p);
        }
    }
}

public sealed class DoneVM(Finished f) : EntryVM
{
    public Finished Item = f;
    public override string Id => Item.Id.ToString();
    public override string Name => Item.Name;
    public string Sub => $"{Fmt.Bytes(Item.Size)}  ·  {Item.Date.ToString("d MMM yyyy HH:mm", L10n.Culture)}"
        + (Item.Remote != null ? $"  ·  → {Item.Remote}" : "");
    public string ShaText => $"SHA-256  {Item.Sha256}";
    public Visibility ShaVis => Item.Sha256 != null ? Visibility.Visible : Visibility.Collapsed;
}

public sealed class UploadVM(CloudUpload u) : EntryVM
{
    public CloudUpload Upload = u;
    public override string Id => "up:" + Upload.Id;
    public override string Name => Upload.Name;
    static Visibility V(bool b) => b ? Visibility.Visible : Visibility.Collapsed;
    static readonly Brush red = Theme.Brush("danger"), green = Theme.Brush("success"), muted = Theme.Brush("muted");
    CloudStorage? Storage => Cloud.Shared.Storage(Upload.StorageId);

    public double Progress => Upload.Progress;
    public string PercentText => $"{(int)(Upload.Progress * 100)} %";
    public Visibility UploadingVis => V(Upload.State == "uploading");
    public Visibility NotUploadingVis => V(Upload.State != "uploading");
    public Visibility DoneVis => V(Upload.State == "done");
    public Visibility FailedVis => V(Upload.State == "failed");
    public Visibility BadgeVis => V(Upload.State != "uploading");
    public string BadgeText => L10n.T(Upload.State == "done" ? "Envoyé" : "Échec");
    public Brush BadgeBrush => Upload.State == "done" ? green : red;
    public Brush BadgeBg => Theme.Brush(Upload.State == "done" ? "success" : "danger", 0.14);
    public Brush DetailBrush => Upload.State == "failed" ? red : muted;
    public string Detail
    {
        get
        {
            var where = Storage is { } s ? $"{s.DisplayName} ({s.KindTitle})" : L10n.T("Stockage supprimé");
            return Upload.State switch
            {
                "uploading" => $"{where}  ·  " + L10n.T("%@ sur %@", Fmt.Bytes(Upload.Sent), Fmt.Bytes(Upload.Size)),
                "done" => $"{where}  ·  {Fmt.Bytes(Upload.Size)}  ·  {Upload.Date.ToString("d MMM yyyy HH:mm", L10n.Culture)}",
                _ => $"{where}  ·  {Upload.Error ?? L10n.T("Erreur inconnue")}",
            };
        }
    }
}

public sealed class NavVM : VM
{
    public required string Key { get; init; }
    public required string Title { get; init; }
    public required string Glyph { get; init; }
    public required Brush Brush { get; init; }
    public int? Count { get; set; }
    public bool Selected { get; set; }
    public string CountText => Count is > 0 ? $"{Count}" : "";
    public string? Tag => Selected ? "selected" : null;
    public FontWeight Weight => Selected ? FontWeights.SemiBold : FontWeights.Normal;
}

// MARK: - fenêtre principale

public partial class MainWindow : Window
{
    public static readonly RoutedUICommand AddCommand = new(), FindCommand = new();
    readonly Cloud cloud = Cloud.Shared;
    string query = "";
    readonly Store store = Store.Shared;
    string nav = "all";
    readonly ObservableCollection<EntryVM> items = [];
    readonly Dictionary<string, EntryVM> vms = [];
    readonly List<NavVM> navs;

    static readonly (string key, string title, string glyph, string color)[] statuses =
    [
        ("all", "Tout", "", "accentA"), ("downloading", "En cours", "", "info"),
        ("completed", "Terminés", "", "success"), ("paused", "En pause", "", "warning"),
        ("failed", "Échecs", "", "danger"),
    ];

    public MainWindow()
    {
        InitializeComponent();
        VersionText.Text = "Rafale " + System.Reflection.Assembly.GetExecutingAssembly().GetName().Version!.ToString(3);
        Theme.TitleBar(this, "sidebar");
        CommandBindings.Add(new CommandBinding(AddCommand, (_, _) => ShowAdd()));
        CommandBindings.Add(new CommandBinding(FindCommand, (_, _) => { Search.Focus(); Search.SelectAll(); }));
        Search.KeyDown += (_, e) => { if (e.Key == Key.Escape) { Search.Text = ""; List.Focus(); e.Handled = true; } };

        var st = statuses.Select(s => new NavVM { Key = s.key, Title = L10n.T(s.title), Glyph = s.glyph, Brush = Theme.Brush(s.color) }).ToList();
        var cats = Categories.All.Select(c => new NavVM { Key = "cat:" + c, Title = c.Title(), Glyph = c.Glyph(), Brush = Theme.Brush(c.Token()) }).ToList();
        var tools = new List<NavVM>
        {
            new() { Key = "extension", Title = L10n.T("Extension navigateur"), Glyph = "", Brush = Theme.Brush("muted") },
            new() { Key = "settings", Title = L10n.T("Réglages"), Glyph = "", Brush = Theme.Brush("muted") },
        };
        var follow = new List<NavVM>
        {
            new() { Key = "cloud", Title = L10n.T("Cloud"), Glyph = "\uE753", Brush = Theme.Brush("info") },
            new() { Key = "stats", Title = L10n.T("Statistiques"), Glyph = "\uE9D2", Brush = Theme.Brush("accentA") },
        };
        StatusNav.ItemsSource = st; CategoryNav.ItemsSource = cats; FollowNav.ItemsSource = follow; ToolsNav.ItemsSource = tools;
        navs = [.. st, .. cats, .. follow];
        List.ItemsSource = items;

        store.Changed += Refresh;
        cloud.Changed += Refresh;
        Closed += (_, _) => { store.Changed -= Refresh; cloud.Changed -= Refresh; };
        Spark.SizeChanged += (_, _) => DrawSpark();
        Activated += (_, _) => CheckClipboard();
        Refresh();
    }

    IEnumerable<EntryVM> Entries(string key)
    {
        IEnumerable<EntryVM> live = store.Jobs.Select(j => Vm(j.Id, () => new JobVM(j), v => ((JobVM)v).Job = j));
        IEnumerable<EntryVM> done = store.History.Select(f => Vm(f.Id.ToString(), () => new DoneVM(f), v => ((DoneVM)v).Item = f));
        return key switch
        {
            "cloud" => cloud.Uploads.Select(u => Vm("up:" + u.Id, () => new UploadVM(u), v => ((UploadVM)v).Upload = u)),
            "stats" => [],
            "all" => live.Concat(done),
            "downloading" => live.Where(v => ((JobVM)v).Job.Status is "active" or "waiting"),
            "paused" => live.Where(v => ((JobVM)v).Job.Status == "paused"),
            "failed" => live.Where(v => ((JobVM)v).Job.Status == "error"),
            "completed" => done,
            _ => live.Concat(done).Where(v => "cat:" + v.Cat == key),
        };
    }

    /// Recherche : nom + URL (ou clé distante), insensible à la casse et aux accents.
    bool Matches(EntryVM v)
    {
        if (query == "") return true;
        var (a, b) = v switch
        {
            JobVM j => (j.Job.Name, j.Job.Url), DoneVM d => (d.Item.Name, d.Item.Url),
            UploadVM u => (u.Upload.Name, u.Upload.Key), _ => (v.Name, ""),
        };
        const System.Globalization.CompareOptions o = System.Globalization.CompareOptions.IgnoreCase | System.Globalization.CompareOptions.IgnoreNonSpace;
        var ci = System.Globalization.CultureInfo.InvariantCulture.CompareInfo;
        return ci.IndexOf(a, query, o) >= 0 || ci.IndexOf(b, query, o) >= 0;
    }

    EntryVM Vm(string id, Func<EntryVM> make, Action<EntryVM> update)
    {
        if (vms.TryGetValue(id, out var v)) { update(v); return v; }
        return vms[id] = make();
    }

    void Refresh()
    {
        // barre latérale
        foreach (var n in navs)
        {
            n.Count = n.Key switch { "cloud" => cloud.ActiveCount > 0 ? cloud.ActiveCount : cloud.Uploads.Count, "stats" => null, _ => Entries(n.Key).Count() };
            n.Selected = n.Key == nav;
            n.Refresh();
        }

        // liste (mise à jour en place pour garder le défilement)
        var list = Entries(nav).Where(Matches).ToList();
        foreach (var v in list) v.Refresh();
        var keep = list.Select(v => v.Id).ToHashSet();
        foreach (var id in vms.Keys.Where(k => !store.Jobs.Any(j => j.Id == k) && !store.History.Any(f => f.Id.ToString() == k)
                                               && !cloud.Uploads.Any(u => "up:" + u.Id == k)).ToList()) vms.Remove(id);
        for (int i = items.Count - 1; i >= 0; i--) if (!keep.Contains(items[i].Id)) items.RemoveAt(i);
        for (int i = 0; i < list.Count; i++)
        {
            if (i < items.Count && items[i] == list[i]) continue;
            var at = items.IndexOf(list[i]);
            if (at >= 0) items.Move(at, i); else items.Insert(i, list[i]);
        }

        var navVm = navs.First(n => n.Key == nav);
        TitleText.Text = navVm.Title;
        CountText.Text = $"{list.Count}";
        ClearButton.Visibility = nav == "completed" && store.History.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        static Visibility V(bool b) => b ? Visibility.Visible : Visibility.Collapsed;
        bool stats = nav == "stats", searching = query != "";
        CountText.Parent.SetValue(VisibilityProperty, V(!stats));
        SearchBox.Visibility = V(!stats);
        Hero.Visibility = V(list.Count == 0 && nav == "all" && !searching);
        CloudEmpty.Visibility = V(list.Count == 0 && nav == "cloud" && !searching);
        CloudEmptyTitle.Text = L10n.T(cloud.Storages.Count == 0 ? "Aucun stockage configuré" : "Aucun envoi pour l'instant");
        Nothing.Visibility = V(list.Count == 0 && !stats && (searching || nav is not ("all" or "cloud")));
        NothingText.Text = L10n.T(searching ? "Aucun résultat" : "Rien ici pour l'instant");
        ListScroll.Visibility = V(list.Count > 0 && !stats);
        Stats.Visibility = V(stats);
        if (stats) Stats.Update(store.History);

        FatalBanner.Visibility = store.Fatal != null ? Visibility.Visible : Visibility.Collapsed;
        FatalText.Text = store.Fatal ?? "";

        // vitesse + barre d'état
        var s = store.Settings;
        var active = store.ActiveCount > 0;
        var dot = Theme.Brush(active ? "success" : "faint");
        SpeedDot.Fill = StatusDot.Fill = dot;
        ActiveText.Text = L10n.P("%lld actifs", store.ActiveCount);
        var speed = Fmt.Speed(store.TotalSpeed);
        var sp = speed.IndexOf(' ');
        SpeedValue.Text = sp > 0 ? speed[..sp] : speed;
        SpeedUnit.Text = sp > 0 ? speed[(sp + 1)..] : "";
        var limit = s.LimitNow;   // celle de la plage horaire en cours
        CardLimit.Text = limit > 0 ? L10n.T("Limité à %@/s", Fmt.Bytes(limit * 1024L)) : L10n.T("Sans limite");
        CardConnections.Text = L10n.P("%lld connexions", s.Connections);
        StatusText.Text = L10n.T("%lld en cours  ·  %lld en attente  ·  %@", store.ActiveCount, store.WaitingCount, speed)
            + (store.Holding && store.Jobs.Any(j => j.Held) ? "  ·  " + L10n.T("En attente des heures creuses") : "");
        StatusLimit.Text = limit > 0 ? L10n.T("limite %@/s", Fmt.Bytes(limit * 1024L)) : L10n.T("sans limite");
        DrawSpark();
    }

    /// Courbe de vitesse des 60 dernières secondes.
    void DrawSpark()
    {
        var w = Spark.ActualWidth; var h = Spark.ActualHeight;
        if (w <= 0) return;
        var samples = store.SpeedSamples;
        double max = Math.Max(samples.Max(), 1);
        var pts = samples.Select((v, i) => new Point(w * i / Math.Max(samples.Length - 1, 1), h * (1 - v / max) * 0.9 + 2)).ToList();
        var line = new StreamGeometry();
        using (var c = line.Open()) { c.BeginFigure(pts[0], false, false); c.PolyLineTo(pts.Skip(1).ToList(), true, true); }
        var fill = new StreamGeometry();
        using (var c = fill.Open())
        {
            c.BeginFigure(new Point(pts[0].X, h), true, true);
            c.PolyLineTo(pts.Append(new Point(w, h)).ToList(), false, true);
        }
        line.Freeze(); fill.Freeze();
        SparkLine.Data = line; SparkFill.Data = fill;
        Canvas.SetLeft(SparkDot, pts[^1].X - 3); Canvas.SetTop(SparkDot, pts[^1].Y - 3);
    }

    // MARK: actions

    public void ShowAdd() => new AddWindow { Owner = IsVisible ? this : null }.ShowDialog();

    void Search_TextChanged(object s, RoutedEventArgs e)
    {
        if (!IsInitialized) return;
        query = Search.Text.Trim();
        SearchHint.Visibility = Search.Text == "" ? Visibility.Visible : Visibility.Collapsed;
        SearchClear.Visibility = Search.Text == "" ? Visibility.Collapsed : Visibility.Visible;
        ListScroll.ScrollToTop();
        Refresh();
    }

    void SearchClear_Click(object s, RoutedEventArgs e) { Search.Text = ""; Search.Focus(); }

    void SendTo_Click(object s, RoutedEventArgs e) => new SendToWindow(Ctx<DoneVM>(s).Item) { Owner = this }.ShowDialog();
    void UploadLink_Click(object s, RoutedEventArgs e) { if (cloud.Link(Ctx<UploadVM>(s).Upload) is string l) Copy(l); }
    void UploadRetry_Click(object s, RoutedEventArgs e) => cloud.Retry(Ctx<UploadVM>(s).Upload);
    async void UploadDelete_Click(object s, RoutedEventArgs e) => await cloud.DeleteRemote(Ctx<UploadVM>(s).Upload);
    void UploadForget_Click(object s, RoutedEventArgs e) => cloud.Forget(Ctx<UploadVM>(s).Upload);

    void Nav_Click(object sender, RoutedEventArgs e)
    {
        var n = (NavVM)((FrameworkElement)sender).DataContext;
        switch (n.Key)
        {
            case "extension": Extension_Click(sender, e); return;
            case "settings": Settings_Click(sender, e); return;
        }
        nav = n.Key;
        ListScroll.ScrollToTop();
        Refresh();
    }

    void Add_Click(object s, RoutedEventArgs e) => ShowAdd();
    void Settings_Click(object s, RoutedEventArgs e) => new SettingsWindow { Owner = this }.ShowDialog();
    void Extension_Click(object s, RoutedEventArgs e) => new ExtensionWindow { Owner = this }.ShowDialog();
    async void RemoveAll_Click(object s, RoutedEventArgs e)
    {
        if (store.Jobs.Count > 0 && RemoveDialog.Ask(this, "", false, all: true) is string c) await store.RemoveAll(c == "delete");
    }
    async void PauseAll_Click(object s, RoutedEventArgs e) => await store.PauseAll();
    async void ResumeAll_Click(object s, RoutedEventArgs e) => await store.ResumeAll();
    void Clear_Click(object s, RoutedEventArgs e) => store.ClearHistory();

    static T Ctx<T>(object sender) => (T)((FrameworkElement)sender).DataContext;

    async void Pause_Click(object s, RoutedEventArgs e) => await store.Pause(Ctx<JobVM>(s).Job);
    async void Resume_Click(object s, RoutedEventArgs e) => await store.Resume(Ctx<JobVM>(s).Job);
    async void Retry_Click(object s, RoutedEventArgs e) => await store.Retry(Ctx<JobVM>(s).Job);
    async void RemoveJob_Click(object s, RoutedEventArgs e) => await store.Remove(Ctx<JobVM>(s).Job, false);
    async void DeleteJob_Click(object s, RoutedEventArgs e) => await store.Remove(Ctx<JobVM>(s).Job, true);

    /// Croix d'un téléchargement : confirmation (garder / supprimer le fichier partiel / annuler).
    async void CancelJob_Click(object s, RoutedEventArgs e)
    {
        var j = Ctx<JobVM>(s).Job;
        if (RemoveDialog.Ask(this, j.Name, false) is string c) await store.Remove(j, c == "delete");
    }

    /// Croix d'un téléchargement terminé : retirer de l'historique, ou aussi mettre le fichier à la Corbeille.
    void ForgetAsk_Click(object s, RoutedEventArgs e)
    {
        var f = Ctx<DoneVM>(s).Item;
        var c = RemoveDialog.Ask(this, f.Name, true);
        if (c == null) return;
        if (c == "delete") RemoveDialog.Recycle(f.Path);
        store.Forget(f);
    }

    void CopyLink_Click(object s, RoutedEventArgs e) =>
        Copy(Ctx<EntryVM>(s) switch { JobVM j => j.Job.Url, DoneVM d => d.Item.Url, _ => "" });
    void Reveal_Click(object s, RoutedEventArgs e) =>
        Reveal(Ctx<EntryVM>(s) switch { JobVM j => j.Job.Path == "" ? j.Job.Dir : j.Job.Path, DoneVM d => d.Item.Path, _ => "" });
    void Sha_Click(object s, RoutedEventArgs e) => SumDialog.Show(this, Ctx<DoneVM>(s).Item);

    /// Lien copié ailleurs : proposé à l'activation de la fenêtre (une fois par lien).
    static string lastClip = "";
    void CheckClipboard()
    {
        string clip;
        try { clip = Clipboard.GetText().Trim(); } catch { return; }
        if (clip == lastClip || clip.Contains('\n') || !Store.IsSupported(clip)) return;
        lastClip = clip;
        if (store.Jobs.Any(j => j.Url == clip) || store.History.Any(f => f.Url == clip)) return;
        ClipText.Text = clip;
        ClipBanner.Visibility = Visibility.Visible;
    }

    void ClipAdd_Click(object s, RoutedEventArgs e) { ClipBanner.Visibility = Visibility.Collapsed; ShowAdd(); }   // AddWindow reprend le presse-papiers
    void ClipClose_Click(object s, RoutedEventArgs e) => ClipBanner.Visibility = Visibility.Collapsed;
    void CopySha_Click(object s, RoutedEventArgs e) => Copy(Ctx<DoneVM>(s).Item.Sha256 ?? "");
    void Forget_Click(object s, RoutedEventArgs e) => store.Forget(Ctx<DoneVM>(s).Item);
    void Open_Click(object s, RoutedEventArgs e) => Open(Ctx<DoneVM>(s).Item.Path);
    void Done_MouseDown(object s, MouseButtonEventArgs e) { if (e.ClickCount == 2) Open(Ctx<DoneVM>(s).Item.Path); }

    public static void Copy(string text)
    {
        try { Clipboard.SetText(text); } catch { }
    }

    public static void Open(string path)
    {
        try { Process.Start(new ProcessStartInfo(path) { UseShellExecute = true }); } catch { Reveal(path); }
    }

    public static void Reveal(string path)
    {
        try
        {
            if (File.Exists(path) || Directory.Exists(path)) Process.Start("explorer.exe", $"/select,\"{path}\"");
            else Process.Start(new ProcessStartInfo(Path.GetDirectoryName(path) ?? path) { UseShellExecute = true });
        }
        catch { }
    }
}
