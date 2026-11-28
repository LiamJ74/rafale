using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Text.RegularExpressions;
using System.Xml.Linq;

namespace Rafale;

/// Traductions reprises telles quelles de la version Mac (Localizable.strings / .stringsdict),
/// plus Windows.strings pour les quelques textes propres à Windows. Clé = texte français.
static class L10n
{
    public static readonly string Lang = PickLang();
    public static readonly CultureInfo Culture = CultureInfo.CurrentCulture;
    static readonly Dictionary<string, string> strings = new();
    static readonly Dictionary<string, (string one, string other)> plurals = new();

    static string PickLang()
    {
        var l = CultureInfo.CurrentUICulture.TwoLetterISOLanguageName;
        return l is "fr" or "en" or "es" or "pt" ? l : "en";
    }

    static L10n()
    {
        foreach (var file in new[] { "Localizable.strings", "Windows.strings" })
            foreach (var (k, v) in ParseStrings(Load(file))) strings[k] = v;
        var dict = Load("Localizable.stringsdict");
        if (dict.Length > 0)
        {
            // plist : <key>clé</key><dict>…<key>one</key><string>…</string><key>other</key><string>…</string>
            var root = XDocument.Parse(dict, LoadOptions.None).Root!.Element("dict")!.Elements().ToList();
            for (int i = 0; i + 1 < root.Count; i += 2)
            {
                var inner = root[i + 1].Descendants("key").ToList();
                string? Get(string n) => inner.FirstOrDefault(k => k.Value == n)?.ElementsAfterSelf("string").FirstOrDefault()?.Value;
                plurals[root[i].Value] = (Get("one") ?? root[i].Value, Get("other") ?? root[i].Value);
            }
        }
    }

    static string Load(string name)
    {
        var asm = Assembly.GetExecutingAssembly();
        var res = asm.GetManifestResourceNames()
            .FirstOrDefault(n => n.Replace('\\', '/').EndsWith($"{Lang}/{name}", StringComparison.OrdinalIgnoreCase));
        if (res == null) return "";
        using var r = new StreamReader(asm.GetManifestResourceStream(res)!);
        return r.ReadToEnd();
    }

    static readonly Regex line = new(@"^\s*""((?:[^""\\]|\\.)*)""\s*=\s*""((?:[^""\\]|\\.)*)""\s*;", RegexOptions.Multiline);

    public static IEnumerable<(string, string)> ParseStrings(string text) =>
        line.Matches(text).Select(m => (Unescape(m.Groups[1].Value), Unescape(m.Groups[2].Value)));

    static string Unescape(string s) => s.Replace("\\\"", "\"").Replace("\\n", "\n").Replace("\\\\", "\\");

    /// Texte traduit ; %@ et %lld sont remplacés dans l'ordre par args.
    public static string T(string key, params object[] args)
    {
        var s = strings.TryGetValue(key, out var v) ? v : key;
        s = s.Replace("⌘N", "Ctrl+N");
        if (args.Length == 0) return s;
        int i = 0;
        return Regex.Replace(s, "%@|%lld", _ => i < args.Length ? Convert.ToString(args[i++], Culture) ?? "" : "");
    }

    /// Pluriel (stringsdict) : « %lld connexions » → « 1 connexion » / « 8 connexions ».
    public static string P(string key, long n)
    {
        if (!plurals.TryGetValue(key, out var p)) return T(key, n);
        // fr/pt : 0 et 1 au singulier ; en/es : 1 seulement
        bool one = Lang is "fr" or "pt" ? n is 0 or 1 : n == 1;
        return (one ? p.one : p.other).Replace("%lld", n.ToString(Culture));
    }
}
