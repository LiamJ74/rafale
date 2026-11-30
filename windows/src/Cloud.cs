using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using FluentFTP;
using Renci.SshNet;

namespace Rafale;

// MARK: - modèles

public enum StorageKind { S3, WebDav, Ftp, Sftp, Scp, KDrive }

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
    // kDrive (API Infomaniak) : le secret est le jeton d'API
    public string DriveId { get; set; } = "";
    // WebDAV : méthode d'envoi par morceaux détectée ("" = pas encore testée, voir WebDavBackend)
    public string ChunkMethod { get; set; } = "";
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
        StorageKind.Sftp => "SFTP", StorageKind.KDrive => "kDrive", _ => "SCP",
    };
    [JsonIgnore] public string DisplayName => Name != "" ? Name : Kind switch
    {
        StorageKind.S3 => Bucket,
        StorageKind.WebDav => Uri.TryCreate(Url, UriKind.Absolute, out var u) ? u.Host : Url,
        StorageKind.KDrive => "kDrive " + DriveId,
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

    /// Dossier enfant / parent d'un chemin distant (garde le « / » initial d'un chemin absolu).
    public static string ChildFolder(string folder, string name) => CleanFolder(folder == "" ? name : folder.TrimEnd('/') + "/" + name);
    public static string ParentFolder(string folder)
    {
        var f = CleanFolder(folder);
        var p = f.Contains('/') ? f[..f.LastIndexOf('/')] : "";
        return p == "" && f.StartsWith('/') ? "/" : p;
    }

    /// Ajout d'un morceau de [size] octets prévu à [base], le serveur ayant déjà [have] octets : octets à sauter.
    /// Serveur plus court que [base] = état distant perdu (404 : tout reprendre).
    public static long AppendSkip(long have, long @base, long size) =>
        have < @base ? throw Backends.Lost() : Math.Min(have - @base, size);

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
    public string? FileId { get; set; }                // kDrive : id du fichier créé (lien direct)
    [JsonIgnore] public double Progress => Size > 0 ? (double)Sent / Size : 0;
}

public sealed class CloudException(string m, int code = 0) : Exception(m)
{
    public int Code => code;
    /// État distant perdu (multipart expiré, fichier partiel absent…) : le téléchargement direct reprend tout, une fois.
    public bool NotFound => code == 404;
}

/// État de reprise d'un envoi par morceaux, persisté avec le téléchargement direct.
public sealed class Resume
{
    public string? UploadId { get; set; }       // S3 multipart en cours ; Nextcloud : dossier d'envoi ; kDrive : jeton\nhôte
    public List<string> Etags { get; set; } = []; // parties S3 déjà envoyées
    public bool Started { get; set; }           // FTP/SFTP/WebDAV : un essai a déjà écrit côté serveur
    public long Offset { get; set; }            // octets confirmés côté serveur
    public string? Method { get; set; }         // WebDAV : méthode figée au départ
    public string? FileId { get; set; }         // kDrive : id du fichier créé (lien direct)
}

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

