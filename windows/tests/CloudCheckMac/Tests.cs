// Tests des stockages et du téléchargement direct par morceaux : `dotnet run -- --tests`.
// Toujours : chemins, faux serveur kDrive, faux WebDAV (PATCH / Content-Range / Nextcloud), serveur HTTP à plages.
// Serveurs locaux réels si les variables sont définies (sinon ignorés) :
//   RAFALE_T_S3="http://hôte:port|bucket|clé|secret"  RAFALE_T_DAV="url|utilisateur|mot de passe"
//   RAFALE_T_FTP="hôte|port|utilisateur|mot de passe|dossier local servi"  RAFALE_T_SFTP="hôte|port|utilisateur|clé privée|dossier local servi"
using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;
using Rafale;

static class Tests
{
    static int failed;
    static void Ok(bool c, string what) { Console.WriteLine((c ? "  ok   " : "  ÉCHEC ") + what); if (!c) failed++; }
    static async Task Case(string name, Func<Task> t)
    {
        Console.WriteLine(name);
        try { await t(); } catch (Exception e) { Ok(false, "exception : " + e.GetType().Name + " " + e.Message); }
    }
    static int FreePort() { var l = new TcpListener(IPAddress.Loopback, 0); l.Start(); var p = ((IPEndPoint)l.LocalEndpoint).Port; l.Stop(); return p; }
    static byte[] Bytes(int n) { var b = new byte[n]; new Random(n).NextBytes(b); return b; }
    static string Tmp(byte[] b) { var p = Path.GetTempFileName(); File.WriteAllBytes(p, b); return p; }

    /// Mini serveur HTTP : un gestionnaire par requête.
    static (string url, HttpListener l) Serve(Func<HttpListenerContext, Task> h)
    {
        var url = $"http://127.0.0.1:{FreePort()}/";
        var l = new HttpListener(); l.Prefixes.Add(url); l.Start();
        _ = Task.Run(async () =>
        {
            while (l.IsListening)
            {
                HttpListenerContext c;
                try { c = await l.GetContextAsync(); } catch { break; }
                _ = Task.Run(async () =>
                {
                    try { await h(c); } catch (Exception e) { Console.WriteLine("  [serveur] " + e.Message); c.Response.StatusCode = 500; }
                    try { c.Response.Close(); } catch { }
                });
            }
        });
        return (url, l);
    }

    static async Task<byte[]> Body(HttpListenerContext c) { using var m = new MemoryStream(); await c.Request.InputStream.CopyToAsync(m); return m.ToArray(); }
    static async Task Reply(HttpListenerContext c, int code, string text, string type = "application/json")
    {
        c.Response.StatusCode = code; c.Response.ContentType = type;
        var b = Encoding.UTF8.GetBytes(text);
        c.Response.ContentLength64 = b.Length;
        await c.Response.OutputStream.WriteAsync(b);
    }

    /// Fichier servi avec plages (206) ; compte les requêtes.
    static (string url, HttpListener l) RangeServer(byte[] data, Func<int>? onRequest = null) => Serve(async c =>
    {
        onRequest?.Invoke();
        var range = c.Request.Headers["Range"];
        var m = range == null ? null : System.Text.RegularExpressions.Regex.Match(range, @"bytes=(\d+)-(\d*)");
        long a = 0, e = data.Length - 1;
        if (m != null) { a = long.Parse(m.Groups[1].Value); if (m.Groups[2].Value != "") e = Math.Min(e, long.Parse(m.Groups[2].Value)); }
        c.Response.StatusCode = m != null ? 206 : 200;
        if (m != null) c.Response.Headers["Content-Range"] = $"bytes {a}-{e}/{data.Length}";
        c.Response.Headers["Content-Disposition"] = "attachment; filename=\"fichier test.bin\"";
        c.Response.ContentLength64 = e - a + 1;
        await c.Response.OutputStream.WriteAsync(data.AsMemory((int)a, (int)(e - a + 1)));
    });

    // MARK: faux kDrive (même comportement que KDriveTest.kt côté Android)

    sealed class FakeKDrive
    {
        public readonly Dictionary<string, byte[]> Files = [];
        public readonly HashSet<string> DirsSet = [""];
        readonly Dictionary<string, long> ids = new() { [""] = 1 };
        readonly Dictionary<string, (string dir, string name, long total, int count, SortedDictionary<int, byte[]> chunks)> sessions = [];
        public readonly List<int> ChunkNumbers = [];
        public string Api = "";
        public HttpListener L = null!;
        long Id(string p) { lock (ids) { if (!ids.TryGetValue(p, out var v)) ids[p] = v = ids.Count + 1; return v; } }
        string PathOf(long id) { lock (ids) return ids.First(kv => kv.Value == id).Key; }
        void MkDirs(string p) { var c = ""; foreach (var n in p.Split('/', StringSplitOptions.RemoveEmptyEntries)) { c = c == "" ? n : c + "/" + n; DirsSet.Add(c); Id(c); } }
        long Put(string dir, string name, byte[] b) { MkDirs(dir); var p = dir == "" ? name : dir + "/" + name; Files[p] = b; return Id(p); }
        public long IdOfPath(string p) { lock (ids) return ids[p]; }
        static string Ok(JsonNode? d) => new JsonObject { ["result"] = "success", ["data"] = d }.ToJsonString();

