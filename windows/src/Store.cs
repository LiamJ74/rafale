using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Threading;

namespace Rafale;

/// Modèle de l'app : file d'aria2, historique, réglages. Toutes les méthodes tournent sur le thread UI.
sealed class Store
{
    public static readonly Store Shared = new();

    public List<Job> Jobs { get; private set; } = [];
    public List<Finished> History { get; private set; } = [];
    public AppSettings Settings { get; private set; } = new();
    public long[] SpeedSamples { get; private set; } = new long[60];
    public string? Fatal { get; private set; }
    public event Action? Changed;

    readonly Aria2 aria = new();
    bool ready;
    readonly List<AddRequest> pending = [];
    readonly Dictionary<string, List<string>> headersByGid = [];
    readonly Dictionary<string, (Process proc, Job job)> hls = [];
    DispatcherTimer? timer;

    public static readonly string Support = Init();
    static string Init()
    {
        // RAFALE_SUPPORT_DIR : dossier de données séparé (tests, captures de démo) sans toucher aux vraies données
        var d = Environment.GetEnvironmentVariable("RAFALE_SUPPORT_DIR") is { Length: > 0 } custom ? custom
            : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Rafale");
        Directory.CreateDirectory(d);
        return d;
    }
    /// Dossier tampon des téléchargements envoyés directement vers un stockage (dans le dossier de données de test s'il y en a un).
    public static readonly string BufferRoot = Environment.GetEnvironmentVariable("RAFALE_SUPPORT_DIR") is { Length: > 0 } ? Path.Combine(Support, "Tampon")
        : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Rafale", "Tampon");
    static string SettingsPath => Path.Combine(Support, "settings.json");
    static string DirectPath => Path.Combine(Support, "direct.json");
    /// gid aria2 → stockage de destination (survit au redémarrage, comme la session aria2).
    Dictionary<string, Guid> direct = [];
    static string HistoryPath => Path.Combine(Support, "history.json");
    /// Téléchargements directs par morceaux (hors aria2) : état de reprise, survit au redémarrage.
    static string ChunksPath => Path.Combine(Support, "chunked.json");
    List<ChunkJob> chunks = [];
    /// Téléchargements mis en pause par le planificateur (« heures creuses ») : repris seuls à l'entrée dans une plage.
    static string HeldPath => Path.Combine(Support, "held.json");
    HashSet<string> held = [];
    int minute = -1;
    string lastLimit = "";
    readonly Dictionary<Guid, (CancellationTokenSource cts, Task task)> chunkRuns = [];
    readonly Dictionary<Guid, long> chunkSeen = [];
    static readonly JsonSerializerOptions json = new() { PropertyNameCaseInsensitive = true, WriteIndented = true };

    // MARK: cycle de vie

    public async void Start()
    {
        try { Settings = JsonSerializer.Deserialize<AppSettings>(File.ReadAllText(SettingsPath), json) ?? new(); } catch { }
        try { History = JsonSerializer.Deserialize<List<Finished>>(File.ReadAllText(HistoryPath), json) ?? []; } catch { }
        try { direct = JsonSerializer.Deserialize<Dictionary<string, Guid>>(File.ReadAllText(DirectPath), json) ?? []; } catch { }
        try { chunks = JsonSerializer.Deserialize<List<ChunkJob>>(File.ReadAllText(ChunksPath), json) ?? []; } catch { }
        try { held = JsonSerializer.Deserialize<HashSet<string>>(File.ReadAllText(HeldPath), json) ?? []; } catch { }
        foreach (var c in chunks) c.Done = c.Resume.Offset;
        try
        {
            Directory.CreateDirectory(Settings.DefaultDir);
            aria.Launch(Settings.DefaultDir, Path.Combine(Support, "session.txt"), Settings);
        }
        catch (Exception e) { Fatal = e.Message; Changed?.Invoke(); return; }
        if (!await aria.WaitReady()) { Fatal = L10n.T("aria2 ne répond pas"); Changed?.Invoke(); return; }
        ready = true;
        var p = pending.ToList(); pending.Clear();
        foreach (var r in p) await Add(r);
        foreach (var c in chunks.Where(c => c.Status == "active").ToList()) RunChunk(c);   // reprise après redémarrage, comme la session aria2
        timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        timer.Tick += async (_, _) =>
        {
            // planificateur : changement de plage à la minute près
            if (Rules.MinuteNow() != minute) { minute = Rules.MinuteNow(); await ApplySchedule(); }
            await Poll();
            SpeedSamples = SpeedSamples.Skip(1).Append(TotalSpeed).ToArray();
            Changed?.Invoke();
        };
        timer.Start();
        lastLimit = Settings.LimitArg;   // celle passée au lancement d'aria2
        await Poll();
    }