/// [limit] : n'expose que les [limit] premiers octets (une tranche d'un gros fichier).
sealed class ProgressStream(Stream inner, Action<long> report, long limit = long.MaxValue) : Stream
{
    long read;
    int Max(int count) => (int)Math.Min(count, limit - read);
    public override int Read(byte[] buffer, int offset, int count) { var n = inner.Read(buffer, offset, Max(count)); Tick(n); return n; }
    public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default) { var n = await inner.ReadAsync(buffer[..Max(buffer.Length)], ct); Tick(n); return n; }
    public override async Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken ct) { var n = await inner.ReadAsync(buffer.AsMemory(offset, Max(count)), ct); Tick(n); return n; }
    void Tick(int n) { if (n > 0) report(read += n); }
    public override bool CanRead => true;
    public override bool CanSeek => inner.CanSeek && limit == long.MaxValue;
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
    /// Envoi par morceaux : [chunk] contient les octets [offset, offset + taille) du fichier final [key] de [total] octets,
    /// morceau n° [part] (1…). Morceaux dans l'ordre ; un morceau peut être renvoyé (reprise) ; le dernier finalise.
    /// CloudException.NotFound = état distant perdu (tout reprendre).
    Task PutChunk(string chunk, string key, int part, long offset, long total, Resume r, Action<long> progress, CancellationToken ct) =>
        throw new NotSupportedException();
    /// Abandonne un envoi par morceaux resté à moitié (parties S3 facturées, fichier partiel).
    Task Abort(string key, Resume r) => Task.CompletedTask;
    /// Sous-dossiers de [folder] (même forme que CloudStorage.Folder ; "" = racine), triés.
    Task<List<string>> Dirs(string folder, CancellationToken ct);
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
            StorageKind.KDrive => new KDriveBackend(s, sec),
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
        401 => new(L10n.T("Identifiants refusés (401)"), code),
        403 => new(Tag("Message", body) is string m ? L10n.T("Accès refusé (403) : %@", m) : L10n.T("Accès refusé (403)"), code),
        404 => new(L10n.T("Introuvable (404) : vérifie le bucket ou l'URL"), code),
        _ => new(string.Join(" : ", new[] { Tag("Code", body), Tag("Message", body) }.Where(x => x != null)) is var t && t != ""
                 ? $"{code} {t}" : L10n.T("Le serveur a répondu %@", code), code),
    };

    public static CloudException Lost() => new(L10n.T("Envoi interrompu côté serveur : à reprendre depuis le début"), 404);

    public static List<string> Sorted(IEnumerable<string> names) =>
        names.Where(n => n is not ("" or "." or "..")).Distinct().Order(StringComparer.OrdinalIgnoreCase).ToList();

    /// Copie [from] → [to] ; [progress] reçoit le total (en partant de [start]).
    public static async Task Copy(Stream from, Stream to, long start, Action<long> progress, CancellationToken ct)
    {
        var buf = new byte[256 << 10];
        int n;
        while ((n = await from.ReadAsync(buf, ct)) > 0) { await to.WriteAsync(buf.AsMemory(0, n), ct); progress(start += n); }
        await to.FlushAsync(ct);
    }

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
        var uploadId = await Create(key, ct);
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
                etags.Add(ETag(resp));
                done += n;
            }
            await Complete(key, uploadId, etags, ct);
        }
        catch
        {
            // on abandonne l'envoi pour ne pas laisser de parties facturées
            await Abort(key, new Resume { UploadId = uploadId });
            throw;
        }
    }

    static string ETag(HttpResponseMessage r) => r.Headers.ETag?.ToString() ?? (r.Headers.TryGetValues("ETag", out var e) ? e.First() : "");

    async Task<string> Create(string key, CancellationToken ct)
    {
        using var init = Request(HttpMethod.Post, Url(key, ("uploads", "")), []);
        using var resp = await Backends.Http.SendAsync(init, ct);
        return Backends.Tag("UploadId", await Backends.Check(resp, ct)) ?? throw new CloudException(L10n.T("Réponse multipart invalide"));
    }

    async Task Complete(string key, string id, List<string> etags, CancellationToken ct)
    {
        var xml = "<CompleteMultipartUpload>" + string.Concat(etags.Select((t, i) =>
            $"<Part><PartNumber>{i + 1}</PartNumber><ETag>{WebUtility.HtmlEncode(t)}</ETag></Part>")) + "</CompleteMultipartUpload>";
        using var c = Request(HttpMethod.Post, Url(key, ("uploadId", id)), Encoding.UTF8.GetBytes(xml));
        using var cr = await Backends.Http.SendAsync(c, ct);
        var body = await Backends.Check(cr, ct);
        // S3 peut répondre 200 avec une erreur dans le corps
        if (Backends.Tag("Code", body) != null) throw Backends.HttpError(500, body);
    }

    /// Un morceau = une partie multipart (≥ 5 Mio sauf la dernière : 1 Gio convient, 10 000 parties = 10 Tio).
    public async Task PutChunk(string chunk, string key, int part, long offset, long total, Resume r, Action<long> progress, CancellationToken ct)
    {
        var len = new FileInfo(chunk).Length;
        var last = offset + len >= total;
        // multipart perdu alors que les parties précédentes ne sont plus en local : tout reprendre
        var id = r.UploadId ??= part == 1 ? await Create(key, ct) : throw Backends.Lost();
        try
        {
            using var req = Request(HttpMethod.Put, Url(key, ("partNumber", $"{part}"), ("uploadId", id)));
            req.Content = new StreamContent(new ProgressStream(File.OpenRead(chunk), progress), 1 << 20);
            req.Content.Headers.ContentLength = len;
            using var resp = await Backends.Http.SendAsync(req, ct);
            await Backends.Check(resp, ct);
            while (r.Etags.Count < part) r.Etags.Add("");
            r.Etags[part - 1] = ETag(resp);
            r.Etags.RemoveRange(part, r.Etags.Count - part);
            if (last) { await Complete(key, id, r.Etags, ct); r.UploadId = null; r.Etags.Clear(); }
        }
        catch (CloudException e) when (e.NotFound && last)
        {
            // déjà assemblé (coupure juste après Complete) : le fichier final est là, entier
            using var h = Request(HttpMethod.Head, Url(key));
            using var hr = await Backends.Http.SendAsync(h, ct);
            if (hr.Content.Headers.ContentLength != total) throw;
            r.UploadId = null; r.Etags.Clear();
        }
    }

    public async Task Abort(string key, Resume r)
    {
        if (r.UploadId is not { } id) return;
        try { using var a = Request(HttpMethod.Delete, Url(key, ("uploadId", id))); using var _ = await Backends.Http.SendAsync(a); } catch { }
        r.UploadId = null; r.Etags.Clear();
    }

    // ponytail: 1re page (1000 dossiers), suivre ContinuationToken si un jour il en faut plus
    public async Task<List<string>> Dirs(string folder, CancellationToken ct)
    {
        var f = folder.Trim('/');
        var prefix = f == "" ? "" : f + "/";
        using var r = Request(HttpMethod.Get, Url("", ("delimiter", "/"), ("list-type", "2"), ("prefix", prefix)));
        using var resp = await Backends.Http.SendAsync(r, ct);
        var body = await Backends.Check(resp, ct);
        return Backends.Sorted(Regex.Matches(body, @"<CommonPrefixes>\s*<Prefix>([^<]*)</Prefix>")
            .Select(m => WebUtility.HtmlDecode(m.Groups[1].Value)).Where(p => p.StartsWith(prefix)).Select(p => p[prefix.Length..].TrimEnd('/')));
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
    public const string Nextcloud = "nextcloud";    // envoi par morceaux v2 (dossier uploads, MOVE .file)
    public const string Patch = "sabredav";         // PATCH application/x-sabredav-partialupdate
    public const string Range = "content-range";    // PUT Content-Range (Apache mod_dav)
    public const string None = "none";

    Uri Url(string key)
    {
        var b = s.Url.Trim().TrimEnd('/');
        if (!Uri.TryCreate(b + "/" + SigV4.EncodePath(key), UriKind.Absolute, out var u) || u.Host == "" || !u.Scheme.StartsWith("http"))
            throw new CloudException(L10n.T("URL WebDAV invalide"));
        return u;
    }

    /// Requête WebDAV ; [file] = corps lu depuis ce fichier ; les en-têtes « Content-* » vont sur le corps.
    async Task<(int code, string body)> Raw(string method, Uri url, (string k, string v)[]? h = null, string? file = null,
                                           Action<long>? progress = null, string? xml = null, CancellationToken ct = default)
    {
        using var r = new HttpRequestMessage(new HttpMethod(method), url);
        r.Headers.TryAddWithoutValidation("Authorization", "Basic " + Convert.ToBase64String(Encoding.UTF8.GetBytes($"{s.User}:{secret}")));
        if (file != null)
        {
            r.Content = new StreamContent(new ProgressStream(File.OpenRead(file), progress ?? (_ => { })), 1 << 20);
            r.Content.Headers.ContentLength = new FileInfo(file).Length;
        }
        else if (xml != null) r.Content = new StringContent(xml, Encoding.UTF8, "application/xml");
        foreach (var (k, v) in h ?? [])
            if (k.StartsWith("Content-")) { r.Content ??= new ByteArrayContent([]); r.Content.Headers.Remove(k); r.Content.Headers.TryAddWithoutValidation(k, v); }
            else r.Headers.TryAddWithoutValidation(k, v);
        using var resp = await Backends.Http.SendAsync(r, ct);
        return ((int)resp.StatusCode, await resp.Content.ReadAsStringAsync(ct));
    }

    async Task<string> Call(string method, Uri url, (string, string)[]? h = null, string? file = null, Action<long>? progress = null, CancellationToken ct = default)
    {
        var (code, body) = await Raw(method, url, h, file, progress, ct: ct);
        if (code is < 200 or > 299) throw Backends.HttpError(code, body);
        return body;
    }

    /// Crée les dossiers manquants un par un (405 = existe déjà : le PUT dira s'il y a vraiment un souci).
    async Task MkDirs(string key, CancellationToken ct)
    {
        var dirs = key.Split('/')[..^1];
        for (int i = 0; i < dirs.Length; i++)
        {
            try { await Raw("MKCOL", Url(string.Join("/", dirs[..(i + 1)]) + "/"), ct: ct); }
            catch (OperationCanceledException) { throw; }
            catch { }
        }
    }

    public async Task Upload(string file, long size, string key, Action<long> progress, CancellationToken ct)
    {
        await MkDirs(key, ct);
        await Call("PUT", Url(key), file: file, progress: progress, ct: ct);
    }

    /// Dossier d'envoi Nextcloud/ownCloud : …/remote.php/dav/uploads/<utilisateur>/<id>.
    Uri UploadDir(string id, string tail = "")
    {
        var b = s.Url.Trim().TrimEnd('/');
        var i = b.IndexOf("/remote.php/dav", StringComparison.Ordinal);
        if (i < 0) throw new CloudException(L10n.T("URL WebDAV invalide"));
        // utilisateur de l'URL (…/files/<id>/…) : peut différer de l'identifiant de connexion (e-mail)
        var rest = b[i..];
        var user = rest.StartsWith("/remote.php/dav/files/") ? rest["/remote.php/dav/files/".Length..].Split('/')[0] : SigV4.Encode(s.User);
        return new Uri(b[..i] + $"/remote.php/dav/uploads/{user}/{id}{tail}");
    }

    public async Task PutChunk(string chunk, string key, int part, long offset, long total, Resume r, Action<long> progress, CancellationToken ct)
    {
        var len = new FileInfo(chunk).Length;
        var last = offset + len >= total;
        if (part == 1) await MkDirs(key, ct);
        r.Started = true;
        switch (r.Method ?? s.ChunkMethod)
        {
            case Nextcloud:
                (string, string)[] dest = [("Destination", Url(key).AbsoluteUri), ("OC-Total-Length", $"{total}")];
                var id = r.UploadId ?? (part == 1 ? "rafale-" + Guid.NewGuid() : throw Backends.Lost());
                if (r.UploadId == null) { await Call("MKCOL", UploadDir(id), dest, ct: ct); r.UploadId = id; }
                // morceau renvoyé = écrasé ; dossier disparu (expiré) = 404 → tout reprendre
                await Call("PUT", UploadDir(id, $"/{part:00000}"), dest, chunk, progress, ct);
                if (last) { await Call("MOVE", UploadDir(id, "/.file"), dest, ct: ct); r.UploadId = null; }
                break;
            // 1er morceau : PUT simple (crée / tronque) ; les suivants écrivent à leur position exacte (renvoi idempotent)
            case Patch when part > 1:
                await Call("PATCH", Url(key), [("Content-Type", "application/x-sabredav-partialupdate"), ("X-Update-Range", $"bytes={offset}-{offset + len - 1}")], chunk, progress, ct);
                break;
            case Range when part > 1:
                await Call("PUT", Url(key), [("Content-Range", $"bytes {offset}-{offset + len - 1}/*")], chunk, progress, ct);
                break;
            case Patch or Range:
                await Call("PUT", Url(key), file: chunk, progress: progress, ct: ct);
                break;
            default: throw new NotSupportedException();
        }
    }

    public async Task Abort(string key, Resume r)
    {
        if (!r.Started) return;
        try { if ((r.Method ?? s.ChunkMethod) == Nextcloud && r.UploadId is { } id) await Raw("DELETE", UploadDir(id, "/")); } catch { }
        try { await Delete(key); } catch { }
        r.UploadId = null;
    }

    /// Taille distante : PROPFIND Depth 0, sinon HEAD.
    async Task<long?> Size(string key, CancellationToken ct)
    {
        var (code, body) = await Raw("PROPFIND", Url(key), [("Depth", "0")], xml: """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:getcontentlength/></d:prop></d:propfind>""", ct: ct);
        if (code == 207 && Regex.Match(body, @"<(?:[\w-]+:)?getcontentlength[^>]*>\s*(\d+)\s*<") is { Success: true } m) return long.Parse(m.Groups[1].Value);
        using var h = new HttpRequestMessage(HttpMethod.Head, Url(key));
        h.Headers.TryAddWithoutValidation("Authorization", "Basic " + Convert.ToBase64String(Encoding.UTF8.GetBytes($"{s.User}:{secret}")));
        using var hr = await Backends.Http.SendAsync(h, ct);
        return hr.IsSuccessStatusCode ? hr.Content.Headers.ContentLength : null;
    }

    /// Méthode d'envoi par morceaux de ce serveur, VÉRIFIÉE : un petit fichier envoyé en 2 morceaux doit arriver entier
    /// (taille et contenu). Essais dans l'ordre Nextcloud/ownCloud, SabreDAV PATCH, PUT Content-Range ; sinon None.
    public async Task<string> DetectChunking(CancellationToken ct)
    {
        var key = s.Key(".rafale-chunk-test.bin");
        var methods = s.Url.Contains("/remote.php/dav") ? new[] { Nextcloud, Patch, Range } : [Patch, Range];
        foreach (var m in methods)
        {
            // Nextcloud : morceaux de 5 Mo minimum (sauf le dernier)
            var a = Enumerable.Range(0, m == Nextcloud ? 5 << 20 : 7).Select(i => (byte)('a' + i % 26)).ToArray();
            var b = "rafale"u8.ToArray();
            var f1 = Path.Combine(Path.GetTempPath(), $"rafale-chunk1-{Guid.NewGuid():N}");
            var f2 = Path.Combine(Path.GetTempPath(), $"rafale-chunk2-{Guid.NewGuid():N}");
            await File.WriteAllBytesAsync(f1, a, ct); await File.WriteAllBytesAsync(f2, b, ct);
            var r = new Resume { Method = m };
            bool good;
            try
            {
                await PutChunk(f1, key, 1, 0, a.Length + b.Length, r, _ => { }, ct);
                await PutChunk(f2, key, 2, a.Length, a.Length + b.Length, r, _ => { }, ct);
                good = await Size(key, ct) == a.Length + b.Length && await Call("GET", Url(key), ct: ct) == Encoding.ASCII.GetString([.. a, .. b]);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
            catch { good = false; }
            finally { try { File.Delete(f1); File.Delete(f2); } catch { } }
            await Abort(key, r);
            if (good) return m;
        }
        return None;
    }

    public async Task Delete(string key, CancellationToken ct = default)
    {
        var (code, body) = await Raw("DELETE", Url(key), ct: ct);
        if (code is (< 200 or > 299) and not 404) throw Backends.HttpError(code, body);
    }

    /// Lien direct (il faut les identifiants WebDAV pour l'ouvrir).
    public string Link(string key) => Url(key).AbsoluteUri;

    public async Task<List<string>> Dirs(string folder, CancellationToken ct)
    {
        var f = folder.Trim('/');
        var u = new Uri(Url(f).AbsoluteUri.TrimEnd('/') + "/");
        var (code, body) = await Raw("PROPFIND", u, [("Depth", "1")], xml: """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>""", ct: ct);
        if (code != 207) throw Backends.HttpError(code, body);
        var self = Uri.UnescapeDataString(u.AbsolutePath).TrimEnd('/');
        return Backends.Sorted(Regex.Split(body, @"<(?:[\w-]+:)?response\b").Skip(1)
            .Where(x => Regex.IsMatch(x, @"<(?:[\w-]+:)?collection\b"))
            .Select(x => Regex.Match(x, @"<(?:[\w-]+:)?href[^>]*>([^<]*)<")).Where(m => m.Success)
            .Select(m => Uri.UnescapeDataString(new Uri(u, WebUtility.HtmlDecode(m.Groups[1].Value).Trim()).AbsolutePath).TrimEnd('/'))
            .Where(p => p != self && p != "").Select(p => p[(p.LastIndexOf('/') + 1)..]));
    }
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

    /// Écrit le morceau à la position [offset] de [key] : reprend après ce que le serveur a déjà (APPE), sinon écrase (STOR).
    public async Task PutChunk(string chunk, string key, int part, long offset, long total, Resume r, Action<long> progress, CancellationToken ct)
    {
        using var c = await Connect(ct);
        if (key.Contains('/')) await c.CreateDirectory(key[..key.LastIndexOf('/')], true, ct);
        var size = new FileInfo(chunk).Length;
        // reprise : seulement si un essai précédent a déjà écrit ce fichier (sinon on écrase)
        var have = r.Started || offset > 0 ? Math.Max(0, await c.GetFileSize(key, 0, ct)) : 0;
        var off = offset == 0 && have > size ? 0 : CloudStorage.AppendSkip(have, offset, size);
        if (off == size && size > 0) { progress(size); return; }
        r.Started = true;
        await using (var fs = File.OpenRead(chunk))
        await using (var w = offset + off > 0 ? await c.OpenAppend(key, FtpDataType.Binary, false, ct) : await c.OpenWrite(key, FtpDataType.Binary, false, ct))
        {
            fs.Position = off;
            await Backends.Copy(fs, w, off, progress, ct);
        }
        var reply = await c.GetReply(ct);
        if (!reply.Success) throw new CloudException(reply.ErrorMessage is { Length: > 0 } e ? e : L10n.T("Le serveur a refusé le fichier"));
    }

    public async Task Abort(string key, Resume r) { if (r.Started) try { await Delete(key); } catch { } }

    public async Task<List<string>> Dirs(string folder, CancellationToken ct)
    {
        using var c = await Connect(ct);
        return Backends.Sorted((await c.GetListing(folder, ct)).Where(i => i.Type == FtpObjectType.Directory).Select(i => i.Name));
    }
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
            MkDirs(c, dir);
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

    static void MkDirs(SftpClient c, string dir)
    {
        var acc = dir.StartsWith('/') ? "/" : "";
        foreach (var part in dir.Split('/', StringSplitOptions.RemoveEmptyEntries))
        {
            acc = acc is "" or "/" ? acc + part : acc + "/" + part;
            if (!c.Exists(acc)) c.CreateDirectory(acc);
        }
    }

    /// SFTP seulement (SCP ne sait pas écrire à une position : Cloud.ChunkLabel l'exclut).
    public Task PutChunk(string chunk, string key, int part, long offset, long total, Resume r, Action<long> progress, CancellationToken ct) => Task.Run(async () =>
    {
        using var c = Open(new SftpClient(Info()));
        using var reg = ct.Register(() => { try { c.Disconnect(); } catch { } });
        if (key.Contains('/')) MkDirs(c, key[..key.LastIndexOf('/')]);
        var size = new FileInfo(chunk).Length;
        // reprise : après ce que le serveur a déjà (seulement si un essai précédent a écrit), sinon on écrase
        var have = r.Started || offset > 0 ? (c.Exists(key) ? c.GetAttributes(key).Size : 0) : 0;
        var off = offset == 0 && have > size ? 0 : CloudStorage.AppendSkip(have, offset, size);
        if (off == size && size > 0) { progress(size); return; }
        r.Started = true;
        using var fs = File.OpenRead(chunk);
        fs.Position = off;
        using var w = c.Open(key, offset + off > 0 ? FileMode.Open : FileMode.Create, FileAccess.Write);
        w.Position = offset + off;
        await Backends.Copy(fs, w, off, progress, ct);
    }, ct);

    public async Task Abort(string key, Resume r) { if (r.Started) try { await Delete(key); } catch { } }

    public Task<List<string>> Dirs(string folder, CancellationToken ct) => Task.Run(() =>
    {
        var f = folder == "" ? "." : folder;
        if (s.Kind == StorageKind.Sftp)
        {
            using var c = Open(new SftpClient(Info()));
            return Backends.Sorted(c.ListDirectory(f).Where(x => x.IsDirectory).Select(x => x.Name));
        }
        // SCP : il faut un shell (ls)
        using var ssh = Open(new SshClient(Info()));
        var r = ssh.RunCommand("ls -1Ap " + Quote(f));
        if (r.ExitStatus != 0) throw new CloudException(r.Error.Trim());
        return Backends.Sorted(r.Result.Split('\n').Where(l => l.EndsWith('/')).Select(l => l.TrimEnd('/')));
    }, ct);
}

// MARK: - kDrive (API Infomaniak)

/// kDrive via l'API officielle (jeton personnel, portée « kDrive »). Envoi par sessions : morceaux de [chunk] octets,
/// numérotés sur tout le fichier ; la session vit 4 h au plus (au-delà : NotFound, le téléchargement direct reprend tout une fois).
/// Les chemins sont relatifs à la racine du drive (dossier n° 1) ; les dossiers manquants sont créés par l'API.
sealed class KDriveBackend(CloudStorage s, string token, string api = "https://api.infomaniak.com", long chunk = KDriveBackend.Chunk) : ICloudBackend
{
    public const long Chunk = 256L << 20;   // Chunked.Size en est un multiple ; limite API : 1 Go par morceau
    const long Root = 1;

    string Drive => s.DriveId.Trim() is { Length: > 0 } d && d.All(char.IsAsciiDigit) ? d : throw new CloudException(L10n.T("ID du drive invalide"));
    static string Enc(string v) => Uri.EscapeDataString(v);
    static string DirOf(string key) => key.Contains('/') ? key[..key.LastIndexOf('/')].Trim('/') : "";
    static string NameOf(string key) => key[(key.LastIndexOf('/') + 1)..];

    /// Appel JSON : erreur HTTP ou {"result":"error"} → CloudException ; renvoie « data ».
    async Task<JsonNode?> Call(HttpMethod m, string url, JsonObject? json = null, string? file = null, long off = 0, long len = 0,
                               Action<long>? progress = null, CancellationToken ct = default)
    {
        using var r = new HttpRequestMessage(m, url);
        r.Headers.TryAddWithoutValidation("Authorization", "Bearer " + token.Trim());
        if (json != null) r.Content = new StringContent(json.ToJsonString(), Encoding.UTF8, "application/json");
        else if (file != null)
        {
            var fs = File.OpenRead(file);
            fs.Position = off;
            r.Content = new StreamContent(new ProgressStream(fs, progress ?? (_ => { }), len), 1 << 20);
            r.Content.Headers.ContentLength = len;
            r.Content.Headers.ContentType = new("application/octet-stream");
        }
        else if (m == HttpMethod.Post) r.Content = new ByteArrayContent([]);
        using var resp = await Backends.Http.SendAsync(r, ct);
        var body = await resp.Content.ReadAsStringAsync(ct);
        JsonObject? o = null;
        try { o = JsonNode.Parse(body) as JsonObject; } catch { }
        var code = (int)resp.StatusCode;
        if (resp.IsSuccessStatusCode && (string?)o?["result"] != "error") return o?["data"];
        var ec = (string?)o?["error"]?["code"] ?? "";
        var desc = string.Join(" : ", new[] { ec, (string?)o?["error"]?["description"] ?? "" }.Where(x => x != ""));
        throw code switch
        {
            401 => new CloudException(L10n.T("Identifiants refusés (401)"), 401),
            403 => new CloudException(L10n.T("Accès refusé (403) : %@", desc), 403),
            _ when code == 404 || ec.Contains("not_found") || ec.Contains("session") => new CloudException(desc != "" ? desc : L10n.T("Introuvable (404) : vérifie le bucket ou l'URL"), 404),
            _ => new CloudException(desc != "" ? $"{code} {desc}" : L10n.T("Le serveur a répondu %@", code), code),
        };
    }

    public async Task Upload(string file, long size, string key, Action<long> progress, CancellationToken ct)
    {
        if (size > chunk) { await PutChunk(file, key, 1, 0, size, new Resume(), progress, ct); return; }
        // petit fichier : envoi en une requête (recommandé par Infomaniak sous 100 Mo)
        var q = $"directory_id={Root}" + (DirOf(key) is { Length: > 0 } d ? $"&directory_path={Enc(d)}" : "")
              + $"&file_name={Enc(NameOf(key))}&total_size={size}&conflict=version";
        FileId = IdOfData(await Call(HttpMethod.Post, $"{api}/3/drive/{Drive}/upload?{q}", file: file, len: size, progress: progress, ct: ct));
    }

    /// Id du fichier créé par le dernier envoi (lien direct), null si inconnu.
    public string? FileId { get; private set; }

    /// Réponse de /upload (data = fichier) ou de /finish (data.file) → id du fichier.
    static string? IdOfData(JsonNode? d) =>
        ((d as JsonObject)?["file"] as JsonObject ?? d as JsonObject)?["id"] is JsonValue v && v.TryGetValue<long>(out var id) && id > 0 ? $"{id}" : null;

    /// Un appel = un morceau de Chunked.Size (ou le fichier entier), découpé en morceaux kDrive numérotés globalement.
    public async Task PutChunk(string file, string key, int part, long offset, long total, Resume r, Action<long> progress, CancellationToken ct)
    {
        var len = new FileInfo(file).Length;
        if (part == 1 || r.UploadId == null)
        {
            if (part != 1) throw Backends.Lost();
            if (r.UploadId != null) await Abort(key, r);
            var body = new JsonObject { ["conflict"] = "version", ["directory_id"] = Root };
            if (DirOf(key) is { Length: > 0 } d) body["directory_path"] = d;
            body["file_name"] = NameOf(key);
            body["total_size"] = total;
            body["total_chunks"] = Math.Max(1, (total + chunk - 1) / chunk);
            var data = await Call(HttpMethod.Post, $"{api}/3/drive/{Drive}/upload/session/start", body, ct: ct) as JsonObject
                ?? throw new CloudException(L10n.T("Réponse multipart invalide"));
            r.UploadId = (string?)data["token"] + "\n" + ((string?)data["upload_url"] is { Length: > 0 } u ? u : api).TrimEnd('/');
            r.Started = true;
        }
        var parts = r.UploadId.Split('\n');
        var (tok, host) = (parts[0], parts.Length > 1 ? parts[1] : api);
        long sent = 0;
        do
        {
            var n = Math.Min(chunk, len - sent);
            var number = (offset + sent) / chunk + 1;
            var b = sent;
            await Call(HttpMethod.Post, $"{host}/3/drive/{Drive}/upload/session/{tok}/chunk?chunk_number={number}&chunk_size={n}",
                file: file, off: sent, len: n, progress: x => progress(b + x), ct: ct);
            sent += n;
        } while (sent < len);
        if (offset + len >= total)
        {
            r.FileId = FileId = IdOfData(await Call(HttpMethod.Post, $"{api}/3/drive/{Drive}/upload/session/{tok}/finish", new JsonObject(), ct: ct));
            r.UploadId = null;
        }
    }

    public async Task Abort(string key, Resume r)
    {
        if (r.UploadId?.Split('\n')[0] is not { } tok) return;
        try { await Call(HttpMethod.Delete, $"{api}/2/drive/{Drive}/upload/session/{tok}"); } catch { }
        r.UploadId = null;
    }

    /// Identifiant du fichier/dossier [path] (relatif à la racine), null s'il n'existe pas.
    async Task<long?> IdOf(string path, CancellationToken ct)
    {
        long id = Root;
        foreach (var name in path.Trim('/').Split('/', StringSplitOptions.RemoveEmptyEntries))
        {
            JsonNode? d;
            try { d = await Call(HttpMethod.Get, $"{api}/3/drive/{Drive}/files/{id}/name?name={Enc(name)}", ct: ct); }
            catch (CloudException e) when (e.NotFound) { return null; }
            if ((d?["id"]?.GetValue<long>() ?? 0) is var x && x <= 0) return null;
            id = x;
        }
        return id;
    }

    public async Task Delete(string key, CancellationToken ct = default)
    {
        if (await IdOf(key, ct) is not { } id) return;
        await Call(HttpMethod.Delete, $"{api}/2/drive/{Drive}/files/{id}", ct: ct);   // vers la corbeille kDrive
    }

    /// Pas d'appel réseau ici (appelé depuis l'UI) : lien vers le drive ; vers le fichier avec son id gardé à la fin de l'envoi.
    public string Link(string key) => $"https://ksuite.infomaniak.com/kdrive/app/drive/{Drive}";
    public string Link(string key, string? fileId) => fileId != null ? $"{Link(key)}/redirect/{fileId}" : Link(key);

    // ponytail: 1000 premiers éléments du dossier, paginer (cursor) si besoin
    public async Task<List<string>> Dirs(string folder, CancellationToken ct)
    {
        var id = await IdOf(folder, ct) ?? throw new CloudException(L10n.T("Introuvable (404) : vérifie le bucket ou l'URL"), 404);
        var arr = await Call(HttpMethod.Get, $"{api}/3/drive/{Drive}/files/{id}/files?limit=1000", ct: ct) as JsonArray ?? [];
        return Backends.Sorted(arr.OfType<JsonObject>().Where(o => (string?)o["type"] == "dir").Select(o => (string?)o["name"] ?? ""));
    }
}

// MARK: - file d'envois (thread UI)

sealed class Cloud
{
    // avant Shared : les initialiseurs statiques s'exécutent dans l'ordre du texte (sinon le constructeur lit avec json = null)
    static readonly JsonSerializerOptions json = new() { WriteIndented = true, Converters = { new JsonStringEnumConverter() } };
    public static readonly Cloud Shared = new();
    /// Au-delà : envoi S3 multipart. ponytail: seuil fixe, à exposer en réglage si un fournisseur limite plus bas.
    public const long MultipartThreshold = 100L << 20;

    public List<CloudStorage> Storages { get; private set; } = [];
    public List<CloudUpload> Uploads { get; private set; } = [];
    public event Action? Changed;
    readonly Dictionary<Guid, CancellationTokenSource> tasks = [];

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
            // WebDAV : méthode d'envoi par morceaux mémorisée avec le stockage (à l'enregistrement)
            if (b is WebDavBackend w) s.ChunkMethod = await w.DetectChunking(cts.Token);
            return null;
        }
        catch (Exception e) { return Describe(e); }
        finally { try { File.Delete(tmp); } catch { } }
    }

    public static string Describe(Exception e) => e switch
    {
        CloudException => e.Message,
        TaskCanceledException or OperationCanceledException => L10n.T("Le serveur ne répond pas (délai dépassé)"),
        HttpRequestException h => h.InnerException?.Message ?? h.Message,
        Renci.SshNet.Common.SshAuthenticationException or FluentFTP.Exceptions.FtpAuthenticationException => L10n.T("Identifiants refusés"),
        _ => e.InnerException?.Message ?? e.Message,
    };

    // téléchargement direct par morceaux (piloté par Store)

    /// Envoi par morceaux de ce stockage (null = pas pris en charge : copie complète via aria2).
    public static string? ChunkLabel(CloudStorage s) => s.Kind switch
    {
        StorageKind.S3 => "S3 multipart", StorageKind.Ftp => "FTP APPE", StorageKind.Sftp => "SFTP", StorageKind.KDrive => "kDrive (sessions)",
        StorageKind.WebDav => s.ChunkMethod switch
        {
            WebDavBackend.Nextcloud => "Nextcloud/ownCloud", WebDavBackend.Patch => "SabreDAV PATCH", WebDavBackend.Range => "PUT Content-Range", _ => null,
        },
        _ => null,
    };

    /// Le stockage accepte-t-il l'envoi par morceaux ? WebDAV jamais testé : détection maintenant, mémorisée.
    public async Task<bool> Chunkable(CloudStorage s)
    {
        if (s.Kind == StorageKind.WebDav && s.ChunkMethod == "")
        {
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(60));
            try { s.ChunkMethod = await new WebDavBackend(s, s.Secret).DetectChunking(cts.Token); } catch { return false; }
            SaveStorages();
        }
        return ChunkLabel(s) != null;
    }

    /// Sous-dossiers distants de [folder] (navigateur de dossiers ; [secret] : stockage pas encore enregistré).
    public static async Task<List<string>> Dirs(CloudStorage s, string folder, string secret)
    {
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(30));
        return await Backends.For(s, secret).Dirs(CloudStorage.CleanFolder(folder), cts.Token);
    }

    /// Téléchargement direct terminé : l'envoi apparaît comme réussi (lien, suppression distante).
    public void DirectDone(string name, CloudStorage s, string key, long size, string? fileId = null)
    {
        Uploads.Insert(0, new CloudUpload { Name = name, StorageId = s.Id, Key = key, Size = size, Sent = size, State = "done", FileId = fileId });
        SaveUploads();
        Program.Notify(L10n.T("Envoi terminé"), $"{name} → {s.DisplayName}");
    }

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
        try { return Storage(u.StorageId) is { } s ? (Backends.For(s) is var b && b is KDriveBackend k ? k.Link(u.Key, u.FileId) : b.Link(u.Key)) : null; } catch { return null; }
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
            u.State = "done"; u.Sent = u.Size; u.FileId = (b as KDriveBackend)?.FileId;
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