        public FakeKDrive() { (Api, L) = Serve(Handle); Api = Api.TrimEnd('/'); }

        async Task Handle(HttpListenerContext c)
        {
            var q = c.Request.QueryString;
            var path = c.Request.Url!.AbsolutePath;
            var seg = path.Split('/');
            var body = await Body(c);
            const string err = """{"result":"error","error":{"code":"%"}}""";
            lock (this)
            {
                string? text = null; int code = 200;
                if (c.Request.Headers["Authorization"] != "Bearer tok") { code = 401; text = err.Replace("%", "not_authorized"); }
                else if (path.EndsWith("/upload/session/start"))
                {
                    var o = JsonNode.Parse(body)!;
                    var t = "t" + sessions.Count;
                    sessions[t] = ((string?)o["directory_path"] ?? "", (string)o["file_name"]!, (long)o["total_size"]!, (int)o["total_chunks"]!, new());
                    text = Ok(new JsonObject { ["token"] = t, ["upload_url"] = Api });
                }
                else if (path.EndsWith("/chunk"))
                {
                    if (!sessions.TryGetValue(seg[6], out var s)) { code = 404; text = err.Replace("%", "upload_session_not_found"); }
                    else
                    {
                        var n = int.Parse(q["chunk_number"]!);
                        if (int.Parse(q["chunk_size"]!) != body.Length) throw new Exception("chunk_size ≠ corps");
                        ChunkNumbers.Add(n); s.chunks[n] = body; text = Ok(new JsonObject());
                    }
                }
                else if (path.EndsWith("/finish"))
                {
                    var s = sessions[seg[6]]; sessions.Remove(seg[6]);
                    var all = s.chunks.Values.SelectMany(x => x).ToArray();
                    if (!s.chunks.Keys.SequenceEqual(Enumerable.Range(1, s.count)) || all.Length != s.total) { code = 400; text = err.Replace("%", "bad_chunks"); }
                    else text = Ok(new JsonObject { ["file"] = new JsonObject { ["id"] = Put(s.dir, s.name, all) } });
                }
                else if (path.StartsWith("/2/drive/42/upload/session/") && c.Request.HttpMethod == "DELETE") { sessions.Remove(seg[^1]); text = Ok(true); }
                else if (path == "/3/drive/42/upload")
                {
                    if (int.Parse(q["total_size"]!) != body.Length) throw new Exception("total_size ≠ corps");
                    text = Ok(new JsonObject { ["id"] = Put(q["directory_path"] ?? "", q["file_name"]!, body) });
                }
                else if (path.EndsWith("/name"))
                {
                    var parent = PathOf(long.Parse(seg[5]));
                    var p = parent == "" ? q["name"]! : parent + "/" + q["name"];
                    if (Files.ContainsKey(p) || DirsSet.Contains(p)) text = Ok(new JsonObject { ["id"] = Id(p) });
                    else { code = 404; text = err.Replace("%", "object_not_found"); }
                }
                else if (path.EndsWith("/files") && c.Request.HttpMethod == "GET")
                {
                    var parent = PathOf(long.Parse(seg[5]));
                    bool Child(string p) => p != "" && (p.Contains('/') ? p[..p.LastIndexOf('/')] : "") == parent;
                    var kids = new JsonArray();
                    foreach (var d in DirsSet.Where(Child)) kids.Add(new JsonObject { ["name"] = d[(d.LastIndexOf('/') + 1)..], ["type"] = "dir" });
                    foreach (var f in Files.Keys.Where(Child)) kids.Add(new JsonObject { ["name"] = f[(f.LastIndexOf('/') + 1)..], ["type"] = "file" });
                    text = Ok(kids);
                }
                else if (c.Request.HttpMethod == "DELETE") { Files.Remove(PathOf(long.Parse(seg[^1]))); text = Ok(true); }
                else { code = 400; text = err.Replace("%", "bad"); }
                _ = code; c.Response.StatusCode = code;
                var b = Encoding.UTF8.GetBytes(text!);
                c.Response.ContentType = "application/json"; c.Response.ContentLength64 = b.Length;
                c.Response.OutputStream.Write(b);
            }
        }
    }

    // MARK: faux WebDAV (Apache Content-Range, SabreDAV PATCH ou Nextcloud v2) pour vérifier détection et envoi par morceaux