    /// Limite de la plage en cours → aria2 ; heures creuses : les téléchargements en attente sont retenus, puis repris à l'entrée dans une plage.
    async Task ApplySchedule()
    {
        if (!ready) return;
        var s = Settings;
        if (s.LimitArg != lastLimit)
        {
            try { await aria.Call("aria2.changeGlobalOption", new Dictionary<string, string> { ["max-overall-download-limit"] = s.LimitArg }); lastLimit = s.LimitArg; } catch { }
        }
        if (!s.MayStartNow)
        {
            foreach (var j in Jobs.Where(j => j.Status == "waiting" && !j.IsHLS && !j.Id.StartsWith("ch-")))
            {
                try { await aria.Call("aria2.pause", j.Id); held.Add(j.Id); } catch { }
            }
        }
        else if (held.Count > 0)
        {
            foreach (var id in held.ToList())
            {
                if (chunks.FirstOrDefault(c => "ch-" + c.Id == id) is { } c) { if (c.Status == "paused") RunChunk(c); }
                else try { await aria.Call("aria2.unpause", id); } catch { }
            }
            held.Clear();
        }
        SaveHeld();
    }

    void SaveHeld() { try { File.WriteAllText(HeldPath, JsonSerializer.Serialize(held)); } catch { } }

    /// Heures creuses seulement et hors plage : la file attend.
    public bool Holding => !Settings.MayStartNow;

    /// Règle par site : destination (stockage + dossier, sinon dossier local) si la demande n'en impose pas. Renvoie la règle trouvée.
    public SiteRule? ApplyRule(AddRequest r)
    {
        var name = !string.IsNullOrEmpty(r.Filename) ? r.Filename
            : Uri.TryCreate(r.Url, UriKind.Absolute, out var u) ? Uri.UnescapeDataString(Path.GetFileName(u.AbsolutePath)) : r.Url;
        var rule = Rules.RuleFor(Settings.SiteRules, r.Url, name, r.Referrer);
        if (rule == null || r.Storage != null || r.Dir != null) return rule;
        if (Guid.TryParse(rule.Dest, out var id) && Cloud.Shared.Storage(id) != null) { r.Storage = rule.Dest; r.RemoteFolder = rule.Folder; }
        else r.Dir = rule.Dir;
        return rule;
    }

    public void Stop()
    {
        timer?.Stop();
        foreach (var (p, _) in hls.Values) try { p.Kill(); } catch { }
        aria.Shutdown();
    }

    // MARK: entrées externes (rafale://, magnet:, .torrent)

    public void Handle(string arg)
    {
        if (arg.StartsWith("magnet:", StringComparison.OrdinalIgnoreCase))
        {
            ConfirmWindow.Show(new AddRequest { Url = arg, Filename = MagnetName(arg), Kind = "torrent", Ask = true });
            return;
        }
        if (IsTorrentFile(arg))
        {
            // même confirmation que les autres captures (« Plus tard » / « Télécharger »)
            ConfirmWindow.Show(new AddRequest { Url = arg, Filename = Path.GetFileNameWithoutExtension(arg), Kind = "torrent", Ask = true });
            return;
        }
        var req = DecodeRafaleUrl(arg);
        if (req == null) return;
        // .torrent fabriqué par une page (host natif) : fichier local, avec la page d'origine pour les règles par site
        if (IsTorrentFile(req.Url)) { req.Kind = "torrent"; req.Ask = true; req.Filename = Path.GetFileNameWithoutExtension(req.Url); }
        if (req.Ask == true) ConfirmWindow.Show(req); else { ApplyRule(req); _ = Add(req); }
    }

