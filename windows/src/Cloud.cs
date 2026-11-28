using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using FluentFTP;
using Renci.SshNet;

namespace Rafale;

// MARK: - modèles

public enum StorageKind { S3, WebDav, Ftp, Sftp, Scp }

/// Un stockage distant. Le secret (clé secrète S3 / mot de passe) est chiffré par DPAPI, jamais en clair dans le JSON.
public sealed class CloudStorage
{
    public Guid Id { get; set; } = Guid.NewGuid();
    public string Name { get; set; } = "";
    public StorageKind Kind { get; set; } = StorageKind.S3;
    // S3 compatible (AWS, Cloudflare R2, Backblaze B2, MinIO…)
    public string Endpoint { get; set; } = "";
    public string Region { get; set; } = "us-east-1";
    public string Bucket { get; set; } = "";
    public string AccessKey { get; set; } = "";
    public bool PathStyle { get; set; } = true;
    // WebDAV
    public string Url { get; set; } = "";
    // FTP / SFTP / SCP
    public string Host { get; set; } = "";
    public int Port { get; set; }
    public string FtpMode { get; set; } = "explicit";   // none | explicit | implicit
    public string KeyPath { get; set; } = "";           // clé privée SSH (facultatif)
    // commun
    public string User { get; set; } = "";
    public string Folder { get; set; } = "";
    public string SecretProtected { get; set; } = "";
    // envoi automatique
    public bool AutoUpload { get; set; }
    public List<string> AutoCategories { get; set; } = [];
    public bool DeleteLocal { get; set; }

    public CloudStorage Clone() { var c = (CloudStorage)MemberwiseClone(); c.AutoCategories = [.. AutoCategories]; return c; }

    [JsonIgnore] public string Secret => Dpapi.Unprotect(SecretProtected);
    [JsonIgnore] public int EffectivePort => Port > 0 ? Port : Kind switch { StorageKind.Ftp => FtpMode == "implicit" ? 990 : 21, _ => 22 };
    [JsonIgnore] public string KindTitle => Kind switch
    {
        StorageKind.S3 => "S3", StorageKind.WebDav => "WebDAV", StorageKind.Ftp => FtpMode == "none" ? "FTP" : "FTPS",
        StorageKind.Sftp => "SFTP", _ => "SCP",
    };
    [JsonIgnore] public string DisplayName => Name != "" ? Name : Kind switch
    {
        StorageKind.S3 => Bucket,
        StorageKind.WebDav => Uri.TryCreate(Url, UriKind.Absolute, out var u) ? u.Host : Url,
        _ => Host,
    };

    /// Clé distante d'un fichier : dossier/préfixe + nom.
    public string Key(string name) => Key(Folder, name);
    public static string Key(string folder, string name)
    {
        var f = folder.Trim().Trim('/', ' ', '\\').Replace('\\', '/');
        return f == "" ? name : f + "/" + name;
    }

    /// Dossier distant saisi : sans « . » ni « .. » ni slashes en trop ; garde le « / » initial (chemin absolu FTP/SSH).
    public static string CleanFolder(string raw)
    {
        var t = raw.Trim();
        var parts = t.Split('/', '\\').Select(p => p.Trim()).Where(p => p is not ("" or "." or ".."));
        return (t.StartsWith('/') ? "/" : "") + string.Join("/", parts);
    }

    public bool Accepts(string fileName) =>
        AutoUpload && (AutoCategories.Count == 0 || AutoCategories.Contains(Categories.Of(fileName).ToString()));
}

public sealed class CloudUpload
{
    public Guid Id { get; set; } = Guid.NewGuid();
    public string Name { get; set; } = "";
    public string LocalPath { get; set; } = "";
    public Guid StorageId { get; set; }
    public string Key { get; set; } = "";
    public long Size { get; set; }
    public long Sent { get; set; }
    public DateTime Date { get; set; } = DateTime.Now;
    public string State { get; set; } = "uploading";   // uploading | done | failed
    public string? Error { get; set; }
    public bool DeleteLocalAfter { get; set; }
    [JsonIgnore] public double Progress => Size > 0 ? (double)Sent / Size : 0;
}

public sealed class CloudException(string m) : Exception(m);

// MARK: - secrets (DPAPI, portée utilisateur)

static class Dpapi
{
    static readonly byte[] entropy = Encoding.UTF8.GetBytes("com.LiamJ74.rafale.cloud");