// MARK: - téléchargement direct par morceaux

/// Téléchargement direct vers un stockage, morceau par morceau (persisté dans chunked.json pour la reprise).
public sealed class ChunkJob
{
    public Guid Id { get; set; } = Guid.NewGuid();
    public string Url { get; set; } = "";
    public string Name { get; set; } = "";
    public List<string> Headers { get; set; } = [];      // « Nom: valeur » (cookies, referer, user-agent)
    public Guid StorageId { get; set; }
    public string Key { get; set; } = "";
    public long Total { get; set; }
    public int Connections { get; set; } = 8;
    public Resume Resume { get; set; } = new();
    public string Status { get; set; } = "active";      // active | paused | error
    public string? Error { get; set; }
    /// Octets reçus (morceaux confirmés + morceau en cours), mis à jour par les connexions.
    [JsonIgnore] public long Done;
}

/// Pour chaque morceau de [Size] à partir du premier non confirmé : téléchargement (plages HTTP, connexions parallèles),
/// envoi au stockage, effacement local. Ainsi il ne faut jamais plus d'un morceau d'espace libre (Android : Engine.chunked).
static class Chunked
{
    public const long Size = 1L << 30;

    static HttpRequestMessage Get(string url, IEnumerable<string> headers, long from, long to)
    {
        var r = new HttpRequestMessage(HttpMethod.Get, url);
        foreach (var h in headers) if (h.Split(':', 2) is [var k, var v]) r.Headers.TryAddWithoutValidation(k.Trim(), v.Trim());
        r.Headers.Range = new System.Net.Http.Headers.RangeHeaderValue(from, to);
        return r;
    }

