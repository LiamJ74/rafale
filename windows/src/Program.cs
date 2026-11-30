using System;
using System.Diagnostics;
using System.IO;
using System.IO.Pipes;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using WF = System.Windows.Forms;

namespace Rafale;

static class Program
{
    public const string AppId = "com.LiamJ74.rafale";
    /// RAFALE_SUPPORT_DIR (tests, démos) : instance à part, sans toucher aux associations de fichiers ni à l'instance normale.
    static readonly bool isolated = Environment.GetEnvironmentVariable("RAFALE_SUPPORT_DIR") is { Length: > 0 };
    static readonly string pipeName = $"{AppId}.{Environment.UserName}" + (isolated ? ".test" : "");
    static Mutex? mutex;
    static WF.NotifyIcon? tray;
    public static App? AppInstance;

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    static extern int SetCurrentProcessExplicitAppUserModelID(string id);

    [DllImport("user32.dll")]
    static extern bool AllowSetForegroundWindow(int pid);

    [STAThread]
    static int Main(string[] args)
    {
        // Native messaging : Chrome / Brave / Edge lancent l'exe avec l'origine de l'extension en argument.
        if (args.Length > 0 && args[0].StartsWith("chrome-extension://", StringComparison.OrdinalIgnoreCase))
            return NativeHost.Run();

        // vérifications en ligne de commande (tests) : rien d'interactif, résultat sur stdout
        if (args.Length > 0 && args[0] is "--selftest" or "--cloud-test" or "--cloud-check" or "--cloud-delete" or "--cloud-dirs" or "--cloud-direct")
            return CloudCheck.Run(args).GetAwaiter().GetResult();

        SetCurrentProcessExplicitAppUserModelID(AppId);

        // Instance unique : la seconde transmet ses arguments à la première puis s'arrête.
        mutex = new Mutex(true, $@"Local\{AppId}" + (isolated ? ".test" : ""), out bool first);
        if (!first)
            return Forward(args.Length > 0 ? args : [""]) ? 0 : 1;
        if (args.Contains("--quit")) return 0;   // rien à quitter

        if (!isolated) Integration.Register();

        var app = new App();
        AppInstance = app;
        app.Startup += (_, _) =>
        {
            SetupTray();
            Store.Shared.Start();                 // lit les réglages (partie synchrone)
            Theme.Apply(Store.Shared.Settings.Theme);
            StartPipeServer();
            var openUrls = args.Where(a => a != "--background").ToArray();
            if (!args.Contains("--background") && openUrls.Length == 0) app.ShowMain();
            foreach (var a in openUrls) Store.Shared.Handle(a);
        };
        app.Exit += (_, _) =>
        {
            Store.Shared.Stop();
            if (tray != null) { tray.Visible = false; tray.Dispose(); }
        };
        return app.Run();
    }

    /// Envoie des arguments à l'instance déjà lancée (une ligne par argument ; ligne vide = « montre-toi »).
    public static bool Forward(string[] lines)
    {
        AllowSetForegroundWindow(-1);   // ASFW_ANY : l'instance principale a le droit de passer devant
        try
        {
            using var c = new NamedPipeClientStream(".", pipeName, PipeDirection.Out);
            c.Connect(3000);
            var data = Encoding.UTF8.GetBytes(string.Join("\n", lines) + "\n");
            c.Write(data);
            c.Flush();
            return true;
        }
        catch { return false; }
    }

    static void StartPipeServer()
    {
        var t = new Thread(() =>
        {
            while (true)
            {
                try
                {
                    using var s = new NamedPipeServerStream(pipeName, PipeDirection.In, 1);
                    s.WaitForConnection();
                    using var r = new StreamReader(s, Encoding.UTF8);
                    var lines = r.ReadToEnd().Split('\n', StringSplitOptions.None).Select(l => l.Trim('\r')).ToList();
                    if (lines.Count > 0 && lines[^1] == "") lines.RemoveAt(lines.Count - 1);
                    Application.Current.Dispatcher.BeginInvoke(() =>
                    {
                        foreach (var l in lines)
                            if (l == "") AppInstance!.ShowMain();
                            else if (l == "--quit") Application.Current.Shutdown();   // utilisé par install.ps1 (mise à jour)
                            else Store.Shared.Handle(l);
                    });
                }
                catch { Thread.Sleep(200); }
            }
        }) { IsBackground = true, Name = "pipe" };
        t.Start();
    }