    public static string Protect(string s) => s == "" ? "" :
        Convert.ToBase64String(ProtectedData.Protect(Encoding.UTF8.GetBytes(s), entropy, DataProtectionScope.CurrentUser));

    public static string Unprotect(string b64)
    {
        if (b64 == "") return "";
        try { return Encoding.UTF8.GetString(ProtectedData.Unprotect(Convert.FromBase64String(b64), entropy, DataProtectionScope.CurrentUser)); }
        catch { return ""; }   // autre compte / autre PC : le secret est à ressaisir
    }
}

// MARK: - empreintes d'hôtes (SSH, FTPS) : acceptée la première fois, refus si elle change

static class KnownHosts
{
    static string FilePath => Path.Combine(Store.Support, "known_hosts.json");
    static readonly object gate = new();

    /// null = OK (connue ou mémorisée maintenant) ; sinon message d'erreur.
    public static string? Check(string host, int port, string fingerprint)
    {
        lock (gate)
        {
            Dictionary<string, string> map;
            try { map = JsonSerializer.Deserialize<Dictionary<string, string>>(File.ReadAllText(FilePath)) ?? []; } catch { map = []; }
            var id = $"{host.ToLowerInvariant()}:{port}";
            if (map.TryGetValue(id, out var known))
                return known == fingerprint ? null : L10n.T("Empreinte de %@ changée (%@ au lieu de %@) : connexion refusée.", id, fingerprint, known);
            map[id] = fingerprint;
            try { File.WriteAllText(FilePath, JsonSerializer.Serialize(map, new JsonSerializerOptions { WriteIndented = true })); } catch { }
            return null;
        }
    }

    public static void Forget(string host, int port)
    {
        lock (gate)
        {
            try
            {
                var map = JsonSerializer.Deserialize<Dictionary<string, string>>(File.ReadAllText(FilePath)) ?? [];
                if (map.Remove($"{host.ToLowerInvariant()}:{port}")) File.WriteAllText(FilePath, JsonSerializer.Serialize(map));
            }
            catch { }
        }
    }
}

// MARK: - flux qui compte les octets lus (progression d'envoi)

sealed class ProgressStream(Stream inner, Action<long> report) : Stream
{
    long read;
    public override int Read(byte[] buffer, int offset, int count) { var n = inner.Read(buffer, offset, count); Tick(n); return n; }
    public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default) { var n = await inner.ReadAsync(buffer, ct); Tick(n); return n; }
    public override async Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken ct) { var n = await inner.ReadAsync(buffer.AsMemory(offset, count), ct); Tick(n); return n; }
    void Tick(int n) { if (n > 0) report(read += n); }
    public override bool CanRead => true;
    public override bool CanSeek => inner.CanSeek;
    public override bool CanWrite => false;
    public override long Length => inner.Length;
    public override long Position { get => inner.Position; set { inner.Position = value; read = value; } }
    public override void Flush() { }
    public override long Seek(long offset, SeekOrigin origin) { var p = inner.Seek(offset, origin); read = p; return p; }
    public override void SetLength(long value) => throw new NotSupportedException();
    public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    protected override void Dispose(bool disposing) { if (disposing) inner.Dispose(); base.Dispose(disposing); }
}

// MARK: - clients

interface ICloudBackend
{
    Task Upload(string file, long size, string key, Action<long> progress, CancellationToken ct);
    Task Delete(string key, CancellationToken ct = default);
    string Link(string key);
}

static class Backends
{
    public static ICloudBackend For(CloudStorage s, string? secret = null)
    {
        var sec = secret ?? s.Secret;
        return s.Kind switch
        {
            StorageKind.S3 => new S3Backend(s, sec),
            StorageKind.WebDav => new WebDavBackend(s, sec),
            StorageKind.Ftp => new FtpBackend(s, sec),
            _ => new SshBackend(s, sec),
        };
    }

    public static readonly HttpClient Http = new(new SocketsHttpHandler { PooledConnectionLifetime = TimeSpan.FromMinutes(5) })
        { Timeout = Timeout.InfiniteTimeSpan };

    public static string? Tag(string name, string body)
    {
        var m = Regex.Match(body, $"<{name}>([^<]*)</{name}>");
        return m.Success ? WebUtility.HtmlDecode(m.Groups[1].Value) : null;
    }