    /// Taille, prise en charge des plages et nom proposé par le serveur (Content-Disposition, sinon URL finale après redirections).
    public static async Task<(long total, bool ranges, string? name)> Probe(string url, IEnumerable<string> headers, CancellationToken ct)
    {
        using var r = Get(url, headers, 0, 0);
        using var resp = await Backends.Http.SendAsync(r, HttpCompletionOption.ResponseHeadersRead, ct);
        if (!resp.IsSuccessStatusCode) return (-1, false, null);
        var total = resp.Content.Headers.ContentRange?.Length;
        var cd = resp.Content.Headers.ContentDisposition;
        var name = (cd?.FileNameStar ?? cd?.FileName)?.Trim('"');
        if (string.IsNullOrEmpty(name) && resp.RequestMessage?.RequestUri is { } u) name = Uri.UnescapeDataString(Path.GetFileName(u.AbsolutePath));
        return (total ?? resp.Content.Headers.ContentLength ?? -1, resp.StatusCode == HttpStatusCode.PartialContent && total != null, name is { Length: > 0 } ? name : null);
    }

    /// Échec immédiat si le disque de [path] ne peut pas recevoir [bytes].
    public static void NeedSpace(string path, long bytes)
    {
        var free = new DriveInfo(Path.GetPathRoot(Path.GetFullPath(path))!).AvailableFreeSpace;
        if (free < bytes) throw new CloudException(L10n.T("Espace insuffisant : il faut %@ de libre (%@ disponibles)", Fmt.Bytes(bytes), Fmt.Bytes(free)));
    }

