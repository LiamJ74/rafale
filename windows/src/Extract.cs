using System;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Text.RegularExpressions;

namespace Rafale;

/// Échec d'extraction, message déjà localisé.
public sealed class ExtractException(string message) : IOException(message);

/// Extraction automatique dans un dossier du même nom à côté de l'archive (Extract.kt côté Android).
/// .zip : System.IO.Compression (zip-slip refusé, espace libre vérifié avant et pendant l'écriture) ;
/// .7z, .rar, .tar.* : tar.exe de Windows (libarchive, refuse lui-même « ../ » et les chemins absolus).
public static class Extract
{
    const long Margin = 64L << 20;    // on laisse toujours 64 Mo libres
    static readonly string[] viaTar = [".tar.gz", ".tar.bz2", ".tar.xz", ".tgz", ".tbz2", ".txz", ".tar", ".7z", ".rar"];

    /// tar.exe (Windows 10 1803+) ; ailleurs (tests sur le Mac) bsdtar, même libarchive.
    public static string? Tar = new[] { Path.Combine(Environment.SystemDirectory, "tar.exe"), "/usr/bin/tar" }.FirstOrDefault(File.Exists);

    static string? Ext(string name) => name.EndsWith(".zip", StringComparison.OrdinalIgnoreCase) ? ".zip"
        : viaTar.FirstOrDefault(e => name.EndsWith(e, StringComparison.OrdinalIgnoreCase));

    public static bool IsArchive(string name) => Ext(name) != null;

    /// Archive en plusieurs parties (.part2.rar, .z01 ou .r00 à côté…) : ignorée.
    public static bool Multipart(string path)
    {
        var n = Path.GetFileName(path);
        var b = Path.Combine(Path.GetDirectoryName(Path.GetFullPath(path))!, Path.GetFileNameWithoutExtension(path));
        return Regex.IsMatch(n, @"\.part\d+\.rar$", RegexOptions.IgnoreCase) || new[] { ".z01", ".r00" }.Any(e => File.Exists(b + e));
    }

    /// Extrait [path] ; renvoie le dossier créé (effacé en cas d'échec).
    public static string Run(string path)
    {
        var name = Path.GetFileName(path);
        var ext = Ext(name) ?? throw new ExtractException(L10n.T("Format d'archive non pris en charge"));
        var dir = Path.GetDirectoryName(Path.GetFullPath(path))!;
        var out_ = Unique(Path.Combine(dir, name[..^ext.Length]));
        var budget = new DriveInfo(Path.GetPathRoot(dir)!).AvailableFreeSpace - Margin;
        try
        {
            Directory.CreateDirectory(out_);
            if (ext == ".zip") Zip(path, out_, budget); else ViaTar(path, out_);
        }
        catch
        {
            try { Directory.Delete(out_, true); } catch { }
            throw;
        }
        return out_;
    }

    /// Fichier de destination d'une entrée ; refuse ce qui sortirait de [out_].
    public static string Target(string out_, string name)
    {
        var n = name.Replace('\\', '/');
        if (n.StartsWith('/') || Regex.IsMatch(n, "^[A-Za-z]:") || n.Split('/').Contains(".."))
            throw new ExtractException(L10n.T("Chemin dangereux refusé dans l'archive : %@", name));
        var root = Path.GetFullPath(out_);
        var f = Path.GetFullPath(Path.Combine(root, n));
        if (!f.StartsWith(root.TrimEnd(Path.DirectorySeparatorChar) + Path.DirectorySeparatorChar)) throw new ExtractException(L10n.T("Chemin dangereux refusé dans l'archive : %@", name));
        return f;
    }

    static string Unique(string d)
    {
        if (!Directory.Exists(d) && !File.Exists(d)) return d;
        for (int i = 1; ; i++) { var c = $"{d} ({i})"; if (!Directory.Exists(c) && !File.Exists(c)) return c; }
    }

    static ExtractException Space(long bytes) => new(L10n.T("Espace libre insuffisant pour extraire (%@)", $"{bytes >> 20} Mo"));

    static void Zip(string path, string out_, long budget)
    {
        using var z = ZipFile.OpenRead(path);
        if (z.Entries.Sum(e => e.Length) > budget) throw Space(z.Entries.Sum(e => e.Length));
        long written = 0;
        var buf = new byte[1 << 16];
        foreach (var e in z.Entries)
        {
            var f = Target(out_, e.FullName);
            if (e.FullName.EndsWith('/') || e.FullName.EndsWith('\\')) { Directory.CreateDirectory(f); continue; }
            Directory.CreateDirectory(Path.GetDirectoryName(f)!);
            using var inp = e.Open();
            using var os = File.Create(f);
            // une archive peut mentir sur ses tailles : compteur global pendant l'écriture
            for (int n; (n = inp.Read(buf, 0, buf.Length)) > 0; )
            {
                if ((written += n) > budget) throw Space(written);
                os.Write(buf, 0, n);
            }
        }
    }

    // ponytail: pas de contrôle d'espace libre pour 7z/rar/tar (tailles non lues) ; « tar -tvf » si besoin
    static void ViaTar(string path, string out_)
    {
        if (Tar == null) throw new ExtractException(L10n.T("tar.exe introuvable : extraction 7z/RAR impossible (Windows 10 1803 ou plus récent requis)"));
        var psi = new ProcessStartInfo(Tar) { UseShellExecute = false, CreateNoWindow = true, RedirectStandardError = true, RedirectStandardOutput = true };
        foreach (var a in new[] { "-x", "-f", Path.GetFullPath(path), "-C", out_ }) psi.ArgumentList.Add(a);
        using var p = Process.Start(psi)!;
        p.StandardOutput.ReadToEndAsync();
        var err = p.StandardError.ReadToEnd();
        p.WaitForExit();
        if (p.ExitCode != 0)
        {
            var line = err.Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
                .FirstOrDefault(l => !l.Contains("(null)") && !l.Contains("Error exit delayed")) ?? L10n.T("Archive illisible ou corrompue");
            throw new ExtractException(line.Contains("passphrase", StringComparison.OrdinalIgnoreCase) || line.Contains("encrypt", StringComparison.OrdinalIgnoreCase)
                ? L10n.T("Archive protégée par mot de passe") : line);
        }
    }
}