    public static CloudException HttpError(int code, string body) => code switch
    {
        401 => new(L10n.T("Identifiants refusés (401)")),
        403 => new(Tag("Message", body) is string m ? L10n.T("Accès refusé (403) : %@", m) : L10n.T("Accès refusé (403)")),
        404 => new(L10n.T("Introuvable (404) : vérifie le bucket ou l'URL")),
        _ => new(string.Join(" : ", new[] { Tag("Code", body), Tag("Message", body) }.Where(x => x != null)) is var t && t != ""
                 ? $"{code} {t}" : L10n.T("Le serveur a répondu %@", code)),
    };

    public static async Task<string> Check(HttpResponseMessage r, CancellationToken ct = default)
    {
        var body = await r.Content.ReadAsStringAsync(ct);
        if (!r.IsSuccessStatusCode) throw HttpError((int)r.StatusCode, body);
        return body;
    }
}

sealed class S3Backend(CloudStorage s, string secret) : ICloudBackend
{
    const long PartMin = 16L << 20;
    SigV4 Signer => new(s.AccessKey.Trim(), secret, s.Region.Trim() == "" ? "us-east-1" : s.Region.Trim());

    public Uri Url(string key, params (string k, string v)[] query)
    {
        var e = s.Endpoint.Trim();
        if (!e.Contains("://")) e = "https://" + e;
        var bucket = s.Bucket.Trim();
        if (!Uri.TryCreate(e, UriKind.Absolute, out var b) || b.Host == "" || bucket == "")
            throw new CloudException(L10n.T("Endpoint ou bucket invalide"));
        var port = b.IsDefaultPort ? "" : $":{b.Port}";
        var k = SigV4.EncodePath(key);
        var q = query.Length == 0 ? "" : "?" + string.Join("&", query.Select(p => SigV4.Encode(p.k) + "=" + SigV4.Encode(p.v)));
        var url = s.PathStyle ? $"{b.Scheme}://{b.Host}{port}/{SigV4.Encode(bucket)}/{k}{q}"
                              : $"{b.Scheme}://{bucket}.{b.Host}{port}/{k}{q}";
        return new Uri(url);
    }

    HttpRequestMessage Request(HttpMethod m, Uri url, byte[]? body = null)
    {
        var r = new HttpRequestMessage(m, url);
        var payload = body != null ? SigV4.Sha256Hex(body) : "UNSIGNED-PAYLOAD";
        foreach (var (k, v) in Signer.Sign(m.Method, url, payload: payload)) r.Headers.TryAddWithoutValidation(k, v);
        if (body != null) r.Content = new ByteArrayContent(body);
        return r;
    }

    public async Task Upload(string file, long size, string key, Action<long> progress, CancellationToken ct)
    {
        var target = Url(key);
        if (size <= Cloud.MultipartThreshold)
        {
            // streaming direct depuis le fichier, sans tout charger en mémoire
            using var r = Request(HttpMethod.Put, target);
            r.Content = new StreamContent(new ProgressStream(File.OpenRead(file), progress), 1 << 20);
            r.Content.Headers.ContentLength = size;
            using var resp = await Backends.Http.SendAsync(r, ct);
            await Backends.Check(resp, ct);
            return;
        }
        // multipart : parties de 16 Mio (plus si le fichier dépasse 10 000 parties), lues une à une
        string uploadId;
        using (var init = Request(HttpMethod.Post, Url(key, ("uploads", "")), []))
        using (var resp = await Backends.Http.SendAsync(init, ct))
            uploadId = Backends.Tag("UploadId", await Backends.Check(resp, ct)) ?? throw new CloudException(L10n.T("Réponse multipart invalide"));
        try
        {
            var partSize = Math.Max(PartMin, (size + 9_999) / 10_000);
            var etags = new List<string>();
            long done = 0;
            using var fs = File.OpenRead(file);
            var buf = new byte[partSize];
            while (true)
            {
                int n = 0, r;
                while (n < buf.Length && (r = await fs.ReadAsync(buf.AsMemory(n), ct)) > 0) n += r;
                if (n == 0) break;
                var partNo = etags.Count + 1; var b = done;
                using var req = Request(HttpMethod.Put, Url(key, ("partNumber", $"{partNo}"), ("uploadId", uploadId)));
                req.Content = new StreamContent(new ProgressStream(new MemoryStream(buf, 0, n), x => progress(b + x)));
                req.Content.Headers.ContentLength = n;
                using var resp = await Backends.Http.SendAsync(req, ct);
                await Backends.Check(resp, ct);
                etags.Add(resp.Headers.ETag?.ToString() ?? (resp.Headers.TryGetValues("ETag", out var e) ? e.First() : ""));
                done += n;
            }
            var xml = "<CompleteMultipartUpload>" + string.Concat(etags.Select((t, i) =>
                $"<Part><PartNumber>{i + 1}</PartNumber><ETag>{WebUtility.HtmlEncode(t)}</ETag></Part>")) + "</CompleteMultipartUpload>";
            using var c = Request(HttpMethod.Post, Url(key, ("uploadId", uploadId)), Encoding.UTF8.GetBytes(xml));
            using var cr = await Backends.Http.SendAsync(c, ct);
            var body = await Backends.Check(cr, ct);
            // S3 peut répondre 200 avec une erreur dans le corps
            if (Backends.Tag("Code", body) != null) throw Backends.HttpError(500, body);
        }
        catch
        {
            // on abandonne l'envoi pour ne pas laisser de parties facturées
            try { using var a = Request(HttpMethod.Delete, Url(key, ("uploadId", uploadId))); using var _ = await Backends.Http.SendAsync(a); } catch { }
            throw;
        }
    }