    static bool Transient(Exception x) => x switch
    {
        CloudException c => c.Code is not (>= 400 and < 500) || c.Code is 404 or 408 or 429,
        NotSupportedException or Renci.SshNet.Common.SshAuthenticationException or FluentFTP.Exceptions.FtpAuthenticationException => false,
        _ => true,
    };

    public static async Task Run(ChunkJob j, ICloudBackend b, string file, Action save, CancellationToken ct, long size = Size)
    {
        var r = j.Resume;
        var reset = false;
        Directory.CreateDirectory(Path.GetDirectoryName(file)!);
        while (r.Offset < j.Total)
        {
            var a = r.Offset;
            var e = Math.Min(j.Total, a + size) - 1;
            var part = (int)(a / size) + 1;
            Interlocked.Exchange(ref j.Done, a);
            NeedSpace(file, e - a + 1 - (File.Exists(file) ? new FileInfo(file).Length : 0));
            await Fetch(j, a, e, file, ct);
            var restart = false;
            for (int attempt = 0; ; )
            {
                try { await b.PutChunk(file, j.Key, part, a, j.Total, r, _ => { }, ct); break; }
                catch (Exception x) when (!ct.IsCancellationRequested)
                {
                    // état distant perdu (multipart expiré, fichier partiel effacé) : on recommence tout, une fois
                    if (x is CloudException { NotFound: true } && a > 0 && !reset)
                    {
                        reset = restart = true;
                        r.Offset = 0; r.UploadId = null; r.Etags.Clear(); r.Started = false;
                        break;
                    }
                    if (!Transient(x) || ++attempt > 3) throw;
                    await Task.Delay(5000 << (2 * (attempt - 1)), ct);   // 5 s, 20 s, 80 s
                }
            }
            if (!restart) r.Offset = e + 1;
            save();
            File.Delete(file);
        }
        Interlocked.Exchange(ref j.Done, j.Total);
        try { Directory.Delete(Path.GetDirectoryName(file)!); } catch { }
    }

