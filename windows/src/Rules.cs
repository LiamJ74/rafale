using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text.RegularExpressions;

namespace Rafale;

// Logique pure (testée sur le Mac, comme Rules.kt côté Android) : catégories, planificateur, ajout en masse, règles par site, sommes.

public enum Category { Video, Music, Document, Archive, App, Image, Other }

public static partial class Categories
{
    static readonly Dictionary<Category, string[]> exts = new()
    {
        [Category.Video] = ["mp4", "mkv", "mov", "avi", "webm", "m4v", "ts"],
        [Category.Music] = ["mp3", "flac", "m4a", "wav", "aac", "ogg", "opus"],
        [Category.Document] = ["pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub", "csv", "odt"],
        [Category.Archive] = ["zip", "rar", "7z", "tar", "gz", "xz", "bz2", "tgz"],
        [Category.App] = ["dmg", "pkg", "exe", "msi", "apk", "deb", "iso", "xci", "nsp"],
        [Category.Image] = ["jpg", "jpeg", "png", "gif", "webp", "heic", "svg"],
    };

    public static Category Of(string name)
    {
        var e = Path.GetExtension(name).TrimStart('.').ToLowerInvariant();
        foreach (var (k, v) in exts) if (v.Contains(e)) return k;
        return Category.Other;
    }
}

/// Plage horaire [Start, End) en minutes depuis minuit, avec sa limite (Ko/s, 0 = aucune). End < Start : passe minuit ; End == Start : toute la journée.
public sealed record Slot(int Start, int End, int LimitKBs)
{
    public bool Contains(int m) => Start == End || (Start < End ? m >= Start && m < End : m >= Start || m < End);
}

/// Règle de capture : Domain (sous-domaines compris), Filter ("" = tout, "torrent", ou nom de Category),
/// destination (Dest = id de stockage + Folder distant, sinon Dir local, sinon dossier par défaut), Auto = sans fenêtre.
public sealed record SiteRule(string Domain, string Filter = "", string? Dest = null, string? Dir = null, string? Folder = null, bool Auto = false)
{
    public bool Matches(string url, string name, string? referrer)
    {
        if (!Rules.HostMatches(Rules.HostOf(url), Domain) && !Rules.HostMatches(Rules.HostOf(referrer), Domain)) return false;
        return Filter switch
        {
            "" => true,
            "torrent" => url.StartsWith("magnet:") || url.Split('?')[0].EndsWith(".torrent", StringComparison.OrdinalIgnoreCase)
                         || name.EndsWith(".torrent", StringComparison.OrdinalIgnoreCase),
            _ => Categories.Of(name).ToString() == Filter,
        };
    }
}

public static class Rules
{
    // MARK: planificateur

    public static Slot? SlotAt(IEnumerable<Slot> slots, int minute) => slots.FirstOrDefault(s => s.Contains(minute));

    /// Limite effective (Ko/s, 0 = aucune) : celle de la plage en cours, sinon la limite globale.
    public static int LimitAt(IEnumerable<Slot> slots, int? globalKBs, int minute) => SlotAt(slots, minute)?.LimitKBs ?? globalKBs ?? 0;

    /// « Ne démarrer qu'en heures creuses » : vrai dans une plage (ou si l'option est inactive / sans plage).
    public static bool MayStart(bool offPeakOnly, IReadOnlyCollection<Slot> slots, int minute) => !offPeakOnly || slots.Count == 0 || SlotAt(slots, minute) != null;

    public static int MinuteNow() { var n = DateTime.Now; return n.Hour * 60 + n.Minute; }
    public static string Hhmm(int m) => $"{m / 60 % 24:00}:{m % 60:00}";

    // MARK: ajout en masse

    public const int BulkMax = 10_000;
    static readonly Regex range = new(@"\[(\d+)-(\d+)]|\[([a-z])-([a-z])]|\[([A-Z])-([A-Z])]");

    /// Liens collés, un par ligne ; motifs [001-200] (zéros de tête conservés) et [a-z] développés, plusieurs par lien possibles.
    /// Doublons retirés ; magnets gardés tels quels. null si le total dépasse [max].
    public static List<string>? ExpandLinks(string text, int max = BulkMax)
    {
        var out_ = new List<string>();
        var seen = new HashSet<string>();
        foreach (var line in text.Split('\n').Select(l => l.Trim()))
        {
            if (line.StartsWith("magnet:")) { if (seen.Add(line)) out_.Add(line); if (out_.Count > max) return null; continue; }
            if (!line.StartsWith("http://") && !line.StartsWith("https://")) continue;
            if (!Expand(line, out_, seen, max)) return null;
        }
        return out_;
    }