    public async Task Delete(string key, CancellationToken ct = default)
    {
        using var r = Request(HttpMethod.Delete, Url(key));
        using var resp = await Backends.Http.SendAsync(r, ct);
        await Backends.Check(resp, ct);
    }

    public string Link(string key) => Signer.Presign(Url(key)).AbsoluteUri;
}

sealed class WebDavBackend(CloudStorage s, string secret) : ICloudBackend
{
    Uri Url(string key)
    {
        var b = s.Url.Trim().TrimEnd('/');
        if (!Uri.TryCreate(b + "/" + SigV4.EncodePath(key), UriKind.Absolute, out var u) || u.Host == "" || !u.Scheme.StartsWith("http"))
            throw new CloudException(L10n.T("URL WebDAV invalide"));
        return u;
    }

    HttpRequestMessage Request(string method, Uri url)
    {
        var r = new HttpRequestMessage(new HttpMethod(method), url);
        r.Headers.TryAddWithoutValidation("Authorization", "Basic " + Convert.ToBase64String(Encoding.UTF8.GetBytes($"{s.User}:{secret}")));
        return r;
    }

    public async Task Upload(string file, long size, string key, Action<long> progress, CancellationToken ct)
    {
        // crée les dossiers manquants un par un (405 = existe déjà : le PUT dira s'il y a vraiment un souci)
        var dirs = key.Split('/')[..^1];
        for (int i = 0; i < dirs.Length; i++)
        {
            try { using var m = Request("MKCOL", Url(string.Join("/", dirs[..(i + 1)]) + "/")); using var _ = await Backends.Http.SendAsync(m, ct); }
            catch (OperationCanceledException) { throw; }
            catch { }
        }
        using var r = Request("PUT", Url(key));
        r.Content = new StreamContent(new ProgressStream(File.OpenRead(file), progress), 1 << 20);
        r.Content.Headers.ContentLength = size;
        using var resp = await Backends.Http.SendAsync(r, ct);
        await Backends.Check(resp, ct);
    }

    public async Task Delete(string key, CancellationToken ct = default)
    {
        using var r = Request("DELETE", Url(key));
        using var resp = await Backends.Http.SendAsync(r, ct);
        if (resp.StatusCode != HttpStatusCode.NotFound) await Backends.Check(resp, ct);
    }

    /// Lien direct (il faut les identifiants WebDAV pour l'ouvrir).
    public string Link(string key) => Url(key).AbsoluteUri;
}

sealed class FtpBackend(CloudStorage s, string secret) : ICloudBackend
{
    string? hostKeyError;

