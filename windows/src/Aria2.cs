using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading.Tasks;

namespace Rafale;

/// aria2c.exe en sous-processus, piloté en JSON-RPC sur 127.0.0.1.
sealed class Aria2
{
    public sealed class RpcError(string m) : Exception(m);

    public readonly int Port = FreePort();
    // ponytail: le secret est visible dans la ligne de commande pour l'utilisateur local ; --conf-path si multi-utilisateur.
    readonly string secret = Guid.NewGuid().ToString("N");
    readonly HttpClient http = new() { Timeout = TimeSpan.FromSeconds(5) };
    Process? proc;

    public static string? Binary
    {
        get
        {
            var p = Path.Combine(AppContext.BaseDirectory, "aria2c.exe");
            return File.Exists(p) ? p : null;
        }
    }

    public void Launch(string dir, string session, AppSettings s)
    {
        var bin = Binary ?? throw new RpcError(L10n.T("aria2c introuvable (brew install aria2)"));
        if (!File.Exists(session)) File.WriteAllText(session, "");
        var psi = new ProcessStartInfo(bin) { UseShellExecute = false, CreateNoWindow = true };
        foreach (var a in new[] {
            "--enable-rpc", "--rpc-listen-all=false",
            $"--rpc-listen-port={Port}", $"--rpc-secret={secret}",
            $"--input-file={session}", $"--save-session={session}",
            "--save-session-interval=30",
            $"--dir={dir}", "--continue=false", "--auto-file-renaming=true",
            $"--max-concurrent-downloads={s.MaxConcurrent}",
            $"--split={s.Connections}",
            $"--max-connection-per-server={Math.Min(s.Connections, 16)}",
            "--min-split-size=1M", "--file-allocation=none", "--stream-piece-selector=inorder",
            $"--max-overall-download-limit={s.LimitArg}",
            "--max-tries=5", "--retry-wait=3",
            $"--stop-with-process={Environment.ProcessId}",
            "--quiet=true",
            // torrents : on s'arrête à la fin du téléchargement (pas de partage prolongé)
            "--seed-time=0", "--bt-save-metadata=false", "--enable-dht=true",
            // dht.dat vide au premier lancement : point d'entrée pour amorcer le DHT (magnets sans tracker)
            "--dht-entry-point=dht.transmissionbt.com:6881",
            // ponytail: trackers publics ajoutés à tous les torrents (le DHT seul d'aria2 ne trouve souvent
            // aucun pair pour un magnet sans tracker) ; à exclure des torrents privés si ça devient un besoin.
            "--bt-tracker=udp://tracker.opentrackr.org:1337/announce,udp://open.demonii.com:1337/announce,"
                + "udp://tracker.torrent.eu.org:451/announce,udp://explodie.org:6969/announce,"
                + "udp://open.stealth.si:80/announce,udp://exodus.desync.com:6969/announce",
            $"--dht-file-path={Path.Combine(Path.GetDirectoryName(session)!, "dht.dat")}",
            "--follow-torrent=true", "--bt-remove-unselected-file=true",
        }) psi.ArgumentList.Add(a);   // HTTPS : le build officiel utilise WinTLS (magasin de certificats Windows)
        proc = Process.Start(psi);
    }

    public async Task<bool> WaitReady()
    {
        for (int i = 0; i < 50; i++)
        {
            try { await Call("aria2.getVersion"); return true; } catch { }
            await Task.Delay(100);
        }
        return false;
    }

    public void Shutdown()
    {
        // saveSession + arrêt propre, borné à 2 s
        try
        {
            Task.Run(async () =>
            {
                try { await Call("aria2.saveSession"); } catch { }
                try { await Call("aria2.shutdown"); } catch { }
            }).Wait(2000);
        }
        catch { }
        try { if (proc is { HasExited: false }) proc.WaitForExit(1500); } catch { }
        try { if (proc is { HasExited: false }) proc.Kill(); } catch { }
    }

    public async Task<JsonNode?> Call(string method, params object[] parameters)
    {
        var p = new JsonArray { $"token:{secret}" };
        foreach (var x in parameters) p.Add(JsonSerializer.SerializeToNode(x));
        var body = new JsonObject { ["jsonrpc"] = "2.0", ["id"] = "r", ["method"] = method, ["params"] = p };
        using var resp = await http.PostAsync($"http://127.0.0.1:{Port}/jsonrpc",
            new StringContent(body.ToJsonString(), Encoding.UTF8, "application/json"));
        var obj = JsonNode.Parse(await resp.Content.ReadAsStringAsync()) as JsonObject;
        if (obj?["error"] is JsonObject e)
            throw new RpcError((string?)e["message"] ?? L10n.T("erreur aria2"));
        return obj?["result"];
    }

    static int FreePort()
    {
        var l = new TcpListener(IPAddress.Loopback, 0);
        l.Start();
        var port = ((IPEndPoint)l.LocalEndpoint).Port;
        l.Stop();
        return port;
    }

    public static string Version()
    {
        var bin = Binary;
        if (bin == null) return L10n.T("aria2 absent");
        try
        {
            var p = Process.Start(new ProcessStartInfo(bin, "--version")
                { UseShellExecute = false, CreateNoWindow = true, RedirectStandardOutput = true })!;
            var first = p.StandardOutput.ReadLine() ?? "aria2";
            p.WaitForExit(3000);
            return first.Replace(" version", "");
        }
        catch { return "aria2"; }
    }
}