    /// Télécharge [from, to] (inclus) dans [file] (octet [from] en position 0), une connexion par tranche.
    /// ponytail: un morceau interrompu (pause, fermeture) est retéléchargé en entier, 1 Gio au plus ; la limite de vitesse d'aria2 ne s'applique pas ici.
    static async Task Fetch(ChunkJob j, long from, long to, string file, CancellationToken ct)
    {
        await using (var f = new FileStream(file, FileMode.Create, FileAccess.Write, FileShare.ReadWrite)) f.SetLength(to - from + 1);
        var n = Math.Clamp(j.Connections, 1, 16);
        var step = Math.Max(1L << 20, (to - from + n) / n);
        var parts = new List<Task>();
        for (var a = from; a <= to; a += step) parts.Add(Segment(j, a, Math.Min(to, a + step - 1), from, file, ct));
        await Task.WhenAll(parts);
    }

    static async Task Segment(ChunkJob j, long pos, long end, long shift, string file, CancellationToken ct)
    {
        for (int attempt = 0; pos <= end; )
        {
            try
            {
                using var idle = CancellationTokenSource.CreateLinkedTokenSource(ct);
                idle.CancelAfter(TimeSpan.FromSeconds(60));
                using var r = Get(j.Url, j.Headers, pos, end);
                using var resp = await Backends.Http.SendAsync(r, HttpCompletionOption.ResponseHeadersRead, idle.Token);
                if (resp.StatusCode != HttpStatusCode.PartialContent)
                    throw new HttpRequestException(L10n.T("Le serveur a répondu %@", (int)resp.StatusCode), null, resp.StatusCode);
                await using var inp = await resp.Content.ReadAsStreamAsync(idle.Token);
                await using var f = new FileStream(file, FileMode.Open, FileAccess.Write, FileShare.ReadWrite);
                f.Position = pos - shift;
                var buf = new byte[64 << 10];
                while (pos <= end)
                {
                    idle.CancelAfter(TimeSpan.FromSeconds(60));   // connexion muette 60 s : on la recommence
                    var k = await inp.ReadAsync(buf.AsMemory(0, (int)Math.Min(buf.Length, end - pos + 1)), idle.Token);
                    if (k <= 0) throw new IOException(L10n.T("Le serveur ne répond pas (délai dépassé)"));
                    await f.WriteAsync(buf.AsMemory(0, k), ct);
                    pos += k;
                    Interlocked.Add(ref j.Done, k);
                    attempt = 0;
                }
            }
            catch (Exception e) when (!ct.IsCancellationRequested)
            {
                // 4xx (sauf 408/429) ou réponse sans plage : inutile d'insister
                var code = (e as HttpRequestException)?.StatusCode is { } sc ? (int)sc : 0;
                if (code is 200 or (>= 400 and < 500 and not 408 and not 429) || ++attempt > 5) throw;
                await Task.Delay(2000 * attempt, ct);
            }
        }
    }
}