    async Task<AsyncFtpClient> Connect(CancellationToken ct)
    {
        var c = new AsyncFtpClient(s.Host.Trim(), s.User, secret, s.EffectivePort);
        c.Config.EncryptionMode = s.FtpMode switch { "none" => FtpEncryptionMode.None, "implicit" => FtpEncryptionMode.Implicit, _ => FtpEncryptionMode.Explicit };
        c.Config.ConnectTimeout = 15000;
        c.ValidateCertificate += (_, e) =>
        {
            if (e.PolicyErrors == System.Net.Security.SslPolicyErrors.None) { e.Accept = true; return; }
            // certificat auto-signé (NAS, serveur perso) : même règle que SSH, empreinte mémorisée
            hostKeyError = KnownHosts.Check(s.Host.Trim(), s.EffectivePort, "SHA256:" + Convert.ToHexString(SHA256.HashData(e.Certificate.GetRawCertData())));
            e.Accept = hostKeyError == null;
        };
        try { await c.Connect(ct); }
        catch (Exception) when (hostKeyError != null) { c.Dispose(); throw new CloudException(hostKeyError); }
        return c;
    }

    public async Task Upload(string file, long size, string key, Action<long> progress, CancellationToken ct)
    {
        using var c = await Connect(ct);
        var status = await c.UploadFile(file, key, FtpRemoteExists.Overwrite, createRemoteDir: true,
            progress: new DirectProgress<FtpProgress>(p => progress(p.TransferredBytes)), token: ct);
        if (status == FtpStatus.Failed) throw new CloudException(L10n.T("Le serveur a refusé le fichier"));
    }

    public async Task Delete(string key, CancellationToken ct = default)
    {
        using var c = await Connect(ct);
        await c.DeleteFile(key, ct);
    }

    public string Link(string key) => $"ftp://{s.Host.Trim()}:{s.EffectivePort}/{SigV4.EncodePath(key)}";
}

/// IProgress qui appelle directement (Progress<T> repasserait par le thread UI).
sealed class DirectProgress<T>(Action<T> a) : IProgress<T> { public void Report(T v) => a(v); }

sealed class SshBackend(CloudStorage s, string secret) : ICloudBackend
{
    string? hostKeyError;

    ConnectionInfo Info()
    {
        AuthenticationMethod auth = s.KeyPath.Trim() != ""
            ? new PrivateKeyAuthenticationMethod(s.User, secret == "" ? new PrivateKeyFile(s.KeyPath.Trim()) : new PrivateKeyFile(s.KeyPath.Trim(), secret))
            : new PasswordAuthenticationMethod(s.User, secret);
        return new ConnectionInfo(s.Host.Trim(), s.EffectivePort, s.User, auth) { Timeout = TimeSpan.FromSeconds(15) };
    }

    T Open<T>(T c) where T : BaseClient
    {
        c.HostKeyReceived += (_, e) =>
        {
            hostKeyError = KnownHosts.Check(s.Host.Trim(), s.EffectivePort, "SHA256:" + e.FingerPrintSHA256);
            e.CanTrust = hostKeyError == null;
        };
        try { c.Connect(); }
        catch (Exception) when (hostKeyError != null) { c.Dispose(); throw new CloudException(hostKeyError); }
        return c;
    }

    static string Quote(string p) => "'" + p.Replace("'", "'\\''") + "'";

    public Task Upload(string file, long size, string key, Action<long> progress, CancellationToken ct) => Task.Run(() =>
    {
        var dir = key.Contains('/') ? key[..key.LastIndexOf('/')] : "";
        if (s.Kind == StorageKind.Sftp)
        {
            using var c = Open(new SftpClient(Info()));
            using var reg = ct.Register(() => { try { c.Disconnect(); } catch { } });
            var acc = "";
            foreach (var part in dir.Split('/', StringSplitOptions.RemoveEmptyEntries))
            {
                acc = acc == "" ? part : acc + "/" + part;
                if (!c.Exists(acc)) c.CreateDirectory(acc);
            }
            using var fs = File.OpenRead(file);
            c.UploadFile(fs, key, true, n => progress((long)n));
        }
        else
        {
            if (dir != "") { using var ssh = Open(new SshClient(Info())); ssh.RunCommand("mkdir -p " + Quote(dir)); }
            using var c = Open(new ScpClient(Info(), RemotePathTransformation.ShellQuote));
            using var reg = ct.Register(() => { try { c.Disconnect(); } catch { } });
            c.Uploading += (_, e) => progress(e.Uploaded);
            using var fs = File.OpenRead(file);
            c.Upload(fs, key);
        }
        ct.ThrowIfCancellationRequested();
    }, ct);