    /// rafale://add?d=<base64url(JSON)>
    public static AddRequest? DecodeRafaleUrl(string url)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var u) || u.Scheme != "rafale" || u.Host != "add") return null;
        var d = u.Query.TrimStart('?').Split('&').Select(kv => kv.Split('=', 2))
            .FirstOrDefault(kv => kv[0] == "d" && kv.Length == 2)?[1];
        if (d == null) return null;
        var b64 = Uri.UnescapeDataString(d).Replace('-', '+').Replace('_', '/');
        while (b64.Length % 4 != 0) b64 += "=";
        try { return JsonSerializer.Deserialize<AddRequest>(Convert.FromBase64String(b64), json); }
        catch { return null; }
    }

    public static string EncodeRafaleUrl(byte[] jsonBytes) =>
        "rafale://add?d=" + Convert.ToBase64String(jsonBytes).Replace('+', '-').Replace('/', '_').TrimEnd('=');

    // MARK: actions

    public static bool IsSupported(string url) =>
        url.StartsWith("http://") || url.StartsWith("https://") || url.StartsWith("magnet:");

    static bool IsTorrentFile(string p) => p.EndsWith(".torrent", StringComparison.OrdinalIgnoreCase) && File.Exists(p);

    /// Renvoie l'id du job créé (null si ignoré, en attente d'aria2 ou en échec).
    public async Task<string?> Add(AddRequest r, bool poll = true)
    {
        if (!ready) { pending.Add(r); return null; }
        var url = r.Url.Trim();
        var torrentFile = IsTorrentFile(url);
        if (!torrentFile && !IsSupported(url)) return null;
        // idempotence : même URL déjà en cours → on ignore
        if (Jobs.Any(j => j.Url == url && j.Status is "active" or "waiting" or "paused")) return null;

        if (!torrentFile && (r.Kind == "hls" || url.Contains(".m3u8", StringComparison.OrdinalIgnoreCase))) return StartHLS(r, url);

        var headers = new List<string>();
        if (!string.IsNullOrEmpty(r.Cookies)) headers.Add($"Cookie: {r.Cookies}");
        if (!string.IsNullOrEmpty(r.Referrer)) headers.Add($"Referer: {r.Referrer}");
        if (!string.IsNullOrEmpty(r.UserAgent)) headers.Add($"User-Agent: {r.UserAgent}");
        var n = Math.Clamp(r.Connections ?? Settings.Connections, 1, 16);
        // « télécharger directement dans le stockage » : aria2 écrit dans un dossier tampon, l'envoi suit
        var target = Guid.TryParse(r.Storage, out var sid) ? Cloud.Shared.Storage(sid) : null;
        if (target != null && !torrentFile && !url.StartsWith("magnet:"))
        {
            // plages HTTP + taille connue + stockage compatible : morceaux de 1 Gio téléchargés, envoyés puis effacés un par un
            try
            {
                using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(20));
                var (total, ranges, name) = await Chunked.Probe(url, headers, cts.Token);
                if (ranges && total > 0 && await Cloud.Shared.Chunkable(target))
                    return StartChunked(r, url, headers, target, total, SafeName(!string.IsNullOrEmpty(r.Filename) ? r.Filename : name ?? "download"), n);
                if (total > 0) Chunked.NeedSpace(BufferRoot, total);   // copie complète : tout le fichier doit tenir dans le tampon
            }
            catch (CloudException e) { Notify(L10n.T("Ajout impossible"), e.Message); return null; }
            catch { }   // sonde impossible : aria2 essaiera (et dira pourquoi)
        }
        var opts = new Dictionary<string, object>
        {
            ["dir"] = target != null ? BufferDir(target, r.RemoteFolder) : r.Dir ?? Settings.DefaultDir,
            ["split"] = $"{n}",
            ["max-connection-per-server"] = $"{n}",
        };
        if (headers.Count > 0) opts["header"] = headers;
        if (!string.IsNullOrEmpty(r.Filename) && !url.StartsWith("magnet:") && !torrentFile) opts["out"] = SafeName(r.Filename);
        var hold = r.Paused != true && Holding;   // heures creuses : ajouté en pause, repris à l'entrée dans une plage
        if (r.Paused == true || hold) opts["pause"] = "true";
        if (r.Sha256?.Trim() is { Length: > 0 } h) opts["checksum"] = $"sha-256={h.ToLowerInvariant()}";
        string? id = null;
        try
        {
            var res = torrentFile
                ? await aria.Call("aria2.addTorrent", Convert.ToBase64String(await File.ReadAllBytesAsync(url)), Array.Empty<string>(), opts)
                : await aria.Call("aria2.addUri", new[] { url }, opts);
            if (res?.GetValue<string>() is string gid)
            {
                id = gid;
                headersByGid[gid] = headers;
                if (target != null) { direct[gid] = target.Id; SaveDirect(); }
                if (hold) { held.Add(gid); SaveHeld(); }
            }
        }
        catch (Exception e) { Notify(L10n.T(torrentFile ? "Torrent illisible" : "Ajout impossible"), e.Message); }
        if (poll) await Poll();
        return id;
    }

    string StartChunked(AddRequest r, string url, List<string> headers, CloudStorage s, long total, string name, int n)
    {
        var j = new ChunkJob { Url = url, Name = name, Headers = headers, StorageId = s.Id, Key = CloudStorage.Key(r.RemoteFolder ?? s.Folder, name),
                               Total = total, Connections = n, Status = r.Paused == true || Holding ? "paused" : "active" };
        if (r.Paused != true && Holding) { held.Add("ch-" + j.Id); SaveHeld(); }
        chunks.Add(j);
        SaveChunks();
        if (j.Status == "active") RunChunk(j);
        _ = Poll();
        return "ch-" + j.Id;
    }

    static string ChunkFile(ChunkJob j) => Path.Combine(BufferRoot, j.Id.ToString("N")[..8], SafeName(j.Name));
    ChunkJob? ChunkOf(Job j) => j.Id.StartsWith("ch-") ? chunks.FirstOrDefault(c => "ch-" + c.Id == j.Id) : null;

    async void RunChunk(ChunkJob j)
    {
        if (chunkRuns.TryGetValue(j.Id, out var prev))
        {
            if (!prev.cts.IsCancellationRequested) return;   // déjà en cours
            try { await prev.task; } catch { }                // pause puis reprise rapide : on attend la fin de l'ancien essai
        }
        if (!chunks.Contains(j)) return;
        if (Cloud.Shared.Storage(j.StorageId) is not { } s) { j.Status = "error"; j.Error = L10n.T("Stockage supprimé"); SaveChunks(); return; }
        var cts = new CancellationTokenSource();
        var ui = SynchronizationContext.Current!;
        var b = Backends.For(s);
        var task = Task.Run(() => Chunked.Run(j, b, ChunkFile(j), () => ui.Send(_ => SaveChunks(), null), cts.Token));
        chunkRuns[j.Id] = (cts, task);
        j.Status = "active"; j.Error = null;
        SaveChunks();
        try
        {
            await task;
            chunks.Remove(j);
            SaveChunks();
            History.Insert(0, new Finished { Name = j.Name, Url = j.Url, Path = ChunkFile(j), Size = j.Total, Remote = s.DisplayName });
            SaveHistory();
            Cloud.Shared.DirectDone(j.Name, s, j.Key, j.Total, j.Resume.FileId);
        }
        catch (Exception e) when (!cts.IsCancellationRequested)
        {
            j.Status = "error"; j.Error = Cloud.Describe(e);
            SaveChunks();
            Notify(L10n.T("Échec : %@", j.Name), j.Error);
        }
        catch { }   // pause ou suppression
        finally
        {
            if (chunkRuns.TryGetValue(j.Id, out var cur) && cur.cts == cts) chunkRuns.Remove(j.Id);
            await Poll();
        }
    }

    void StopChunk(ChunkJob c, string status)
    {
        c.Status = status;
        if (chunkRuns.TryGetValue(c.Id, out var run)) run.cts.Cancel();
        SaveChunks();
    }

    Job ChunkView(ChunkJob c)
    {
        var done = Interlocked.Read(ref c.Done);
        var speed = c.Status == "active" ? Math.Max(0, done - chunkSeen.GetValueOrDefault(c.Id, done)) : 0;
        chunkSeen[c.Id] = done;
        var file = ChunkFile(c);
        return new Job { Id = "ch-" + c.Id, Name = c.Name, Url = c.Url, Dir = Path.GetDirectoryName(file)!, Path = file, Total = c.Total, Done = done,
                         Speed = speed, Connections = c.Status == "active" ? c.Connections : 0, Status = c.Status, Error = c.Error };
    }

    /// Tampon : BufferRoot\<aléa>[\=<dossier distant encodé>] ; le dossier distant choisi survit ainsi au redémarrage (comme la session aria2).
    static string BufferDir(CloudStorage s, string? folder)
    {
        var d = Path.Combine(BufferRoot, Guid.NewGuid().ToString("N")[..8]);
        if (folder != null && CloudStorage.CleanFolder(folder) is var f && f != CloudStorage.CleanFolder(s.Folder))
            d = Path.Combine(d, "=" + Uri.EscapeDataString(f).Replace(".", "%2E"));   // un « . » final serait retiré par Windows
        return d;
    }

    /// Dossier distant encodé dans le chemin du tampon (null = celui du stockage).
    public static string? BufferFolder(string path)
    {
        var parts = Path.GetRelativePath(BufferRoot, path).Split('\\', '/');
        return parts.Length > 2 && parts[1].StartsWith('=') ? Uri.UnescapeDataString(parts[1][1..]) : null;
    }

    /// Les noms venant du navigateur peuvent contenir des caractères interdits sous Windows.
    public static string SafeName(string n) =>
        string.Concat(Path.GetFileName(n.Replace('/', '\\')).Select(c => Path.GetInvalidFileNameChars().Contains(c) ? '_' : c));

    public static string? MagnetName(string m)
    {
        var q = m.IndexOf('?');
        if (q < 0) return null;
        foreach (var kv in m[(q + 1)..].Split('&'))
            if (kv.StartsWith("dn=")) return Uri.UnescapeDataString(kv[3..].Replace('+', ' '));
        return null;
    }

    public async Task Pause(Job j)
    {
        if (held.Remove(j.Id)) SaveHeld();   // choix de l'utilisateur : le planificateur ne le reprendra pas
        if (ChunkOf(j) is { } c) { StopChunk(c, "paused"); await Poll(); return; }
        if (j.IsHLS) return;
        try { await aria.Call("aria2.pause", j.Id); } catch { }
        await Poll();
    }

    public async Task Resume(Job j)
    {
        if (held.Remove(j.Id)) SaveHeld();
        if (ChunkOf(j) is { } c) { RunChunk(c); await Poll(); return; }
        try { await aria.Call("aria2.unpause", j.Id); } catch { }
        await Poll();
    }

    public async Task Retry(Job j)
    {
        if (ChunkOf(j) is { } c) { RunChunk(c); await Poll(); return; }
        // aria2 ne relance pas un téléchargement en erreur : on le recrée, le fichier .aria2 permet la reprise
        var headers = headersByGid.GetValueOrDefault(j.Id) ?? [];
        try { await aria.Call("aria2.removeDownloadResult", j.Id); } catch { }
        var opts = new Dictionary<string, object> { ["dir"] = j.Dir, ["out"] = j.Name };
        if (headers.Count > 0) opts["header"] = headers;
        try
        {
            if ((await aria.Call("aria2.addUri", new[] { j.Url }, opts))?.GetValue<string>() is string gid)
            {
                headersByGid[gid] = headers;
                if (direct.Remove(j.Id, out var sid)) { direct[gid] = sid; SaveDirect(); }
            }
        }
        catch { }
        await Poll();
    }

    public async Task Remove(Job j, bool deleteFile)
    {
        if (ChunkOf(j) is { } c)
        {
            // le tampon n'est jamais gardé ; côté serveur, abandon de l'envoi à moitié (parties S3, fichier partiel)
            StopChunk(c, "paused");
            chunks.Remove(c);
            SaveChunks();
            if (chunkRuns.TryGetValue(c.Id, out var run)) try { await run.task; } catch { }
            if (Cloud.Shared.Storage(c.StorageId) is { } s) _ = Task.Run(() => Backends.For(s).Abort(c.Key, c.Resume));
            try { Directory.Delete(Path.GetDirectoryName(ChunkFile(c))!, true); } catch { }
            await Poll();
            return;
        }
        if (j.IsHLS)
        {
            if (hls.Remove(j.Id, out var h)) try { h.proc.Kill(); } catch { }
            Jobs = Jobs.Where(x => x.Id != j.Id).ToList();
            if (deleteFile) { await Task.Delay(300); _ = Task.Run(() => { try { File.Delete(j.Path); } catch { } }); }
            Changed?.Invoke();
            return;
        }
        if (j.Status is "active" or "waiting" or "paused")
        {
            try { await aria.Call("aria2.forceRemove", j.Id); } catch { }
            await Task.Delay(300);
        }
        try { await aria.Call("aria2.removeDownloadResult", j.Id); } catch { }
        if (direct.Remove(j.Id)) SaveDirect();
        if (deleteFile && j.Path != "")
        {
            // hors du thread d'interface : un disque externe qui ne répond plus ne doit pas figer l'app
            var p = j.Path;
            _ = Task.Run(() =>
            {
                try { if (Directory.Exists(p)) Directory.Delete(p, true); else File.Delete(p); } catch { }
                try { File.Delete(p + ".aria2"); } catch { }
            });
        }
        await Poll();
    }

    public async Task RemoveAll(bool deleteFile) { foreach (var j in Jobs.ToList()) await Remove(j, deleteFile); }

    public async Task PauseAll()
    {
        foreach (var c in chunks.Where(c => c.Status == "active")) StopChunk(c, "paused");
        try { await aria.Call("aria2.pauseAll"); } catch { }
        await Poll();
    }

    public async Task ResumeAll()
    {
        foreach (var c in chunks.Where(c => c.Status == "paused").ToList()) RunChunk(c);
        try { await aria.Call("aria2.unpauseAll"); } catch { }
        await Poll();
    }

    public void ClearHistory() { History = []; SaveHistory(); }
    public void Forget(Finished f) { History.RemoveAll(x => x.Id == f.Id); SaveHistory(); }


    // MARK: suivi

    static readonly string[] keys = ["gid", "status", "totalLength", "completedLength", "downloadSpeed",
        "connections", "errorMessage", "dir", "files", "bittorrent", "numSeeders",
        "uploadSpeed", "infoHash", "followedBy"];

    readonly HashSet<string> notifiedErrors = [];
    readonly HashSet<string> finishedGids = [];
    bool polling;

    public async Task Poll()
    {
        if (!ready || polling) return;
        polling = true;
        try
        {
            var all = new List<JsonNode>();
            foreach (var (m, p) in new (string, object[])[] {
                ("aria2.tellActive", [keys]), ("aria2.tellWaiting", [0, 1000, keys]), ("aria2.tellStopped", [0, 1000, keys]) })
                if (await aria.Call(m, p) is JsonArray a) all.AddRange(a.Where(x => x != null)!);
            var list = new List<Job>();
            foreach (var d in all)
            {
                var j = ToJob(d);
                if (j.Status == "complete")
                {
                    if (j.IsMetadata) { try { await aria.Call("aria2.removeDownloadResult", j.Id); } catch { } }
                    else await Finish(j);
                    continue;
                }
                if (j.Status == "removed")
                {
                    try { await aria.Call("aria2.removeDownloadResult", j.Id); } catch { }
                    continue;
                }
                if (j.Status == "error" && notifiedErrors.Add(j.Id))
                    Notify(L10n.T("Échec : %@", j.Name), j.Error ?? L10n.T("erreur"));
                list.Add(held.Contains(j.Id) && j.Status == "paused" ? j with { Held = true } : j);
            }
            list.AddRange(hls.Keys.ToList().Select(RefreshHLS));
            list.AddRange(chunks.Select(ChunkView).Select(j => held.Contains(j.Id) && j.Status == "paused" ? j with { Held = true } : j));
            Jobs = list;
        }
        catch { }
        finally { polling = false; }
        Changed?.Invoke();
    }

    static Job ToJob(JsonNode d)
    {
        var file = (d["files"] as JsonArray)?.FirstOrDefault();
        var path = ((string?)file?["path"] ?? "").Replace('/', '\\');
        var uri = (string?)(file?["uris"] as JsonArray)?.FirstOrDefault()?["uri"] ?? "";
        string name = path == "" ? (Uri.TryCreate(uri, UriKind.Absolute, out var u) ? Path.GetFileName(Uri.UnescapeDataString(u.AbsolutePath)) : uri)
                                 : Path.GetFileName(path);
        long I(string k) => long.TryParse((string?)d[k], out var v) ? v : 0;
        var bt = d["bittorrent"] as JsonObject;
        var dir = ((string?)d["dir"] ?? "").Replace('/', '\\');
        var fullPath = path;
        var link = uri;
        if (bt != null)
        {
            link = $"magnet:?xt=urn:btih:{(string?)d["infoHash"]}";
            if ((string?)bt["info"]?["name"] is string n)
            {
                name = n;
                fullPath = Path.Combine(dir, n);   // dossier ou fichier du torrent
            }
            else name = L10n.T("Récupération des infos du torrent…");
        }
        return new Job
        {
            Id = (string?)d["gid"] ?? "", Name = name, Url = link, Dir = dir, Path = fullPath,
            Total = I("totalLength"), Done = I("completedLength"), Speed = I("downloadSpeed"),
            Connections = (int)I("connections"), Status = (string?)d["status"] ?? "",
            Error = HumanError((string?)d["errorMessage"]),
            IsTorrent = bt != null, Seeders = (int)I("numSeeders"), Upload = I("uploadSpeed"),
            IsMetadata = (bt != null && path.StartsWith("[METADATA]")) || (d["followedBy"] as JsonArray)?.Count > 0,
        };
    }

    /// Traduit les erreurs HTTP courantes d'aria2 en langage clair (localisé).
    public static string? HumanError(string? m)
    {
        if (string.IsNullOrEmpty(m)) return null;
        var r = Regex.Match(m, @"status=(\d{3})");
        if (r.Success)
        {
            var code = r.Groups[1].Value;
            return code switch
            {
                "403" => L10n.T("Accès refusé (403) : lien expiré ou connexion au site requise"),
                "404" => L10n.T("Fichier introuvable sur le serveur (404)"),
                "429" => L10n.T("Le serveur refuse autant de connexions (429) : réessaie avec moins de connexions"),
                "500" or "502" or "503" or "504" => L10n.T("Le serveur a un problème (%@), réessaie plus tard", code),
                _ => L10n.T("Le serveur a répondu %@", code),
            };
        }
        // aria2 ne donne pas « status=404 » pour un 404 mais « Resource not found »
        if (m.Contains("Resource not found", StringComparison.OrdinalIgnoreCase)) return L10n.T("Fichier introuvable sur le serveur (404)");
        if (m.Contains("timeout", StringComparison.OrdinalIgnoreCase)) return L10n.T("Le serveur ne répond pas (délai dépassé)");
        if (m.Contains("No space", StringComparison.OrdinalIgnoreCase) || m.Contains("not enough space", StringComparison.OrdinalIgnoreCase))
            return L10n.T("Plus de place sur le disque");
        return m;
    }

    async Task Finish(Job j)
    {
        // Poll() peut être rappelé pendant un await : ne traiter chaque fin qu'une fois
        if (!finishedGids.Add(j.Id)) return;
        try { await aria.Call("aria2.removeDownloadResult", j.Id); } catch { }
        headersByGid.Remove(j.Id);
        if (direct.Remove(j.Id, out var sid)) SaveDirect();
        if (Cloud.Shared.Storage(sid) is { } target)
        {
            // téléchargé dans le tampon : envoi puis suppression locale (le fichier reste si l'envoi échoue, pour réessayer)
            History.Insert(0, new Finished { Name = Path.GetFileName(j.Path), Url = j.Url, Path = j.Path, Size = j.Total, Remote = target.DisplayName });
            SaveHistory();
            Cloud.Shared.Upload(j.Path, Path.GetFileName(j.Path), target, deleteLocal: true, folder: BufferFolder(j.Path));
            return;
        }
        var path = Organize(j.Path);
        var f = new Finished { Name = Path.GetFileName(path), Url = j.Url, Path = path, Size = j.Total };
        History.Insert(0, f);
        SaveHistory();
        Notify(L10n.T("Téléchargement terminé"), Path.GetFileName(path));
        PostProcess(f, j.IsTorrent);
    }

    /// Après un téléchargement local : SHA-256, extraction, puis envoi automatique vers les stockages. Hors du thread UI.
    async void PostProcess(Finished f, bool torrent)
    {
        var s = Settings;
        if (s.HashOnDone && !torrent && File.Exists(f.Path))
        {
            var h = await Task.Run(() => { try { return Rules.Digest(f.Path); } catch { return null; } });
            if (h != null) { f.Sha256 = h; SaveHistory(); }
        }
        if (s.AutoExtract && File.Exists(f.Path) && Extract.IsArchive(f.Name))
        {
            if (Extract.Multipart(f.Path)) Notify(L10n.T("Extraction impossible : %@", f.Name), L10n.T("Archive en plusieurs parties : non extraite"));
            else
            {
                var (out_, err) = await Task.Run<(string?, string?)>(() => { try { return (Extract.Run(f.Path), null); } catch (Exception e) { return (null, e.Message); } });
                if (out_ != null)
                {
                    // la ligne de l'historique pointe ensuite vers le dossier extrait
                    if (s.ExtractDelete) try { File.Delete(f.Path); f.Path = out_; f.Name = Path.GetFileName(out_); } catch { }
                    SaveHistory();
                    Notify(L10n.T("Archive extraite : %@", Path.GetFileName(out_)), out_);
                }
                else Notify(L10n.T("Extraction impossible : %@", f.Name), err ?? "");
            }
        }
        Cloud.Shared.DownloadFinished(f);
    }

    // MARK: HLS via ffmpeg (facultatif sous Windows)

    public static string? Ffmpeg
    {
        get
        {
            var local = Path.Combine(AppContext.BaseDirectory, "ffmpeg.exe");
            if (File.Exists(local)) return local;
            foreach (var d in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(';'))
                try { var p = Path.Combine(d.Trim(), "ffmpeg.exe"); if (File.Exists(p)) return p; } catch { }
            return null;
        }
    }

    string? StartHLS(AddRequest r, string url)
    {
        if (Ffmpeg is not string ffmpeg) { Notify(L10n.T("ffmpeg introuvable"), L10n.T("Place ffmpeg.exe à côté de Rafale.exe ou dans le PATH.")); return null; }
        var dir = r.Dir ?? Settings.DefaultDir;
        var b = string.IsNullOrEmpty(r.Filename) ? $"video-{DateTimeOffset.Now.ToUnixTimeSeconds()}" : Path.GetFileNameWithoutExtension(SafeName(r.Filename));
        var outPath = UniquePath(Path.Combine(dir, b + ".mp4"));
        var headers = "";
        if (!string.IsNullOrEmpty(r.Cookies)) headers += $"Cookie: {r.Cookies}\r\n";
        if (!string.IsNullOrEmpty(r.Referrer)) headers += $"Referer: {r.Referrer}\r\n";
        var psi = new ProcessStartInfo(ffmpeg) { UseShellExecute = false, CreateNoWindow = true, RedirectStandardError = true };
        foreach (var a in new[] { "-nostdin", "-loglevel", "error", "-y" }) psi.ArgumentList.Add(a);
        if (!string.IsNullOrEmpty(r.UserAgent)) { psi.ArgumentList.Add("-user_agent"); psi.ArgumentList.Add(r.UserAgent); }
        if (headers != "") { psi.ArgumentList.Add("-headers"); psi.ArgumentList.Add(headers); }
        foreach (var a in new[] { "-i", url, "-c", "copy", "-bsf:a", "aac_adtstoasc", outPath }) psi.ArgumentList.Add(a);
        var id = "hls-" + Guid.NewGuid();
        var job = new Job { Id = id, Name = Path.GetFileName(outPath), Url = url, Dir = dir, Path = outPath, Status = "active", IsHLS = true };
        try
        {
            var p = Process.Start(psi)!;
            hls[id] = (p, job);
            var err = p.StandardError.ReadToEndAsync();
            p.EnableRaisingEvents = true;
            p.Exited += async (_, _) =>
            {
                var msg = await err;
                System.Windows.Application.Current.Dispatcher.Invoke(() => HlsEnded(id, p.ExitCode, msg));
            };
        }
        catch (Exception e) { Notify("ffmpeg", e.Message); return null; }
        _ = Poll();
        return id;
    }

    Job RefreshHLS(string id)
    {
        var j = hls[id].job;
        long size = 0;
        try { size = new FileInfo(j.Path).Length; } catch { }
        j = j with { Speed = Math.Max(0, size - j.Done), Done = size };
        hls[id] = (hls[id].proc, j);
        return j;
    }

    void HlsEnded(string id, int code, string err)
    {
        if (!hls.Remove(id, out var h)) return;   // absent = annulé par l'utilisateur
        var j = h.job;
        if (code == 0)
        {
            var path = Organize(j.Path);
            var f = new Finished { Name = Path.GetFileName(path), Url = j.Url, Path = path, Size = j.Done };
            History.Insert(0, f);
            SaveHistory();
            Notify(L10n.T("Vidéo terminée"), Path.GetFileName(path));
            PostProcess(f, false);
        }
        else Notify(L10n.T("Échec vidéo : %@", j.Name), err.Length > 200 ? err[^200..] : err);
        Jobs = Jobs.Where(x => x.Id != id).ToList();
        Changed?.Invoke();
    }

    // MARK: rangement

    /// Déplace un fichier terminé dans son sous-dossier par type ; renvoie le chemin final.
    public string Organize(string path)
    {
        if (!Settings.Organize || path == "") return path;
        var cat = Categories.Of(path);
        if (cat == Category.Other) return path;
        var dir = Path.Combine(Path.GetDirectoryName(path)!, cat.Title());
        try
        {
            Directory.CreateDirectory(dir);
            var dest = UniquePath(Path.Combine(dir, Path.GetFileName(path)));
            if (Directory.Exists(path)) Directory.Move(path, dest); else File.Move(path, dest);
            return dest;
        }
        catch { return path; }
    }

    static string UniquePath(string p)
    {
        if (!File.Exists(p) && !Directory.Exists(p)) return p;
        var b = Path.Combine(Path.GetDirectoryName(p)!, Path.GetFileNameWithoutExtension(p));
        var ext = Path.GetExtension(p);
        for (int i = 1; ; i++)
        {
            var c = $"{b} ({i}){ext}";
            if (!File.Exists(c) && !Directory.Exists(c)) return c;
        }
    }

    // MARK: persistance / réglages / notifs

    void SaveChunks() { try { File.WriteAllText(ChunksPath, JsonSerializer.Serialize(chunks, json)); } catch { } }
    void SaveDirect() { try { File.WriteAllText(DirectPath, JsonSerializer.Serialize(direct)); } catch { } }

    public void SaveHistory()
    {
        if (History.Count > 500) History = History.Take(500).ToList();
        try { File.WriteAllText(HistoryPath, JsonSerializer.Serialize(History, json)); } catch { }
        Changed?.Invoke();
    }

    public async void UpdateSettings(Action<AppSettings> change)
    {
        var s = Settings.Clone();
        change(s);
        Settings = s;
        try { File.WriteAllText(SettingsPath, JsonSerializer.Serialize(Settings, json)); } catch { }
        Changed?.Invoke();
        if (!ready) return;
        try
        {
            await aria.Call("aria2.changeGlobalOption", new Dictionary<string, string>
            {
                ["max-concurrent-downloads"] = $"{s.MaxConcurrent}",
                ["max-overall-download-limit"] = s.LimitArg,
                ["dir"] = s.DefaultDir,
            });
            lastLimit = s.LimitArg;
        }
        catch { }
        await ApplySchedule();
    }

    public void Notify(string title, string body) => Program.Notify(title, body);

    public long TotalSpeed => Jobs.Sum(j => j.Speed);
    public int ActiveCount => Jobs.Count(j => j.Status == "active");
    public int WaitingCount => Jobs.Count(j => j.Status == "waiting");
}