    sealed class FakeDav
    {
        public readonly ConcurrentDictionary<string, byte[]> Files = new();
        public string Url = "", Mode;
        public HttpListener L = null!;
        public FakeDav(string mode) { Mode = mode; var (u, l) = Serve(Handle); L = l; Url = mode == "nextcloud" ? u + "remote.php/dav/files/moi" : u.TrimEnd('/'); }

        static byte[] Write(byte[] old, long at, byte[] b) { var n = new byte[Math.Max(old.Length, at + b.Length)]; old.CopyTo(n, 0); b.CopyTo(n, at); return n; }

        async Task Handle(HttpListenerContext c)
        {
            var p = Uri.UnescapeDataString(c.Request.Url!.AbsolutePath).TrimEnd('/');
            var body = await Body(c);
            var cr = c.Request.Headers["Content-Range"];
            switch (c.Request.HttpMethod)
            {
                case "MKCOL": Files.TryAdd(p + "/", []); c.Response.StatusCode = 201; break;
                case "PUT" when cr != null:
                    if (Mode != "range") { Files[p] = body; c.Response.StatusCode = 201; break; }   // serveur qui ignore Content-Range
                    var at = long.Parse(System.Text.RegularExpressions.Regex.Match(cr, @"bytes (\d+)-").Groups[1].Value);
                    Files[p] = Write(Files.GetValueOrDefault(p, []), at, body); c.Response.StatusCode = 204; break;
                case "PUT": Files[p] = body; c.Response.StatusCode = 201; break;
                case "PATCH":
                    if (Mode != "patch") { c.Response.StatusCode = 405; break; }
                    var from = long.Parse(System.Text.RegularExpressions.Regex.Match(c.Request.Headers["X-Update-Range"]!, @"bytes=(\d+)-").Groups[1].Value);
                    Files[p] = Write(Files.GetValueOrDefault(p, []), from, body); c.Response.StatusCode = 204; break;
                case "MOVE" when p.EndsWith("/.file"):
                    var dir = p[..^"/.file".Length];
                    var parts = Files.Keys.Where(k => k.StartsWith(dir + "/") && k != dir + "/").Order().Select(k => Files[k]).SelectMany(x => x).ToArray();
                    if (long.Parse(c.Request.Headers["OC-Total-Length"]!) != parts.Length) { c.Response.StatusCode = 400; break; }
                    Files[Uri.UnescapeDataString(new Uri(c.Request.Headers["Destination"]!).AbsolutePath)] = parts;
                    foreach (var k in Files.Keys.Where(k => k.StartsWith(dir + "/") || k == dir + "/")) Files.TryRemove(k, out _);
                    c.Response.StatusCode = 201; break;
                case "GET" when Files.TryGetValue(p, out var f): c.Response.ContentLength64 = f.Length; await c.Response.OutputStream.WriteAsync(f); break;
                case "HEAD" when Files.TryGetValue(p, out var h): c.Response.ContentLength64 = h.Length; break;
                case "PROPFIND" when Files.TryGetValue(p, out var g):
                    await Reply(c, 207, $"<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>{p}</d:href><d:propstat><d:prop><d:getcontentlength>{g.Length}</d:getcontentlength></d:prop></d:propstat></d:response></d:multistatus>", "application/xml");
                    break;
                case "DELETE": foreach (var k in Files.Keys.Where(k => k == p || k.StartsWith(p + "/"))) Files.TryRemove(k, out _); c.Response.StatusCode = 204; break;
                default: c.Response.StatusCode = 404; break;
            }
        }
    }

    // MARK: téléchargement direct de bout en bout

    /// Télécharge [data] depuis un serveur à plages vers [b] par morceaux de [size] ; [check] relit le fichier distant.
    static async Task Direct(string what, ICloudBackend b, string key, int n, long size, Func<Task<byte[]?>> check, bool interrupt = true)
    {
        var data = Bytes(n);
        var (url, l) = RangeServer(data);
        try
        {
            var (total, ranges, name) = await Chunked.Probe(url + "f.bin", [], default);
            Ok(total == n && ranges && name == "fichier test.bin", $"{what} : sonde {total} octets, plages {ranges}, nom « {name} »");
            var j = new ChunkJob { Url = url + "f.bin", Name = "f.bin", Key = key, Total = total, Connections = 3 };
            var buf = Path.Combine(Path.GetTempPath(), "rafale-tests-" + Guid.NewGuid().ToString("N")[..8], "f.bin");
            long maxBuf = 0;
            if (interrupt)
            {
                // coupure après le 1er morceau confirmé, puis reprise avec l'état persisté
                using var cts = new CancellationTokenSource();
                try { await Chunked.Run(j, b, buf, () => cts.Cancel(), cts.Token, size); } catch (OperationCanceledException) { }
                Ok(j.Resume.Offset == size, $"{what} : coupure après le 1er morceau (offset {j.Resume.Offset})");
            }
            await Chunked.Run(j, b, buf, () => maxBuf = Math.Max(maxBuf, new FileInfo(buf).Length), default, size);
            Ok(j.Resume.Offset == n && maxBuf <= size && !Directory.Exists(Path.GetDirectoryName(buf)), $"{what} : terminé, tampon ≤ 1 morceau ({maxBuf}) et effacé");
            var got = await check();
            Ok(got != null && got.SequenceEqual(data), $"{what} : contenu distant identique ({got?.Length} octets)");
        }
        finally { l.Stop(); }
    }