    public Task Delete(string key, CancellationToken ct = default) => Task.Run(() =>
    {
        if (s.Kind == StorageKind.Sftp)
        {
            using var c = Open(new SftpClient(Info()));
            if (c.Exists(key)) c.DeleteFile(key);
        }
        else
        {
            using var c = Open(new SshClient(Info()));
            var r = c.RunCommand("rm -f " + Quote(key));
            if (r.ExitStatus != 0) throw new CloudException(r.Error.Trim());
        }
    }, ct);

    public string Link(string key) => $"{(s.Kind == StorageKind.Sftp ? "sftp" : "scp")}://{s.User}@{s.Host.Trim()}:{s.EffectivePort}/{SigV4.EncodePath(key)}";
}

// MARK: - file d'envois (thread UI)

sealed class Cloud
{
    public static readonly Cloud Shared = new();
    /// Au-delà : envoi S3 multipart. ponytail: seuil fixe, à exposer en réglage si un fournisseur limite plus bas.
    public const long MultipartThreshold = 100L << 20;

    public List<CloudStorage> Storages { get; private set; } = [];
    public List<CloudUpload> Uploads { get; private set; } = [];
    public event Action? Changed;
    readonly Dictionary<Guid, CancellationTokenSource> tasks = [];
    static readonly JsonSerializerOptions json = new() { WriteIndented = true, Converters = { new JsonStringEnumConverter() } };

    static string StoragesPath => Path.Combine(Store.Support, "cloud-storages.json");
    static string UploadsPath => Path.Combine(Store.Support, "cloud-uploads.json");

    Cloud()
    {
        try { Storages = JsonSerializer.Deserialize<List<CloudStorage>>(File.ReadAllText(StoragesPath), json) ?? []; } catch { }
        try
        {
            Uploads = JsonSerializer.Deserialize<List<CloudUpload>>(File.ReadAllText(UploadsPath), json) ?? [];
            // un envoi coupé par la fermeture de l'app ne reprend pas tout seul : on le marque à réessayer
            foreach (var u in Uploads.Where(u => u.State == "uploading")) { u.State = "failed"; u.Error = L10n.T("Interrompu"); }
        }
        catch { }
    }

    void SaveStorages() { try { File.WriteAllText(StoragesPath, JsonSerializer.Serialize(Storages, json)); } catch { } Changed?.Invoke(); }
    void SaveUploads() { try { File.WriteAllText(UploadsPath, JsonSerializer.Serialize(Uploads, json)); } catch { } Changed?.Invoke(); }

    public CloudStorage? Storage(Guid id) => Storages.FirstOrDefault(s => s.Id == id);
    public int ActiveCount => Uploads.Count(u => u.State == "uploading");

    // stockages

    public void Save(CloudStorage s, string secret)
    {
        s.SecretProtected = Dpapi.Protect(secret);
        var i = Storages.FindIndex(x => x.Id == s.Id);
        if (i >= 0) Storages[i] = s; else Storages.Add(s);
        SaveStorages();
    }

    public void Remove(CloudStorage s) { Storages.RemoveAll(x => x.Id == s.Id); SaveStorages(); }

