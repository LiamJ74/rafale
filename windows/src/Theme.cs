using System;
using System.Collections.Generic;
using System.Linq;
using System.Reflection;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Text.Json.Nodes;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using Microsoft.Win32;

namespace Rafale;

/// Thèmes préfaits (docs/themes.json, partagé avec Mac et Android) appliqués à chaud.
/// XAML : {DynamicResource Clé}, remplacées dans Application.Resources à chaque changement.
/// C# : Theme.Brush("jeton") renvoie un pinceau vivant (même instance, couleur mise à jour).
static class Theme
{
    public sealed record Preset(string Id, Dictionary<string, string> Names, bool Dark, Dictionary<string, Color> C)
    {
        public string Title => Names.TryGetValue(L10n.Lang, out var n) ? n : Names.GetValueOrDefault("en", Id);
    }

    public static readonly List<Preset> Presets = Load();
    public static Preset Current { get; private set; } = Presets[0];
    /// Réglage choisi : "auto" ou l'id d'un thème.
    public static string Choice { get; private set; } = "auto";
    public static bool Dark => Current.Dark;
    public static event Action? Changed;

    static List<Preset> Load()
    {
        using var s = Assembly.GetExecutingAssembly().GetManifestResourceStream("themes.json")!;
        var root = JsonNode.Parse(s)!;
        return root["themes"]!.AsArray().Select(t =>
        {
            var o = t!.AsObject();
            var colors = o.Where(kv => kv.Value is JsonValue v && v.TryGetValue<string>(out var str) && str.StartsWith('#'))
                .ToDictionary(kv => kv.Key, kv => (Color)ColorConverter.ConvertFromString((string)kv.Value!)!);
            var names = o["name"]!.AsObject().ToDictionary(kv => kv.Key, kv => (string)kv.Value!);
            return new Preset((string)o["id"]!, names, (bool)o["dark"]!, colors);
        }).ToList();
    }

    public static Preset Get(string id) => Presets.FirstOrDefault(p => p.Id == id) ?? Presets[0];

    /// Thème d'apps de Windows (Paramètres > Personnalisation > Couleurs) : clair si AppsUseLightTheme = 1.
    static bool SystemLight()
    {
        try
        {
            using var k = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize");
            return k?.GetValue("AppsUseLightTheme") is not int v || v != 0;
        }
        catch { return false; }
    }

    static bool listening;

    public static void Apply(string? choice)
    {
        Choice = choice == "auto" || Presets.Any(p => p.Id == choice) ? choice! : "auto";
        Current = Choice == "auto" ? Get(SystemLight() ? "clair" : "nuit") : Get(Choice);
        if (!listening)
        {
            listening = true;
            // l'événement arrive sur un thread système : on repasse sur le thread UI
            SystemEvents.UserPreferenceChanged += (_, _) =>
                Application.Current?.Dispatcher.BeginInvoke(() => { if (Choice == "auto") Apply("auto"); });
        }

        foreach (var ((token, a), b) in live) b.Color = Alpha(Color(token), a);
        foreach (var (angle, g) in gradients) Paint(g);
        var r = Application.Current.Resources;
        foreach (var (key, token, a) in keys) r[key] = Frozen(new SolidColorBrush(Alpha(Color(token), a)));
        r["BgColor"] = Color("bg");
        r["AccentColor"] = Color("accentA");
        r["Flow"] = Frozen(Paint(new LinearGradientBrush { StartPoint = new Point(0, 0.5), EndPoint = new Point(1, 0.5) }));
        var soft = new LinearGradientBrush(Alpha(Color("accentA"), 0.5), Alpha(Color("accentB"), 0.25), new Point(0, 0), new Point(1, 1));
        r["FlowSoft"] = Frozen(soft);
        AppIcon = DrawIcon();
        foreach (Window w in Application.Current.Windows) TitleBar(w);
        Changed?.Invoke();
    }

    // MARK: jetons

