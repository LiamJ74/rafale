using System;
using System.Collections.Generic;
using System.Globalization;
using System.Linq;
using System.Security.Cryptography;
using System.Text;

namespace Rafale;

/// Signature AWS SigV4 (S3) écrite à la main, comme SigV4 de la version Mac.
public sealed class SigV4(string accessKey, string secret, string region, string service = "s3")
{
    /// Encodage URI strict d'AWS (tout sauf A-Z a-z 0-9 - . _ ~), UTF-8.
    public static string Encode(string s)
    {
        var sb = new StringBuilder();
        foreach (var b in Encoding.UTF8.GetBytes(s))
        {
            var c = (char)b;
            if (c is >= 'A' and <= 'Z' or >= 'a' and <= 'z' or >= '0' and <= '9' or '-' or '.' or '_' or '~') sb.Append(c);
            else sb.Append('%').Append(b.ToString("X2"));
        }
        return sb.ToString();
    }

    /// Idem mais garde les « / » d'une clé S3.
    public static string EncodePath(string s) => string.Join("/", s.Split('/').Select(Encode));

    public static string Hex(byte[] d) => Convert.ToHexStringLower(d);
    public static string Sha256Hex(byte[] d) => Hex(SHA256.HashData(d));
    public const string EmptySha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    static (string full, string day) Stamps(DateTime utc)
    {
        var full = utc.ToString("yyyyMMdd'T'HHmmss'Z'", CultureInfo.InvariantCulture);
        return (full, full[..8]);
    }

    static string HostHeader(Uri u) => u.IsDefaultPort ? u.Host : $"{u.Host}:{u.Port}";

    /// Requête canonique : paramètres décodés puis ré-encodés strictement, triés par clé puis valeur.
    static string CanonicalQuery(IEnumerable<(string k, string v)> items) =>
        string.Join("&", items.Select(p => (k: Encode(p.k), v: Encode(p.v)))
            .OrderBy(p => p.k, StringComparer.Ordinal).ThenBy(p => p.v, StringComparer.Ordinal)
            .Select(p => p.k + "=" + p.v));

    static List<(string, string)> QueryItems(Uri u) =>
        u.Query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries)
            .Select(kv => kv.Split('=', 2))
            .Select(kv => (Uri.UnescapeDataString(kv[0]), kv.Length > 1 ? Uri.UnescapeDataString(kv[1]) : ""))
            .ToList();

    (string sig, string signed) Signature(string method, Uri url, IEnumerable<(string, string)> query,
        Dictionary<string, string> headers, string payload, string full, string day)
    {
        var h = headers.ToDictionary(kv => kv.Key.ToLowerInvariant(), kv => kv.Value.Trim());
        h["host"] = HostHeader(url);
        var names = h.Keys.OrderBy(k => k, StringComparer.Ordinal).ToList();
        var signedNames = string.Join(";", names);
        var path = url.AbsolutePath;   // déjà encodé (on construit les URL avec EncodePath)
        var canonical = string.Join("\n", method, path == "" ? "/" : path, CanonicalQuery(query),
            string.Concat(names.Select(n => $"{n}:{h[n]}\n")), signedNames, payload);
        var scope = $"{day}/{region}/{service}/aws4_request";
        var toSign = string.Join("\n", "AWS4-HMAC-SHA256", full, scope, Sha256Hex(Encoding.UTF8.GetBytes(canonical)));
        var k = Encoding.UTF8.GetBytes("AWS4" + secret);
        foreach (var part in new[] { day, region, service, "aws4_request" }) k = HMACSHA256.HashData(k, Encoding.UTF8.GetBytes(part));
        return (Hex(HMACSHA256.HashData(k, Encoding.UTF8.GetBytes(toSign))), signedNames);
    }

    /// En-têtes à poser sur la requête (les vôtres + x-amz-date + x-amz-content-sha256 + Authorization).
    public Dictionary<string, string> Sign(string method, Uri url, Dictionary<string, string>? headers = null,
        string payload = "UNSIGNED-PAYLOAD", DateTime? date = null)
    {
        var (full, day) = Stamps(date ?? DateTime.UtcNow);
        var h = new Dictionary<string, string>(headers ?? []);
        h.TryAdd("x-amz-content-sha256", payload);
        h["x-amz-date"] = full;
        var (sig, signedNames) = Signature(method, url, QueryItems(url), h, payload, full, day);
        h["Authorization"] = $"AWS4-HMAC-SHA256 Credential={accessKey}/{day}/{region}/{service}/aws4_request, SignedHeaders={signedNames}, Signature={sig}";
        return h;
    }

    /// URL pré-signée (GET, 7 jours max chez AWS).
    public Uri Presign(Uri url, string method = "GET", int expires = 604_800, DateTime? date = null)
    {
        var (full, day) = Stamps(date ?? DateTime.UtcNow);
        var q = QueryItems(url).Concat(new[]
        {
            ("X-Amz-Algorithm", "AWS4-HMAC-SHA256"),
            ("X-Amz-Credential", $"{accessKey}/{day}/{region}/{service}/aws4_request"),
            ("X-Amz-Date", full), ("X-Amz-Expires", $"{expires}"), ("X-Amz-SignedHeaders", "host"),
        }).ToList();
        var (sig, _) = Signature(method, url, q, [], "UNSIGNED-PAYLOAD", full, day);
        var b = new UriBuilder(url) { Query = CanonicalQuery(q) + "&X-Amz-Signature=" + sig };
        return b.Uri;
    }

    /// Auto-contrôle avec les vecteurs officiels de la doc AWS (GET Object et URL pré-signée).
    public static bool SelfTest(Action<string>? log = null)
    {
        var d = new DateTime(2013, 5, 24, 0, 0, 0, DateTimeKind.Utc);
        var v = new SigV4("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "us-east-1");
        var auth = v.Sign("GET", new Uri("https://examplebucket.s3.amazonaws.com/test.txt"),
            new() { ["Range"] = "bytes=0-9" }, EmptySha, d)["Authorization"];
        var okGet = auth == "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41";
        var pre = v.Presign(new Uri("https://examplebucket.s3.amazonaws.com/test.txt"), expires: 86_400, date: d).AbsoluteUri;
        var okPre = pre.EndsWith("X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404");
        log?.Invoke("SigV4 GET Object : " + (okGet ? "OK" : "ÉCHEC " + auth));
        log?.Invoke("SigV4 URL pré-signée : " + (okPre ? "OK" : "ÉCHEC " + pre));
        return okGet && okPre;
    }
}