    // MARK: icône de notification + notifications

    static void SetupTray()
    {
        tray = new WF.NotifyIcon
        {
            Icon = System.Drawing.Icon.ExtractAssociatedIcon(Environment.ProcessPath!),
            Text = "Rafale",
            Visible = true,
        };
        var menu = new WF.ContextMenuStrip();
        menu.Items.Add(L10n.T("Ouvrir Rafale"), null, (_, _) => AppInstance!.ShowMain());
        menu.Items.Add(L10n.T("Ajouter des liens…"), null, (_, _) => { AppInstance!.ShowMain(); AppInstance.Main?.ShowAdd(); });
        menu.Items.Add(new WF.ToolStripSeparator());
        menu.Items.Add(L10n.T("Quitter"), null, (_, _) => Application.Current.Shutdown());
        tray.ContextMenuStrip = menu;
        tray.MouseClick += (_, e) => { if (e.Button == WF.MouseButtons.Left) AppInstance!.ShowMain(); };
        tray.BalloonTipClicked += (_, _) => AppInstance!.ShowMain();
    }

    /// Notification Windows (bulle de l'icône = toast sous Windows 10/11).
    public static void Notify(string title, string body) =>
        tray?.ShowBalloonTip(5000, title, string.IsNullOrEmpty(body) ? " " : body, WF.ToolTipIcon.None);
}

/// Host native messaging : 4 octets de longueur (little-endian) + JSON sur stdin, même format en réponse.
static class NativeHost
{
    public static int Run()
    {
        var stdin = Console.OpenStandardInput();
        var stdout = Console.OpenStandardOutput();
        var msg = Read(stdin);
        if (msg == null) return 1;
        JsonNode? obj;
        try { obj = JsonNode.Parse(msg); } catch { return 1; }
        if ((string?)obj?["action"] == "ping") { Send(stdout, """{"ok":true}"""); return 0; }

        var url = Store.EncodeRafaleUrl(msg);
        // .torrent transmis par son contenu (page qui le fabrique, ex. tracker) : écrit dans un dossier
        // temporaire puis ouvert comme un fichier .torrent double-cliqué.
        if (obj?["torrentBase64"] is JsonValue tb && tb.TryGetValue<string>(out var b64))
        {
            try
            {
                var dir = Path.Combine(Path.GetTempPath(), "Rafale", "incoming");
                Directory.CreateDirectory(dir);
                var name = Store.SafeName((string?)obj["filename"] is { Length: > 0 } f ? f : "fichier.torrent");
                if (!name.EndsWith(".torrent", StringComparison.OrdinalIgnoreCase)) name += ".torrent";
                var path = Path.Combine(dir, name);
                File.WriteAllBytes(path, Convert.FromBase64String(b64));
                // transmis comme une capture (page d'origine gardée pour les règles par site)
                url = Store.EncodeRafaleUrl(Encoding.UTF8.GetBytes(new JsonObject { ["url"] = path, ["referrer"] = (string?)obj["referrer"] }.ToJsonString()));
            }
            catch { Send(stdout, """{"ok":false}"""); return 0; }
        }
        // Instance déjà lancée : on lui passe le lien ; sinon on la démarre en arrière-plan avec ce lien.
        bool ok = Program.Forward([url]);
        if (!ok)
        {
            try
            {
                Process.Start(new ProcessStartInfo(Environment.ProcessPath!) { UseShellExecute = false, ArgumentList = { "--background", url } });
                ok = true;
            }
            catch { }
        }
        Send(stdout, ok ? """{"ok":true}""" : """{"ok":false}""");
        return 0;
    }

    public static byte[]? Read(Stream s)
    {
        var len = ReadExactly(s, 4);
        if (len == null) return null;
        var n = BitConverter.ToUInt32(len);
        if (n == 0 || n >= 4_000_000) return null;
        return ReadExactly(s, (int)n);
    }

    static byte[]? ReadExactly(Stream s, int n)
    {
        var buf = new byte[n];
        int got = 0;
        while (got < n)
        {
            int r = s.Read(buf, got, n - got);
            if (r <= 0) return null;
            got += r;
        }
        return buf;
    }

