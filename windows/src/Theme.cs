using System;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;

namespace Rafale;

/// Palette reprise de Theme.swift (version Mac).
static class Theme
{
    public static Color Rgb(double r, double g, double b, double a = 1) =>
        Color.FromArgb((byte)Math.Round(a * 255), (byte)Math.Round(r * 255), (byte)Math.Round(g * 255), (byte)Math.Round(b * 255));

    public static readonly Color Bg = Rgb(0.043, 0.043, 0.067);
    public static readonly Color Sidebar = Rgb(0.063, 0.059, 0.098);
    public static readonly Color Violet = Rgb(0.55, 0.45, 1.0);
    public static readonly Color Cyan = Rgb(0.30, 0.80, 0.98);
    public static readonly Color Amber = Rgb(1.0, 0.76, 0.29);
    public static readonly Color Red = Rgb(1.0, 0.42, 0.45);
    public static readonly Color Green = Rgb(0.36, 0.86, 0.58);
    public static readonly Color Text = Rgb(1, 1, 1, 0.93);
    public static readonly Color Muted = Rgb(1, 1, 1, 0.62);
    public static readonly Color Faint = Rgb(1, 1, 1, 0.45);

    public static SolidColorBrush Brush(Color c, double opacity = 1)
    {
        var b = new SolidColorBrush(Color.FromArgb((byte)Math.Round(c.A * opacity), c.R, c.G, c.B));
        b.Freeze();
        return b;
    }

    public static readonly Brush Flow = Frozen(new LinearGradientBrush(Violet, Cyan, 0));
    static Brush Frozen(Brush b) { b.Freeze(); return b; }

    [DllImport("dwmapi.dll")]
    static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);

    /// Barre de titre native sombre, teintée comme le fond (Windows 11 ; ignoré ailleurs).
    public static void DarkTitleBar(Window w, Color caption)
    {
        w.SourceInitialized += (_, _) =>
        {
            var h = new WindowInteropHelper(w).Handle;
            int on = 1, color = caption.R | caption.G << 8 | caption.B << 16, text = 0xEDEDED;
            DwmSetWindowAttribute(h, 20, ref on, 4);      // DWMWA_USE_IMMERSIVE_DARK_MODE
            DwmSetWindowAttribute(h, 35, ref color, 4);   // DWMWA_CAPTION_COLOR
            DwmSetWindowAttribute(h, 36, ref text, 4);    // DWMWA_TEXT_COLOR
        };
    }
}

/// Fond sombre avec deux halos de couleur discrets (Backdrop de la version Mac).
sealed class Backdrop : System.Windows.Controls.Grid
{
    public Backdrop()
    {
        IsHitTestVisible = false;
        Children.Add(new System.Windows.Shapes.Rectangle { Fill = Theme.Brush(Theme.Bg) });
        Children.Add(new System.Windows.Shapes.Rectangle
        {
            Fill = new RadialGradientBrush(Color.FromArgb(56, Theme.Violet.R, Theme.Violet.G, Theme.Violet.B), Color.FromArgb(0, Theme.Violet.R, Theme.Violet.G, Theme.Violet.B))
            { MappingMode = BrushMappingMode.Absolute, Center = new Point(0, 0), GradientOrigin = new Point(0, 0), RadiusX = 520, RadiusY = 520 },
        });
        Children.Add(new System.Windows.Shapes.Rectangle
        {
            Fill = new RadialGradientBrush(Color.FromArgb(26, Theme.Cyan.R, Theme.Cyan.G, Theme.Cyan.B), Color.FromArgb(0, Theme.Cyan.R, Theme.Cyan.G, Theme.Cyan.B))
            { MappingMode = BrushMappingMode.Absolute, Center = new Point(0, 0), GradientOrigin = new Point(0, 0), RadiusX = 460, RadiusY = 460 },
        });
        // halo cyan centré sur le bord droit : recalé quand la taille change
        SizeChanged += (_, e) =>
        {
            var b = (RadialGradientBrush)((System.Windows.Shapes.Rectangle)Children[2]).Fill;
            b.Center = b.GradientOrigin = new Point(e.NewSize.Width, e.NewSize.Height / 2);
        };
    }
}