    static bool Expand(string s, List<string> out_, HashSet<string> seen, int max)
    {
        var m = range.Match(s);
        if (!m.Success) { if (seen.Add(s)) out_.Add(s); return out_.Count <= max; }
        var g = m.Groups;
        List<string> values;
        if (g[1].Success)
        {
            if (!long.TryParse(g[1].Value, out var a) || !long.TryParse(g[2].Value, out var b)) { if (seen.Add(s)) out_.Add(s); return out_.Count <= max; }
            if (Math.Abs(b - a) >= max) return false;
            var width = g[1].Value.Length > 1 && g[1].Value.StartsWith('0') ? g[1].Value.Length : 0;
            values = [];
            for (var v = a; a <= b ? v <= b : v >= b; v += a <= b ? 1 : -1) values.Add(v.ToString().PadLeft(width, '0'));
        }
        else
        {
            var (a, b) = g[3].Success ? (g[3].Value[0], g[4].Value[0]) : (g[5].Value[0], g[6].Value[0]);
            values = [];
            for (var c = a; a <= b ? c <= b : c >= b; c = (char)(c + (a <= b ? 1 : -1))) values.Add(c.ToString());
        }
        foreach (var v in values)
            if (!Expand(s[..m.Index] + v + s[(m.Index + m.Length)..], out_, seen, max)) return false;
        return true;
    }

    // MARK: règles par site

    public static string? HostOf(string? url) =>
        url != null && Uri.TryCreate(url.Trim(), UriKind.Absolute, out var u) && u.Host is { Length: > 0 } h && !u.IsFile ? h.ToLowerInvariant().TrimEnd('.') : null;

    /// Domaine saisi (« c411.org », « *.c411.org », « https://www.c411.org/x ») → « c411.org ».
    public static string CleanDomain(string raw)
    {
        var t = raw.Trim().ToLowerInvariant();
        var h = t.Contains("://") ? HostOf(t) ?? "" : t.Split('/')[0];
        foreach (var p in new[] { "*.", ".", "www." }) if (h.StartsWith(p)) h = h[p.Length..];
        return h.TrimEnd('.');
    }

    /// [host] est [domain] ou un de ses sous-domaines (« evilc411.org » ne correspond pas à « c411.org »).
    public static bool HostMatches(string? host, string domain)
    {
        var d = CleanDomain(domain);
        return host != null && d != "" && (host == d || host.EndsWith("." + d));
    }

    /// Première règle qui correspond.
    public static SiteRule? RuleFor(IEnumerable<SiteRule> rules, string url, string name, string? referrer) =>
        rules.FirstOrDefault(r => r.Matches(url, name, referrer));

    // MARK: sommes de contrôle

    /// Somme collée (« abc… », « abc…  fichier.iso », « SHA256 (f) = abc… ») → (algorithme deviné par la longueur, hex minuscule).
    public static (string algo, string hex)? ParseSum(string input)
    {
        foreach (Match m in Regex.Matches(input, @"\b[0-9a-fA-F]+\b"))
        {
            var algo = m.Value.Length switch { 32 => "MD5", 40 => "SHA-1", 64 => "SHA-256", 128 => "SHA-512", _ => null };
            if (algo != null) return (algo, m.Value.ToLowerInvariant());
        }
        return null;
    }

    /// Empreinte hex d'un fichier ; [progress] reçoit les octets lus. Hors du thread UI.
    public static string Digest(string path, string algo = "SHA-256", Action<long>? progress = null)
    {
        using var h = IncrementalHash.CreateHash(algo switch
        {
            "MD5" => HashAlgorithmName.MD5, "SHA-1" => HashAlgorithmName.SHA1, "SHA-512" => HashAlgorithmName.SHA512, _ => HashAlgorithmName.SHA256,
        });
        using var f = File.OpenRead(path);
        var buf = new byte[1 << 20];
        long read = 0;
        for (int n; (n = f.Read(buf, 0, buf.Length)) > 0; ) { h.AppendData(buf, 0, n); read += n; progress?.Invoke(read); }
        return Convert.ToHexStringLower(h.GetHashAndReset());
    }
}