    static void Send(Stream s, string json)
    {
        var d = Encoding.UTF8.GetBytes(json);
        s.Write(BitConverter.GetBytes((uint)d.Length));
        s.Write(d);
        s.Flush();
    }
}

/// `Rafale.exe --cloud-check <stockage.json> <fichier>` envoie le fichier et affiche le lien ;
/// `--cloud-delete <stockage.json> <clé>` le supprime ; `--cloud-test <stockage.json>` = bouton « Tester la connexion » ;
/// `--cloud-dirs <stockage.json> [dossier]` liste les sous-dossiers ; `--cloud-direct <stockage.json> <url> [taille de morceau]`
/// fait un téléchargement direct par morceaux (tampon dans %TEMP%) ; `--selftest` vérifie SigV4. Secret lu dans RAFALE_SECRET (jamais en argument).
static class CloudCheck
{
    public static async Task<int> Run(string[] args)
    {
        var o = Console.Out;
        try
        {
            if (args[0] == "--selftest") return SigV4.SelfTest(o.WriteLine) ? 0 : 1;
            var s = System.Text.Json.JsonSerializer.Deserialize<CloudStorage>(File.ReadAllText(args[1]),
                new System.Text.Json.JsonSerializerOptions { PropertyNameCaseInsensitive = true, Converters = { new System.Text.Json.Serialization.JsonStringEnumConverter() } })!;
            var secret = Environment.GetEnvironmentVariable("RAFALE_SECRET") ?? "";
            var b = Backends.For(s, secret);
            switch (args[0])
            {
                case "--cloud-test":
                    var err = await Cloud.Test(s, secret);
                    o.WriteLine(err ?? "OK : écriture et suppression");
                    return err == null ? 0 : 1;
                case "--cloud-dirs":
                    o.WriteLine("dossiers : " + string.Join(" | ", await Cloud.Dirs(s, args.Length > 2 ? args[2] : s.Folder, secret)));
                    return 0;
                case "--cloud-direct":
                    var (total, ranges, name) = await Chunked.Probe(args[2], [], CancellationToken.None);
                    o.WriteLine($"sonde : {total} octets, plages {ranges}, nom {name}, morceaux {Cloud.ChunkLabel(s) ?? "non"}");
                    var job = new ChunkJob { Url = args[2], Name = name ?? "download", Key = s.Key(name ?? "download"), Total = total };
                    var buf = Path.Combine(Path.GetTempPath(), "rafale-direct-" + job.Id.ToString("N")[..8], job.Name);
                    var t0 = Stopwatch.StartNew();
                    await Chunked.Run(job, b, buf, () => o.WriteLine($"morceau confirmé : {job.Resume.Offset}/{total}, tampon {(File.Exists(buf) ? new FileInfo(buf).Length : 0)} octets"),
                        CancellationToken.None, args.Length > 3 ? long.Parse(args[3]) : Chunked.Size);
                    o.WriteLine($"envoyé : {job.Key} ({t0.Elapsed.TotalSeconds:0.0} s), tampon restant : {Directory.Exists(Path.GetDirectoryName(buf))}");
                    return 0;
                case "--cloud-delete":
                    await b.Delete(args[2]);
                    o.WriteLine("supprimé : " + args[2]);
                    return 0;
                default:
                    var size = new FileInfo(args[2]).Length;
                    var key = s.Key(Path.GetFileName(args[2]));
                    o.WriteLine(s.Kind == StorageKind.S3 && size > Cloud.MultipartThreshold ? "mode : multipart" : $"mode : {s.KindTitle}");
                    var t = Stopwatch.StartNew();
                    long last = 0;
                    await b.Upload(args[2], size, key, n => last = n, CancellationToken.None);
                    o.WriteLine($"envoyé : {key} ({size} octets, progression vue {last}, {t.Elapsed.TotalSeconds:0.0} s)");
                    o.WriteLine("lien : " + b.Link(key));
                    return 0;
            }
        }
        catch (Exception e) { o.WriteLine("ÉCHEC : " + e.Message); return 1; }
        finally { o.Flush(); }
    }
}