    static string[]? Env(string k) => Environment.GetEnvironmentVariable(k) is { Length: > 0 } v ? v.Split('|') : null;

    public static async Task<int> Run()
    {
        await Case("chemins", () =>
        {
            Ok(CloudStorage.ChildFolder("", "a") == "a" && CloudStorage.ChildFolder("a/", "b") == "a/b" && CloudStorage.ChildFolder("/", "x") == "/x", "ChildFolder");
            Ok(CloudStorage.ParentFolder("a/b") == "a" && CloudStorage.ParentFolder("a") == "" && CloudStorage.ParentFolder("/x") == "/" && CloudStorage.ParentFolder("/") == "/", "ParentFolder");
            Ok(CloudStorage.AppendSkip(10, 4, 4) == 4 && CloudStorage.AppendSkip(6, 4, 4) == 2, "AppendSkip");
            try { CloudStorage.AppendSkip(3, 4, 4); Ok(false, "AppendSkip serveur trop court"); } catch (CloudException e) { Ok(e.NotFound, "AppendSkip serveur trop court = NotFound"); }
            return Task.CompletedTask;
        });

        var kd = new FakeKDrive();
        var ks = new CloudStorage { Kind = StorageKind.KDrive, DriveId = "42", Folder = "a/b" };
        KDriveBackend K(string tok = "tok", long chunk = 2) => new(ks, tok, kd.Api, chunk);
        await Case("kDrive : petit fichier, dossiers, suppression, lien", async () =>
        {
            var f = Tmp("x"u8.ToArray());
            await K().Upload(f, 1, ks.Key("x.txt"), _ => { }, default);
            Ok(kd.Files.TryGetValue("a/b/x.txt", out var x) && Encoding.ASCII.GetString(x) == "x", "envoi direct POST /upload dans a/b");
            Ok((await K().Dirs("", default)).SequenceEqual(["a"]) && (await K().Dirs("a", default)).SequenceEqual(["b"]), "Dirs racine / a");
            await K().Delete("a/b/x.txt");
            Ok(!kd.Files.ContainsKey("a/b/x.txt"), "suppression via /name puis DELETE");
            await K().Delete("a/b/absent.txt");
            Ok(K().Link("k") == "https://ksuite.infomaniak.com/kdrive/app/drive/42", "lien vers le drive");
        });
        await Case("kDrive : gros fichier par session", async () =>
        {
            kd.ChunkNumbers.Clear();
            await K().Upload(Tmp("hello"u8.ToArray()), 5, "big.bin", _ => { }, default);
            Ok(kd.Files.TryGetValue("big.bin", out var x) && Encoding.ASCII.GetString(x) == "hello" && kd.ChunkNumbers.SequenceEqual([1, 2, 3]), "morceaux 1,2,3 puis finish");
        });
        await Case("kDrive : lien direct par id de fichier (/upload data.id, /finish data.file.id)", async () =>
        {
            var small = K();
            await small.Upload(Tmp("x"u8.ToArray()), 1, "a/x.txt", _ => { }, default);
            Ok(small.Link("a/x.txt", small.FileId) == $"https://ksuite.infomaniak.com/kdrive/app/drive/42/redirect/{kd.IdOfPath("a/x.txt")}", "petit fichier : " + small.Link("a/x.txt", small.FileId));
            var r = new Resume();
            await K().PutChunk(Tmp("hello"u8.ToArray()), "big2.bin", 1, 0, 5, r, _ => { }, default);
            Ok(r.FileId == $"{kd.IdOfPath("big2.bin")}", $"session : Resume.FileId = {r.FileId}");
            Ok(K().Link("big2.bin", null) == "https://ksuite.infomaniak.com/kdrive/app/drive/42", "sans id : accueil du drive");
        });
        await Case("kDrive : session perdue, jeton refusé", async () =>
        {
            try { await K().PutChunk(Tmp(new byte[4]), "f", 2, 4, 8, new Resume { UploadId = "gone\n" + kd.Api }, _ => { }, default); Ok(false, "session perdue"); }
            catch (CloudException e) { Ok(e.NotFound, "session perdue = NotFound"); }
            try { await K("nope").Dirs("", default); Ok(false, "jeton refusé"); } catch (CloudException e) { Ok(e.Code == 401, "jeton refusé = 401"); }
        });
        await Case("kDrive : téléchargement direct (morceaux numérotés sur tout le fichier)", async () =>
        {
            kd.ChunkNumbers.Clear();
            // morceaux de téléchargement de 4 Kio, morceaux kDrive de 1 Kio : 10 Kio → kDrive 1…10
            await Direct("kDrive", K(chunk: 1024), "d/f.bin", 10 * 1024, 4096, () => Task.FromResult(kd.Files.GetValueOrDefault("d/f.bin")), interrupt: false);
            Ok(kd.ChunkNumbers.SequenceEqual(Enumerable.Range(1, 10)), "numéros " + string.Join(",", kd.ChunkNumbers));
            kd.ChunkNumbers.Clear();
            await Direct("kDrive (reprise)", K(chunk: 1024), "d/g.bin", 10 * 1024, 4096, () => Task.FromResult(kd.Files.GetValueOrDefault("d/g.bin")));
        });
        kd.L.Stop();

        foreach (var (mode, expect) in new[] { ("range", WebDavBackend.Range), ("patch", WebDavBackend.Patch), ("nextcloud", WebDavBackend.Nextcloud), ("none", WebDavBackend.None) })
            await Case($"WebDAV factice « {mode} »", async () =>
            {
                var dav = new FakeDav(mode);
                var s = new CloudStorage { Kind = StorageKind.WebDav, Url = dav.Url, User = "u", Folder = "direct/sous dossier" };
                var m = await new WebDavBackend(s, "p").DetectChunking(default);
                Ok(m == expect, $"détection : {m}");
                Ok(!dav.Files.Keys.Any(k => k.Contains("rafale-chunk-test") || k.Contains("/uploads/")), "fichiers de détection nettoyés");
                if (m != WebDavBackend.None)
                {
                    s.ChunkMethod = m;
                    var prefix = new Uri(dav.Url).AbsolutePath.TrimEnd('/');
                    // Nextcloud : 5 Mo minimum par morceau (sauf le dernier)
                    var size = mode == "nextcloud" ? 5L << 20 : 4096;
                    await Direct($"WebDAV {m}", new WebDavBackend(s, "p"), s.Key("f.bin"), (int)(size * 2 + 100), size,
                        () => Task.FromResult(dav.Files.GetValueOrDefault(prefix + "/direct/sous dossier/f.bin")));
                }
                dav.L.Stop();
            });

        if (Env("RAFALE_T_S3") is [var ep, var bucket, var ak, var sk])
            await Case("S3 (MinIO) : dossiers + multipart direct + état perdu", async () =>
            {
                var s = new CloudStorage { Kind = StorageKind.S3, Endpoint = ep, Bucket = bucket, AccessKey = ak, Folder = "direct/sous dossier", PathStyle = true };
                var b = Backends.For(s, sk);
                await b.Upload(Tmp([1]), 1, "nav/x/y.txt", _ => { }, default);
                await b.Upload(Tmp([1]), 1, "nav/z/y.txt", _ => { }, default);
                Ok((await b.Dirs("nav", default)).SequenceEqual(["x", "z"]) && (await b.Dirs("", default)).Contains("nav"), "Dirs");
                async Task<byte[]?> Get() { try { return await Backends.Http.GetByteArrayAsync(b.Link(s.Key("f.bin"))); } catch { return null; } }
                const long part = 5L << 20;   // minimum S3 hors dernière partie
                await Direct("S3", b, s.Key("f.bin"), (int)(part * 2 + 1000), part, Get);
                // multipart abandonné entre deux morceaux (expiré) : NotFound → tout reprendre une fois
                var data = Bytes(3 * (int)part); var (url, l) = RangeServer(data);
                var j = new ChunkJob { Url = url + "g", Name = "g.bin", Key = s.Key("g.bin"), Total = data.Length, Connections = 4 };
                var buf = Path.Combine(Path.GetTempPath(), "rafale-tests-g", "g.bin");
                var saves = 0;
                await Chunked.Run(j, b, buf, () => { if (++saves == 1) b.Abort(j.Key, new Resume { UploadId = j.Resume.UploadId }).Wait(); }, default, part);
                l.Stop();
                var got = await Backends.Http.GetByteArrayAsync(b.Link(j.Key));
                Ok(got.SequenceEqual(data) && saves == 5, $"multipart perdu : reprise depuis le début ({saves} sauvegardes) et fichier entier");
                foreach (var k in new[] { "nav/x/y.txt", "nav/z/y.txt", s.Key("f.bin"), j.Key }) await b.Delete(k);
            });
        else Console.WriteLine("S3 : ignoré (RAFALE_T_S3)");

        if (Env("RAFALE_T_DAV") is [var du, var duser, var dpass])
            await Case("WebDAV (wsgidav) : dossiers + détection", async () =>
            {
                var s = new CloudStorage { Kind = StorageKind.WebDav, Url = du, User = duser, Folder = "nav" };
                var b = new WebDavBackend(s, dpass);
                await b.Upload(Tmp([1]), 1, "nav/x/y.txt", _ => { }, default);
                await b.Upload(Tmp([1]), 1, "nav/z é/y.txt", _ => { }, default);
                Ok((await b.Dirs("nav", default)).SequenceEqual(["x", "z é"]), "Dirs (avec accent et espace)");
                var m = await b.DetectChunking(default);
                Ok(m is WebDavBackend.None or WebDavBackend.Range or WebDavBackend.Patch, "détection : " + m);
                await b.Delete("nav/x/y.txt"); await b.Delete("nav/z é/y.txt");
            });
        else Console.WriteLine("WebDAV : ignoré (RAFALE_T_DAV)");

        if (Env("RAFALE_T_FTP") is [var fh, var fp, var fu, var fpw, var froot])
            await Case("FTP (pyftpdlib) : dossiers + APPE direct", async () =>
            {
                var s = new CloudStorage { Kind = StorageKind.Ftp, Host = fh, Port = int.Parse(fp), User = fu, FtpMode = "none", Folder = "direct/sous dossier" };
                var b = Backends.For(s, fpw);
                await b.Upload(Tmp([1]), 1, "nav/x/y.txt", _ => { }, default);
                Ok((await b.Dirs("nav", default)).SequenceEqual(["x"]) && (await b.Dirs("", default)).Contains("nav"), "Dirs");
                await Direct("FTP", b, s.Key("f.bin"), 3 * 4096 + 7, 4096, () => Task.FromResult<byte[]?>(File.ReadAllBytes(Path.Combine(froot, "direct/sous dossier/f.bin"))));
            });
        else Console.WriteLine("FTP : ignoré (RAFALE_T_FTP)");

        if (Env("RAFALE_T_SFTP") is [var sh, var sp, var su, var skey, var sroot])
            await Case("SFTP / SCP (sshd) : dossiers + écriture à la position", async () =>
            {
                var s = new CloudStorage { Kind = StorageKind.Sftp, Host = sh, Port = int.Parse(sp), User = su, KeyPath = skey, Folder = "direct/sous dossier" };
                var b = Backends.For(s, "");
                await b.Upload(Tmp([1]), 1, "nav/x/y.txt", _ => { }, default);
                Ok((await b.Dirs("nav", default)).SequenceEqual(["x"]), "Dirs SFTP");
                var scp = new CloudStorage { Kind = StorageKind.Scp, Host = sh, Port = int.Parse(sp), User = su, KeyPath = skey };
                Ok((await Backends.For(scp, "").Dirs(sroot + "/nav", default)).SequenceEqual(["x"]), "Dirs SCP (ls)");
                Ok(Cloud.ChunkLabel(scp) == null, "SCP : pas d'envoi par morceaux");
                await Direct("SFTP", b, s.Key("f.bin"), 3 * 4096 + 7, 4096, () => Task.FromResult<byte[]?>(File.ReadAllBytes(Path.Combine(sroot, "direct/sous dossier/f.bin"))));
            });
        else Console.WriteLine("SFTP : ignoré (RAFALE_T_SFTP)");

        await Case("planificateur", () =>
        {
            static int M(int h, int m = 0) => h * 60 + m;
            var night = new Slot(M(23), M(7), 0);
            Ok(night.Contains(M(23)) && night.Contains(M(0)) && night.Contains(M(6, 59)) && !night.Contains(M(7)) && !night.Contains(M(12)), "plage qui passe minuit");
            var day = new Slot(M(1), M(7), 0);
            Ok(day.Contains(M(1)) && !day.Contains(M(7)) && !day.Contains(M(0, 59)) && new Slot(M(5), M(5), 1).Contains(M(17)), "plage simple, début = fin : toute la journée");
            List<Slot> slots = [day];
            Ok(Rules.LimitAt(slots, 5120, M(3)) == 0 && Rules.LimitAt(slots, 5120, M(12)) == 5120 && Rules.LimitAt(slots, null, M(12)) == 0, "limite de la plage, sinon globale");
            Ok(Rules.MayStart(false, slots, M(12)) && !Rules.MayStart(true, slots, M(12)) && Rules.MayStart(true, slots, M(2)) && Rules.MayStart(true, [], M(12)), "heures creuses");
            var back = System.Text.Json.JsonSerializer.Deserialize<List<Slot>>(System.Text.Json.JsonSerializer.Serialize(slots));
            Ok(back!.SequenceEqual(slots), "persistance des plages");
            Ok(Rules.Hhmm(M(7, 30)) == "07:30" && Rules.Hhmm(0) == "00:00", "hh:mm");
            return Task.CompletedTask;
        });
        await Case("ajout en masse", () =>
        {
            var l = Rules.ExpandLinks("https://x/img[001-200].jpg")!;
            Ok(l.Count == 200 && l[0] == "https://x/img001.jpg" && l[^1] == "https://x/img200.jpg", "[001-200] avec zéros");
            Ok(Rules.ExpandLinks("https://x/[1-3].jpg")!.SequenceEqual(["https://x/1.jpg", "https://x/2.jpg", "https://x/3.jpg"]), "[1-3]");
            Ok(Rules.ExpandLinks("https://x/[a-b]/[09-10]")!.SequenceEqual(["https://x/a/09", "https://x/a/10", "https://x/b/09", "https://x/b/10"]), "[a-b] puis [09-10]");
            Ok(Rules.ExpandLinks(" https://a/1 \r\n\nfoo\nhttps://a/1\nhttp://[::1]:8080/f\nmagnet:?xt=urn:btih:abc")!.SequenceEqual(["https://a/1", "http://[::1]:8080/f", "magnet:?xt=urn:btih:abc"]), "lignes, doublons, IPv6, magnet");
            Ok(Rules.ExpandLinks("https://x/[1-10001]") == null && Rules.ExpandLinks("https://x/[1-200]/[1-100]") == null, "plus de 10 000 : refusé");
            Ok(Rules.ExpandLinks("https://x/[1-100]/[1-100]")!.Count == 10_000, "10 000 pile");
            return Task.CompletedTask;
        });
        await Case("règles par site", () =>
        {
            var c411 = new SiteRule("c411.org", Filter: "torrent", Dest: "dav", Folder: "X", Auto: true);
            Ok(c411.Matches("https://c411.org/t/1.torrent", "1.torrent", null) && c411.Matches("https://www.c411.org/get?id=3", "film.torrent", null), "domaine et sous-domaine");
            Ok(!c411.Matches("https://evilc411.org/a.torrent", "a.torrent", null) && !c411.Matches("https://c411.org.evil.com/a.torrent", "a.torrent", null), "faux domaines refusés");
            Ok(c411.Matches("https://cdn.other.net/dl/42.torrent", "42.torrent", "https://c411.org/torrents/42"), "page d'origine (referrer)");
            Ok(c411.Matches("magnet:?xt=urn:btih:abc&dn=x", "x", "https://tracker.c411.org/"), "magnet + referrer");
            Ok(c411.Matches(@"C:\Temp\Rafale\incoming\f.torrent", "f", "https://c411.org/x") && !c411.Matches(@"C:\Temp\f.torrent", "f", null), ".torrent fabriqué par la page : fichier local + referrer");
            Ok(!c411.Matches("https://c411.org/a.zip", "a.zip", null), "filtre torrent : .zip ignoré");
            var video = new SiteRule("https://www.example.com/page", Filter: nameof(Category.Video));
            Ok(video.Matches("https://media.example.com/v.mkv", "v.mkv", null) && !video.Matches("https://example.com/v.pdf", "v.pdf", null), "filtre catégorie, domaine collé en URL");
            var all = new SiteRule("c411.org", Dir: @"D:\Autres");
            Ok(Rules.RuleFor([c411, all], "https://c411.org/a.torrent", "a.torrent", null) == c411 && Rules.RuleFor([c411, all], "https://c411.org/a.zip", "a.zip", null) == all
               && Rules.RuleFor([c411, all], "https://other.org/a.zip", "a.zip", null) == null, "première qui correspond");
            Ok(Rules.CleanDomain(" *.C411.org. ") == "c411.org" && Rules.CleanDomain("https://www.c411.org/x") == "c411.org" && Rules.CleanDomain("c411.org/path") == "c411.org", "domaine nettoyé");
            var o = new System.Text.Json.JsonSerializerOptions { PropertyNameCaseInsensitive = true };
            var back = System.Text.Json.JsonSerializer.Deserialize<List<SiteRule>>(System.Text.Json.JsonSerializer.Serialize(new List<SiteRule> { c411, all }), o);
            Ok(back!.SequenceEqual([c411, all]), "persistance des règles");
            return Task.CompletedTask;
        });
        await Case("SHA-256 et sommes collées", () =>
        {
            var f = Tmp("abc"u8.ToArray());
            long seen = 0;
            Ok(Rules.Digest(f, progress: n => seen = n) == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad" && seen == 3, "SHA-256 de « abc »");
            Ok(Rules.Digest(f, "MD5") == "900150983cd24fb0d6963f7d28e17f72" && Rules.Digest(f, "SHA-1") == "a9993e364706816aba3e25717850c26c9cd0d89d", "MD5, SHA-1");
            Ok(Rules.ParseSum("BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD  file.iso") == ("SHA-256", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), "somme + nom, majuscules");
            Ok(Rules.ParseSum("MD5 (f) = 900150983cd24fb0d6963f7d28e17f72")?.algo == "MD5" && Rules.ParseSum(new string('a', 128))?.algo == "SHA-512" && Rules.ParseSum("pas une somme 1234") == null, "format BSD, SHA-512, rien");
            File.Delete(f);
            return Task.CompletedTask;
        });
        await Case("extraction", () =>
        {
            var dir = Directory.CreateTempSubdirectory("rafale-extract").FullName;
            try
            {
                string Zip(string name, params (string n, string t)[] entries)
                {
                    var p = Path.Combine(dir, name);
                    using var z = System.IO.Compression.ZipFile.Open(p, System.IO.Compression.ZipArchiveMode.Create);
                    foreach (var (n, t) in entries) using (var w = new StreamWriter(z.CreateEntry(n).Open())) w.Write(t);
                    return p;
                }
                var out1 = Extract.Run(Zip("photos.zip", ("a.txt", "A"), ("sous/b.txt", "B")));
                Ok(out1 == Path.Combine(dir, "photos") && File.ReadAllText(Path.Combine(out1, "sous", "b.txt")) == "B", "zip à côté de l'archive");
                Ok(Extract.Run(Path.Combine(dir, "photos.zip")) == Path.Combine(dir, "photos (1)"), "deuxième fois : dossier numéroté");
                try { Extract.Run(Zip("evil.zip", ("ok.txt", "x"), ("../../evil.txt", "x"))); Ok(false, "zip-slip"); }
                catch (ExtractException e) { Ok(e.Message.StartsWith("Chemin dangereux") && !Directory.Exists(Path.Combine(dir, "evil")) && !File.Exists(Path.Combine(dir, "..", "evil.txt")), "zip-slip refusé, dossier partiel effacé"); }
                bool Unsafe(string n) { try { Extract.Target(dir, n); return false; } catch (ExtractException) { return true; } }
                Ok(Unsafe("/etc/passwd") && Unsafe("a\\..\\..\\b") && Unsafe("C:/x") && Extract.Target(dir, "a/..b/c") == Path.GetFullPath(Path.Combine(dir, "a", "..b", "c")), "chemins absolus / .. refusés, « ..b » permis");
                Ok(Extract.Multipart(Path.Combine(dir, "film.part2.rar")) && Extract.Multipart(Path.Combine(dir, "film.part01.rar")) && !Extract.Multipart(Path.Combine(dir, "solo.rar")), "parties RAR");
                File.WriteAllText(Path.Combine(dir, "big.z01"), "");
                Ok(Extract.Multipart(Path.Combine(dir, "big.zip")), "zip en plusieurs parties (.z01)");
                Ok(Extract.IsArchive("A.ZIP") && Extract.IsArchive("a.tar.gz") && Extract.IsArchive("b.7z") && !Extract.IsArchive("a.gz") && !Extract.IsArchive("x.txt"), "formats reconnus");
                // tar.gz via tar (bsdtar sur le Mac, tar.exe sous Windows : même libarchive)
                if (Extract.Tar != null)
                {
                    Directory.CreateDirectory(Path.Combine(dir, "src", "d"));
                    File.WriteAllText(Path.Combine(dir, "src", "d", "x.txt"), "hello");
                    var tgz = Path.Combine(dir, "doc.tar.gz");
                    System.Diagnostics.Process.Start(Extract.Tar, ["-czf", tgz, "-C", Path.Combine(dir, "src"), "d"])!.WaitForExit();
                    var o = Extract.Run(tgz);
                    Ok(o == Path.Combine(dir, "doc") && File.ReadAllText(Path.Combine(o, "d", "x.txt")) == "hello", "tar.gz via " + Extract.Tar);
                    File.WriteAllBytes(Path.Combine(dir, "bad.7z"), [0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C, 0, 4, 1, 2, 3]);
                    try { Extract.Run(Path.Combine(dir, "bad.7z")); Ok(false, "7z corrompu"); }
                    catch (ExtractException e) { Ok(!Directory.Exists(Path.Combine(dir, "bad")), "7z corrompu : erreur claire (" + e.Message + "), dossier effacé"); }
                }
                var saved = Extract.Tar;
                Extract.Tar = null;
                try { Extract.Run(Path.Combine(dir, "x.rar")); Ok(false, "sans tar"); }
                catch (ExtractException e) { Ok(e.Message.StartsWith("tar.exe introuvable"), "sans tar.exe : message clair"); }
                finally { Extract.Tar = saved; }
            }
            finally { Directory.Delete(dir, true); }
            return Task.CompletedTask;
        });
        await Case("espace libre", () =>
        {
            try { Chunked.NeedSpace(Path.GetTempPath(), long.MaxValue / 2); Ok(false, "refus attendu"); } catch (CloudException) { Ok(true, "refus si le disque est trop petit"); }
            return Task.CompletedTask;
        });

        Console.WriteLine(failed == 0 ? "TOUT OK" : $"{failed} ÉCHEC(S)");
        return failed == 0 ? 0 : 1;
    }
}