    /// Clés XAML → jeton (voir Color) et opacité.
    static readonly (string key, string token, double a)[] keys =
    [
        ("Bg", "bg", 1), ("SidebarBg", "sidebar", 1), ("SheetBg", "sheet", 1), ("Surface", "surface", 1),
        ("SurfaceHover", "hover", 1), ("SurfacePressed", "pressed", 1), ("Stroke", "stroke", 1),
        ("Text", "text", 1), ("Muted", "muted", 1), ("Faint", "faint", 1),
        ("Accent", "accentA", 1), ("Accent2", "accentB", 1), ("OnAccent", "onAccent", 1),
        ("Info", "info", 1), ("Success", "success", 1), ("Warning", "warning", 1), ("Danger", "danger", 1),
        ("Field", "field", 1), ("Recess", "recess", 1), ("Popup", "popup", 1),
        ("Track", "text", 0.12), ("SwitchOff", "text", 0.22), ("ScrollThumb", "text", 0.2),
        ("Highlight", "accentA", 0.22), ("AccentLine", "accentA", 0.5), ("Focus", "accentA", 0.85),
        ("DangerSoft", "danger", 0.12), ("DangerLine", "danger", 0.3),
    ];

    /// Couleur d'un jeton de themes.json, d'un jeton dérivé (fonds semi-transparents) ou d'une catégorie ("cat.Video").
    public static Color Color(string token)
    {
        var c = Current.C;
        return token switch
        {
            "sidebar" => Mix(c["bg"], c["surface"], 0.5),
            "sheet" => Dark ? Mix(c["bg"], c["surface"], 0.35) : c["bg"],
            "hover" => Mix(c["surface"], c["text"], 0.06),
            "pressed" => Mix(c["surface"], c["text"], 0.12),
            "field" => Dark ? System.Windows.Media.Color.FromArgb(0x40, 0, 0, 0) : c["surface"],
            "recess" => Dark ? System.Windows.Media.Color.FromArgb(0x40, 0, 0, 0) : Alpha(c["text"], 0.05),
            "overlay" => Alpha(c["text"], Dark ? 0.035 : 0.03),
            "popup" => Dark ? Mix(c["surface"], c["text"], 0.04) : c["surface"],
            "cat.Video" => c["danger"],
            "cat.Music" => c["info"],
            "cat.Document" => c["warning"],
            "cat.Archive" => c["accentA"],
            "cat.App" => Dark ? Rgb(0.45, 0.62, 1.0) : Rgb(0.20, 0.33, 0.80),
            "cat.Image" => c["success"],
            "cat.Other" => c["muted"],
            _ => c[token],
        };
    }

    public static Color Bg => Color("bg");
    public static Color Text => Color("text");
    public static Color Muted => Color("muted");

    public static Color Rgb(double r, double g, double b, double a = 1) =>
        System.Windows.Media.Color.FromArgb((byte)Math.Round(a * 255), (byte)Math.Round(r * 255), (byte)Math.Round(g * 255), (byte)Math.Round(b * 255));
    public static Color Alpha(Color c, double a) => System.Windows.Media.Color.FromArgb((byte)Math.Round(c.A * a), c.R, c.G, c.B);
    public static Color Mix(Color a, Color b, double t) => System.Windows.Media.Color.FromArgb(255,
        (byte)Math.Round(a.R + (b.R - a.R) * t), (byte)Math.Round(a.G + (b.G - a.G) * t), (byte)Math.Round(a.B + (b.B - a.B) * t));

    // MARK: pinceaux vivants (C#)

    static readonly Dictionary<(string, double), SolidColorBrush> live = [];
    static readonly Dictionary<double, LinearGradientBrush> gradients = [];

    /// Pinceau du jeton, partagé et mis à jour à chaque changement de thème (thread UI uniquement).
    public static SolidColorBrush Brush(string token, double opacity = 1)
    {
        if (!live.TryGetValue((token, opacity), out var b))
            live[(token, opacity)] = b = new SolidColorBrush(Alpha(Color(token), opacity));
        return b;
    }

    /// Dégradé accentA → accentB (0° = de gauche à droite, 90° = de haut en bas).
    public static LinearGradientBrush Gradient(double angle = 0)
    {
        if (!gradients.TryGetValue(angle, out var g))
        {
            var rad = angle * Math.PI / 180;
            g = new LinearGradientBrush { StartPoint = new Point(0.5 - Math.Cos(rad) / 2, 0.5 - Math.Sin(rad) / 2), EndPoint = new Point(0.5 + Math.Cos(rad) / 2, 0.5 + Math.Sin(rad) / 2) };
            gradients[angle] = Paint(g);
        }
        return g;
    }
    public static Brush Flow => Gradient();

    static LinearGradientBrush Paint(LinearGradientBrush g)
    {
        g.GradientStops = [new GradientStop(Color("accentA"), 0), new GradientStop(Color("accentB"), 1)];
        return g;
    }

    static T Frozen<T>(T b) where T : Freezable { b.Freeze(); return b; }

