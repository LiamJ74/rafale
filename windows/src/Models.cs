using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text.Json.Serialization;
using System.Windows.Media;

namespace Rafale;

public sealed class AppSettings
{
    public string DefaultDir { get; set; } = KnownFolders.Downloads;
    public int MaxConcurrent { get; set; } = 3;
    public int Connections { get; set; } = 8;
    public int? SpeedLimitKBs { get; set; }
    public bool Organize { get; set; }
    public string Theme { get; set; } = "auto";            // auto | id de docs/themes.json (absent = auto)
    public string RemoveMode { get; set; } = "ask";      // ask | keep | delete (« Ne plus demander » mémorise le choix)
    public bool AskBeforeDownload { get; set; } = true;  // false : les captures partent aussitôt, avec un avis « lancé » (absent des anciens réglages = true)

    [JsonIgnore] public string LimitArg => SpeedLimitKBs is int k ? $"{k}K" : "0";
    public AppSettings Clone() => (AppSettings)MemberwiseClone();
}

public sealed record Job
{
    public string Id = "", Name = "", Url = "", Dir = "", Path = "";
    public long Total, Done, Speed;
    public int Connections;
    public string Status = "";           // active waiting paused error complete removed
    public string? Error;
    public bool IsHLS, IsTorrent, IsMetadata;
    public int Seeders;
    public long Upload;

    public double Progress => Total > 0 ? (double)Done / Total : 0;
    public long? Eta => Speed > 0 && Total > Done ? (Total - Done) / Speed : null;
}

public sealed class Finished
{
    public Guid Id { get; set; } = Guid.NewGuid();
    public string Name { get; set; } = "";
    public string Url { get; set; } = "";
    public string Path { get; set; } = "";
    public long Size { get; set; }
    public DateTime Date { get; set; } = DateTime.Now;
    public string? Sha256 { get; set; }
    public string? Remote { get; set; }     // nom du stockage si téléchargé directement dedans
}

/// Ce que l'extension (via le host natif) ou la fenêtre d'ajout demande.
public sealed class AddRequest
{
    public string Url { get; set; } = "";
    public string? Filename { get; set; }
    public string? Referrer { get; set; }
    public string? Cookies { get; set; }
    public string? UserAgent { get; set; }
    public string? Kind { get; set; }        // "http" | "hls" | "torrent"
    public string? Dir { get; set; }
    public int? Connections { get; set; }
    public string? Sha256 { get; set; }
    public double? Size { get; set; }        // taille connue du navigateur (affichage seulement)
    public bool? Ask { get; set; }           // true = montrer la fenêtre de confirmation
    public bool? Paused { get; set; }        // true = « Plus tard » : ajouté en pause
    public string? Storage { get; set; }     // id d'un stockage : téléchargement direct dedans
    public string? RemoteFolder { get; set; } // dossier distant pour ce téléchargement (null = celui du stockage)
}

public enum Category { Video, Music, Document, Archive, App, Image, Other }

public static class Categories
{
    public static readonly Category[] All = Enum.GetValues<Category>();

    public static string Title(this Category c) => L10n.T(c switch
    {
        Category.Video => "Vid\u00E9os", Category.Music => "Musique", Category.Document => "Documents",
        Category.Archive => "Archives", Category.App => "Programmes", Category.Image => "Images", _ => "Autres",
    });

    // glyphes Segoe Fluent Icons / MDL2 Assets
    public static string Glyph(this Category c) => c switch
    {
        Category.Video => "\uE714", Category.Music => "\uE8D6", Category.Document => "\uE8A5",
        Category.Archive => "\uE7B8", Category.App => "\uE7FC", Category.Image => "\uEB9F", _ => "\uE7C3",
    };

    /// Jeton de couleur (suit le thème) : Theme.Brush(c.Token(), opacité).
    public static string Token(this Category c) => "cat." + c;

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
        var e = System.IO.Path.GetExtension(name).TrimStart('.').ToLowerInvariant();
        foreach (var (k, v) in exts) if (v.Contains(e)) return k;
        return Category.Other;
    }
}

static class KnownFolders
{
    [DllImport("shell32.dll")]
    static extern int SHGetKnownFolderPath([MarshalAs(UnmanagedType.LPStruct)] Guid id, uint flags, IntPtr token, out IntPtr path);

    public static string Downloads
    {
        get
        {
            // FOLDERID_Downloads (suit la redirection OneDrive / déplacement par l'utilisateur)
            if (SHGetKnownFolderPath(new Guid("374DE290-123F-4565-9164-39C4925E467B"), 0, IntPtr.Zero, out var p) == 0)
            {
                var s = Marshal.PtrToStringUni(p)!;
                Marshal.FreeCoTaskMem(p);
                return s;
            }
            return System.IO.Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads");
        }
    }
}

static class Fmt
{
    static readonly string[] unitsFr = ["octets", "Ko", "Mo", "Go", "To"];
    static readonly string[] unitsEn = ["bytes", "KB", "MB", "GB", "TB"];

    /// Comme ByteCountFormatter (.file) : base 1000, 0 décimale en Ko, 1 en Mo, 2 au-delà.
    public static string Bytes(long b)
    {
        var u = L10n.Lang == "fr" ? unitsFr : unitsEn;
        if (b < 1000) return b == 0 ? $"0 {(L10n.Lang == "fr" ? "o" : "bytes")}" : $"{b} {u[0]}";
        double v = b; int i = 0;
        while (v >= 1000 && i < u.Length - 1) { v /= 1000; i++; }
        var f = i switch { 1 => "0", 2 => "0.#", _ => "0.##" };
        return $"{v.ToString(f, L10n.Culture)} {u[i]}";
    }

    public static string Speed(long b) => b > 0 ? Bytes(b) + "/s" : L10n.T("0 o/s");

    public static string Eta(long s) =>
        s >= 3600 ? $"{s / 3600} h {s % 3600 / 60} min" : s >= 60 ? $"{s / 60} min {s % 60} s" : $"{s} s";
}