    /// Envoie puis supprime un petit fichier : vérifie l'adresse, les identifiants et le droit d'écriture. null = OK.
    public static async Task<string?> Test(CloudStorage s, string secret)
    {
        var tmp = Path.Combine(Path.GetTempPath(), $"rafale-test-{Guid.NewGuid():N}.txt");
        try
        {
            await File.WriteAllTextAsync(tmp, "Rafale\n");
            var b = Backends.For(s, secret);
            var key = s.Key(".rafale-test.txt");
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(60));
            await b.Upload(tmp, 7, key, _ => { }, cts.Token);
            await b.Delete(key, cts.Token);
            return null;
        }
        catch (Exception e) { return Describe(e); }
        finally { try { File.Delete(tmp); } catch { } }
    }

    static string Describe(Exception e) => e switch
    {
        CloudException => e.Message,
        TaskCanceledException or OperationCanceledException => L10n.T("Le serveur ne répond pas (délai dépassé)"),
        HttpRequestException h => h.InnerException?.Message ?? h.Message,
        Renci.SshNet.Common.SshAuthenticationException or FluentFTP.Exceptions.FtpAuthenticationException => L10n.T("Identifiants refusés"),
        _ => e.InnerException?.Message ?? e.Message,
    };

    // envois

    /// Appelé à chaque téléchargement terminé : envoi vers les stockages en mode automatique.
    public void DownloadFinished(Finished f)
    {
        foreach (var s in Storages.Where(s => s.Accepts(f.Name))) Upload(f.Path, f.Name, s, s.DeleteLocal);
    }

    public void Upload(string path, string name, CloudStorage s, bool deleteLocal = false, string? folder = null)
    {
        long size = 0;
        try { size = new FileInfo(path).Length; } catch { }
        var u = new CloudUpload { Name = name, LocalPath = path, StorageId = s.Id, Key = CloudStorage.Key(folder ?? s.Folder, name), Size = size, DeleteLocalAfter = deleteLocal };
        Uploads.Insert(0, u);
        Run(u);
    }

    public void Retry(CloudUpload u) => Run(u);

    public void Forget(CloudUpload u)
    {
        if (tasks.Remove(u.Id, out var c)) c.Cancel();
        Uploads.Remove(u);
        SaveUploads();
    }

    public async Task DeleteRemote(CloudUpload u)
    {
        if (Storage(u.StorageId) is not { } s) { Forget(u); return; }
        try { await Backends.For(s).Delete(u.Key); Forget(u); }
        catch (Exception e) { Program.Notify(L10n.T("Suppression impossible"), Describe(e)); }
    }

    public string? Link(CloudUpload u)
    {
        try { return Storage(u.StorageId) is { } s ? Backends.For(s).Link(u.Key) : null; } catch { return null; }
    }

    async void Run(CloudUpload u)
    {
        u.State = "uploading"; u.Sent = 0; u.Error = null; u.Date = DateTime.Now;
        SaveUploads();
        if (Storage(u.StorageId) is not { } s) { Fail(u, L10n.T("Stockage supprimé")); return; }
        if (Directory.Exists(u.LocalPath)) { Fail(u, L10n.T("Les dossiers ne sont pas pris en charge")); return; }   // ponytail: torrents multi-fichiers, fichier par fichier si besoin
        if (!File.Exists(u.LocalPath)) { Fail(u, L10n.T("Fichier local introuvable")); return; }
        try { u.Size = new FileInfo(u.LocalPath).Length; } catch { }
        var cts = new CancellationTokenSource();
        tasks[u.Id] = cts;
        var b = Backends.For(s);
        var ui = SynchronizationContext.Current;
        long last = 0;
        try
        {
            // le réseau tourne hors du thread UI ; la progression n'est republiée qu'à chaque 0,5 %
            await Task.Run(() => b.Upload(u.LocalPath, u.Size, u.Key, sent =>
            {
                u.Sent = Math.Min(sent, u.Size);
                if (sent - Interlocked.Read(ref last) >= Math.Max(u.Size / 200, 1))
                {
                    Interlocked.Exchange(ref last, sent);
                    ui?.Post(_ => Changed?.Invoke(), null);
                }
            }, cts.Token));
            u.State = "done"; u.Sent = u.Size;
            SaveUploads();
            Program.Notify(L10n.T("Envoi terminé"), $"{u.Name} → {s.DisplayName}");
            DeleteLocalIfDone(u.LocalPath);
        }
        catch (Exception e)
        {
            if (!cts.IsCancellationRequested) Fail(u, Describe(e));
        }
        finally { tasks.Remove(u.Id); }
    }

    void Fail(CloudUpload u, string message)
    {
        u.State = "failed"; u.Error = message;
        SaveUploads();
        Program.Notify(L10n.T("Échec de l'envoi : %@", u.Name), message);
    }

    /// Supprime le fichier local quand tous ses envois (demandant la suppression) sont terminés.
    void DeleteLocalIfDone(string path)
    {
        var same = Uploads.Where(x => x.LocalPath == path).ToList();
        if (!same.Any(x => x.DeleteLocalAfter) || !same.All(x => x.State == "done")) return;
        try { File.Delete(path); } catch { }
        // dossier tampon d'un téléchargement direct vers un stockage : on le retire s'il est vide
        try
        {
            var dir = Path.GetDirectoryName(path)!;
            if (dir.StartsWith(Store.BufferRoot, StringComparison.OrdinalIgnoreCase) && !Directory.EnumerateFileSystemEntries(dir).Any())
                Directory.Delete(dir);
        }
        catch { }
    }
}