    // MARK: icône

    /// Icône des fenêtres / barre des tâches aux couleurs du thème (même dessin que AppIcon sur Mac).
    public static ImageSource? AppIcon { get; private set; }

    static ImageSource DrawIcon()
    {
        const int n = 256;   // grille Mac de 512 sans sa marge de 50 : 412 → 256
        var v = new DrawingVisual();
        using (var dc = v.RenderOpen())
        {
            dc.PushTransform(new ScaleTransform(n / 412.0, n / 412.0));
            dc.PushTransform(new TranslateTransform(-50, -50));
            var bg = new LinearGradientBrush(Color("accentA"), Color("accentB"), new Point(0, 0), new Point(1, 1));
            dc.DrawRoundedRectangle(bg, null, new Rect(50, 50, 412, 412), 92, 92);
            Pen P(double a) => new(new SolidColorBrush(Alpha(Color("onAccent"), a)), 46) { StartLineCap = PenLineCap.Round, EndLineCap = PenLineCap.Round, LineJoin = PenLineJoin.Round };
            Geometry Chevron(double y) => Geometry.Parse($"M 160,{y} L 256,{y + 92} L 352,{y}");
            dc.DrawGeometry(null, P(0.55), Chevron(164));
            dc.DrawGeometry(null, P(1), Chevron(256));
        }
        var bmp = new System.Windows.Media.Imaging.RenderTargetBitmap(n, n, 96, 96, PixelFormats.Pbgra32);
        bmp.Render(v);
        return Frozen(bmp);
    }

    // MARK: barre de titre

    [DllImport("dwmapi.dll")]
    static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);

    static readonly ConditionalWeakTable<Window, string> captions = [];

    /// Barre de titre native (Windows 11) : mode sombre/clair selon le thème, teintée comme le jeton donné.
    public static void TitleBar(Window w, string caption)
    {
        captions.AddOrUpdate(w, caption);
        w.SourceInitialized += (_, _) => TitleBar(w);
    }

    static void TitleBar(Window w)
    {
        if (!captions.TryGetValue(w, out var token)) return;
        w.Icon = AppIcon;
        var h = new WindowInteropHelper(w).Handle;
        if (h == IntPtr.Zero) return;
        Color cap = Color(token), txt = Color("text");
        int dark = Dark ? 1 : 0, color = cap.R | cap.G << 8 | cap.B << 16, text = txt.R | txt.G << 8 | txt.B << 16;
        DwmSetWindowAttribute(h, 20, ref dark, 4);     // DWMWA_USE_IMMERSIVE_DARK_MODE
        DwmSetWindowAttribute(h, 35, ref color, 4);    // DWMWA_CAPTION_COLOR
        DwmSetWindowAttribute(h, 36, ref text, 4);     // DWMWA_TEXT_COLOR
    }
}

/// Fond avec deux halos discrets (Backdrop de la version Mac), couleur « glow » du thème.
sealed class Backdrop : System.Windows.Controls.Grid
{
    readonly RadialGradientBrush a = new() { MappingMode = BrushMappingMode.Absolute, Center = new Point(0, 0), GradientOrigin = new Point(0, 0), RadiusX = 520, RadiusY = 520 };
    readonly RadialGradientBrush b = new() { MappingMode = BrushMappingMode.Absolute, RadiusX = 460, RadiusY = 460 };

    public Backdrop()
    {
        IsHitTestVisible = false;
        var bg = new System.Windows.Shapes.Rectangle();
        bg.SetResourceReference(System.Windows.Shapes.Shape.FillProperty, "Bg");
        Children.Add(bg);
        Children.Add(new System.Windows.Shapes.Rectangle { Fill = a });
        Children.Add(new System.Windows.Shapes.Rectangle { Fill = b });
        // halo de droite centré sur le bord droit : recalé quand la taille change
        SizeChanged += (_, e) => b.Center = b.GradientOrigin = new Point(e.NewSize.Width, e.NewSize.Height / 2);
        Paint();
        Loaded += (_, _) => Theme.Changed += Paint;
        Unloaded += (_, _) => Theme.Changed -= Paint;
    }

    void Paint()
    {
        var g = Theme.Color("glow");
        a.GradientStops = [new GradientStop(g, 0), new GradientStop(Theme.Alpha(g, 0), 1)];
        b.GradientStops = [new GradientStop(Theme.Alpha(g, 0.55), 0), new GradientStop(Theme.Alpha(g, 0), 1)];
    }
}
