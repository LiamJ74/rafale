using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Media;
using System.Windows.Shapes;

namespace Rafale;

/// Statistiques calculées depuis l'historique des téléchargements terminés (StatsView de la version Mac).
public sealed class StatsView : ScrollViewer
{
    int days = 30;
    bool byVolume = true;
    List<Finished> history = [];
    bool drawn;
    readonly StackPanel root = new() { Margin = new Thickness(24, 0, 24, 20) };
    readonly UniformGrid tiles = new() { Columns = 4, Margin = new Thickness(-5, 16, -5, 0) };
    readonly TextBlock chartTitle = Text("", 13, FontWeights.SemiBold);
    readonly Canvas chart = new() { Height = 220, ClipToBounds = false, Background = Brushes.Transparent };
    readonly Grid donutHost = new();
    readonly StackPanel legend = new() { VerticalAlignment = VerticalAlignment.Center };
    readonly TextBlock chartEmpty = Text(L10n.T("Aucun téléchargement sur cette période"), 12, FontWeights.Normal, Theme.Muted);
    readonly TextBlock typesEmpty = Text(L10n.T("Aucun téléchargement sur cette période"), 12, FontWeights.Normal, Theme.Muted);
    readonly Grid typesRow = new();

    record Day(DateTime Date, long Bytes, int Count);
    record Slice(Category Cat, long Bytes, int Count);

    public StatsView()
    {
        VerticalScrollBarVisibility = ScrollBarVisibility.Auto;
        Focusable = false;
        Content = root;

        var top = new DockPanel();
        var kind = Segmented([L10n.T("Volume"), L10n.T("Nombre")], 0, i => { byVolume = i == 0; Draw(); });
        DockPanel.SetDock(kind, Dock.Right);
        top.Children.Add(kind);
        top.Children.Add(Segmented([L10n.T("7 jours"), L10n.T("30 jours"), L10n.T("90 jours")], 1, i => { days = new[] { 7, 30, 90 }[i]; Draw(); }));
        top.LastChildFill = false;
        root.Children.Add(top);
        root.Children.Add(tiles);

        var chartGrid = new Grid { Margin = new Thickness(44, 6, 0, 22) };   // place des axes
        chartGrid.Children.Add(chart);
        chartEmpty.HorizontalAlignment = HorizontalAlignment.Center; chartEmpty.VerticalAlignment = VerticalAlignment.Center;
        chartGrid.Children.Add(chartEmpty);
        chart.SizeChanged += (_, _) => DrawChart();
        root.Children.Add(Panel(chartTitle, chartGrid));

        typesRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(180) });
        typesRow.ColumnDefinitions.Add(new ColumnDefinition());
        donutHost.Width = donutHost.Height = 180;
        Grid.SetColumn(legend, 1);
        legend.Margin = new Thickness(24, 0, 0, 0);
        typesRow.Children.Add(donutHost);
        typesRow.Children.Add(legend);
        var typesHost = new Grid { MinHeight = 120 };
        typesHost.Children.Add(typesRow);
        typesEmpty.HorizontalAlignment = HorizontalAlignment.Center; typesEmpty.VerticalAlignment = VerticalAlignment.Center;
        typesHost.Children.Add(typesEmpty);
        root.Children.Add(Panel(Text(L10n.T("Par type de fichier"), 13, FontWeights.SemiBold), typesHost));

        root.Children.Add(Text(L10n.T("Calculé depuis l'historique (500 derniers téléchargements terminés)."), 11, FontWeights.Normal, Theme.Faint, new Thickness(0, 14, 0, 0)));
    }

    public void Update(List<Finished> h)
    {
        // évite de tout redessiner chaque seconde si rien n'a changé
        if (drawn && h.Count == history.Count && h.FirstOrDefault()?.Id == history.FirstOrDefault()?.Id) return;
        drawn = true;
        history = [.. h];
        Draw();
    }

    DateTime Start => DateTime.Today.AddDays(-(days - 1));
    List<Finished> Items => history.Where(f => f.Date >= Start).ToList();

    List<Day> Series(List<Finished> items)
    {
        var map = items.GroupBy(f => f.Date.Date).ToDictionary(g => g.Key, g => (g.Sum(f => f.Size), g.Count()));
        return Enumerable.Range(0, days).Select(i => Start.AddDays(i))
            .Select(d => map.TryGetValue(d, out var v) ? new Day(d, v.Item1, v.Item2) : new Day(d, 0, 0)).ToList();
    }

    void Draw()
    {
        var items = Items;
        long total = items.Sum(f => f.Size);
        tiles.Children.Clear();
        tiles.Children.Add(Tile(L10n.T("Volume"), Fmt.Bytes(total), "", Theme.Cyan));
        tiles.Children.Add(Tile(L10n.T("Fichiers"), $"{items.Count}", "", Theme.Violet));
        tiles.Children.Add(Tile(L10n.T("Moyenne par jour"), Fmt.Bytes(total / days), "", Theme.Amber));
        var big = items.MaxBy(f => f.Size);
        tiles.Children.Add(Tile(L10n.T("Plus gros fichier"), big != null ? Fmt.Bytes(big.Size) : "–", "", Theme.Green, big?.Name));

        chartTitle.Text = L10n.T(byVolume ? "Volume par jour" : "Téléchargements par jour");
        chartEmpty.Visibility = items.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        DrawChart();

        var slices = items.GroupBy(f => Categories.Of(f.Name)).Select(g => new Slice(g.Key, g.Sum(f => f.Size), g.Count()))
            .OrderByDescending(s => s.Bytes).ToList();
        typesEmpty.Visibility = slices.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        typesRow.Visibility = slices.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
        DrawDonut(slices, total, items.Count);
        legend.Children.Clear();
        foreach (var s in slices) legend.Children.Add(LegendRow(s, total, items.Count));
    }

    double Value(Day d) => byVolume ? d.Bytes : d.Count;
    string Label(double v) => byVolume ? Fmt.Bytes((long)v) : $"{(int)Math.Round(v)}";

    void DrawChart()
    {
        chart.Children.Clear();
        double w = chart.ActualWidth, h = chart.ActualHeight;
        if (w <= 0) return;
        var series = Series(Items);
        var max = Math.Max(series.Max(Value), 1);
        // 4 lignes de repère avec libellés à gauche
        for (int i = 0; i <= 4; i++)
        {
            var y = h - h * i / 4;
            chart.Children.Add(new Line { X1 = 0, X2 = w, Y1 = y, Y2 = y, Stroke = Theme.Brush(Colors.White, 0.08), StrokeThickness = 1 });
            var t = Text(Label(max * i / 4), 10, FontWeights.Normal, Theme.Faint);
            t.Width = 40; t.TextAlignment = TextAlignment.Right;
            Canvas.SetLeft(t, -46); Canvas.SetTop(t, y - 7);
            chart.Children.Add(t);
        }
        var slot = w / series.Count;
        var bw = Math.Max(2, slot * 0.7);
        var fill = new LinearGradientBrush(Theme.Cyan, Theme.Violet, 90);
        fill.Freeze();
        int step = days == 7 ? 1 : days == 30 ? 5 : 15;
        for (int i = 0; i < series.Count; i++)
        {
            var d = series[i];
            var bh = Value(d) / max * (h - 2);
            var r = new Rectangle
            {
                Width = bw, Height = Math.Max(bh, d.Count > 0 ? 2 : 0), Fill = fill,
                RadiusX = days > 30 ? 1.5 : 4, RadiusY = days > 30 ? 1.5 : 4,
                ToolTip = $"{d.Date.ToString("dddd d MMMM", L10n.Culture)}\n{Fmt.Bytes(d.Bytes)}  ·  {L10n.P("%lld fichiers", d.Count)}",
            };
            r.MouseEnter += (_, _) => r.Opacity = 0.75;
            r.MouseLeave += (_, _) => r.Opacity = 1;
            Canvas.SetLeft(r, i * slot + (slot - bw) / 2);
            Canvas.SetTop(r, h - r.Height);
            chart.Children.Add(r);
            // zone de survol pleine hauteur pour les jours vides
            var hit = new Rectangle { Width = slot, Height = h, Fill = Brushes.Transparent, ToolTip = r.ToolTip };
            Canvas.SetLeft(hit, i * slot); Canvas.SetTop(hit, 0); System.Windows.Controls.Panel.SetZIndex(hit, -1);
            chart.Children.Add(hit);
            if (i % step == 0)
            {
                var t = Text(d.Date.ToString(days == 7 ? "ddd" : "d MMM", L10n.Culture), 10, FontWeights.Normal, Theme.Faint);
                Canvas.SetLeft(t, i * slot); Canvas.SetTop(t, h + 5);
                chart.Children.Add(t);
            }
        }
    }

    void DrawDonut(List<Slice> slices, long total, int count)
    {
        donutHost.Children.Clear();
        double sum = slices.Sum(s => byVolume ? s.Bytes : s.Count), a = -90;
        const double R = 88, r = 56;
        foreach (var s in slices)
        {
            var part = (byVolume ? s.Bytes : s.Count) / Math.Max(sum, 1) * 360;
            var sweep = Math.Max(part - (slices.Count > 1 ? 1.5 : 0), 0.5);
            donutHost.Children.Add(new Path { Data = Arc(90, 90, R, r, a, Math.Min(sweep, 359.99)), Fill = Theme.Brush(s.Cat.Color()), ToolTip = s.Cat.Title() });
            a += part;
        }
        var center = new StackPanel { VerticalAlignment = VerticalAlignment.Center, HorizontalAlignment = HorizontalAlignment.Center, IsHitTestVisible = false };
        var big = Text(byVolume ? Fmt.Bytes(total) : $"{count}", 17, FontWeights.Bold);
        big.HorizontalAlignment = HorizontalAlignment.Center;
        var small = Text(L10n.T(byVolume ? "au total" : "fichiers"), 11, FontWeights.Normal, Theme.Muted);
        small.HorizontalAlignment = HorizontalAlignment.Center;
        center.Children.Add(big); center.Children.Add(small);
        donutHost.Children.Add(center);
    }

    static Geometry Arc(double cx, double cy, double R, double r, double start, double sweep)
    {
        Point P(double rad, double deg) => new(cx + rad * Math.Cos(deg * Math.PI / 180), cy + rad * Math.Sin(deg * Math.PI / 180));
        var large = sweep > 180;
        var g = new StreamGeometry();
        using (var c = g.Open())
        {
            c.BeginFigure(P(R, start), true, true);
            c.ArcTo(P(R, start + sweep), new Size(R, R), 0, large, SweepDirection.Clockwise, true, true);
            c.LineTo(P(r, start + sweep), true, true);
            c.ArcTo(P(r, start), new Size(r, r), 0, large, SweepDirection.Counterclockwise, true, true);
        }
        g.Freeze();
        return g;
    }

    UIElement LegendRow(Slice s, long total, int count)
    {
        var p = byVolume ? (total > 0 ? (double)s.Bytes / total : 0) : (count > 0 ? (double)s.Count / count : 0);
        var row = new DockPanel { Margin = new Thickness(0, 4, 0, 4) };
        var tile = new Border
        {
            Width = 24, Height = 24, CornerRadius = new CornerRadius(7), Background = Theme.Brush(s.Cat.Color(), 0.14),
            BorderBrush = Theme.Brush(s.Cat.Color(), 0.28), BorderThickness = new Thickness(1), Margin = new Thickness(0, 0, 10, 0),
            Child = new TextBlock { Text = s.Cat.Glyph(), FontFamily = new FontFamily("Segoe Fluent Icons, Segoe MDL2 Assets"), FontSize = 11,
                Foreground = Theme.Brush(s.Cat.Color()), HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center },
        };
        row.Children.Add(tile);
        var col = new StackPanel();
        var line = new DockPanel();
        var pct = Text($"{Math.Round(p * 100)} %", 11, FontWeights.SemiBold);
        pct.Width = 42; pct.TextAlignment = TextAlignment.Right;
        DockPanel.SetDock(pct, Dock.Right);
        line.Children.Add(pct);
        var meta = Text($"{Fmt.Bytes(s.Bytes)}  ·  {L10n.P("%lld fichiers", s.Count)}", 11, FontWeights.Normal, Theme.Muted);
        DockPanel.SetDock(meta, Dock.Right);
        line.Children.Add(meta);
        line.Children.Add(Text(s.Cat.Title(), 12, FontWeights.Medium));
        col.Children.Add(line);
        var bar = new Grid { Height = 4, Margin = new Thickness(0, 5, 0, 0) };
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(Math.Max(p, 0.01), GridUnitType.Star) });
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(Math.Max(1 - p, 0.0001), GridUnitType.Star) });
        var track = new Border { CornerRadius = new CornerRadius(2), Background = Theme.Brush(Colors.White, 0.06) };
        Grid.SetColumnSpan(track, 2);
        bar.Children.Add(track);
        bar.Children.Add(new Border { CornerRadius = new CornerRadius(2), Background = Theme.Brush(s.Cat.Color()) });
        col.Children.Add(bar);
        row.Children.Add(col);
        return row;
    }

    // MARK: briques

    static TextBlock Text(string t, double size, FontWeight w, Color? c = null, Thickness? m = null) => new()
    {
        Text = t, FontSize = size, FontWeight = w, Foreground = Theme.Brush(c ?? Theme.Text), Margin = m ?? new Thickness(0),
        TextTrimming = TextTrimming.CharacterEllipsis,
    };

    static Border Panel(UIElement title, UIElement content)
    {
        var sp = new StackPanel();
        sp.Children.Add(title);
        ((FrameworkElement)content).Margin = new Thickness(((FrameworkElement)content).Margin.Left, 14, 0, ((FrameworkElement)content).Margin.Bottom);
        sp.Children.Add(content);
        var b = new Border { Child = sp, Margin = new Thickness(0, 16, 0, 0) };
        b.SetResourceReference(StyleProperty, "Card");
        return b;
    }

    static Border Tile(string title, string value, string glyph, Color tint, string? note = null)
    {
        var sp = new StackPanel();
        var head = new StackPanel { Orientation = Orientation.Horizontal };
        head.Children.Add(new TextBlock { Text = glyph, FontFamily = new FontFamily("Segoe Fluent Icons, Segoe MDL2 Assets"), FontSize = 11, Foreground = Theme.Brush(tint), VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 6, 0) });
        head.Children.Add(Text(title, 11, FontWeights.Medium, Theme.Muted));
        sp.Children.Add(head);
        var v = Text(value, 22, FontWeights.Bold, null, new Thickness(0, 6, 0, 0));
        v.FontFamily = new FontFamily("Segoe UI Variable Display, Segoe UI");
        sp.Children.Add(v);
        var n = Text(note ?? " ", 10, FontWeights.Normal, Theme.Faint, new Thickness(0, 4, 0, 0));
        n.ToolTip = note;
        sp.Children.Add(n);
        return new Border
        {
            Child = sp, Padding = new Thickness(14), Margin = new Thickness(5, 0, 5, 0), CornerRadius = new CornerRadius(12),
            Background = Theme.Brush(Colors.White, 0.035), BorderBrush = Theme.Brush(Colors.White, 0.08), BorderThickness = new Thickness(1),
        };
    }

    /// Sélecteur segmenté aux couleurs de l'app.
    static Border Segmented(string[] options, int selected, Action<int> changed)
    {
        var sp = new StackPanel { Orientation = Orientation.Horizontal };
        var buttons = new List<Button>();
        void Paint()
        {
            for (int i = 0; i < buttons.Count; i++)
            {
                var on = i == selected;
                var b = (Border)buttons[i].Content;
                b.Background = on ? Theme.Brush(Theme.Rgb(0.49, 0.42, 1.0), 0.16) : Brushes.Transparent;
                b.BorderBrush = on ? Theme.Brush(Theme.Violet, 0.35) : Brushes.Transparent;
                var t = (TextBlock)b.Child;
                t.FontWeight = on ? FontWeights.SemiBold : FontWeights.Normal;
                t.Foreground = Theme.Brush(on ? Theme.Text : Theme.Muted);
            }
        }
        for (int i = 0; i < options.Length; i++)
        {
            var idx = i;
            var b = new Button
            {
                Cursor = System.Windows.Input.Cursors.Hand,
                Template = (ControlTemplate)System.Windows.Markup.XamlReader.Parse(
                    "<ControlTemplate TargetType=\"Button\" xmlns=\"http://schemas.microsoft.com/winfx/2006/xaml/presentation\"><ContentPresenter/></ControlTemplate>"),
                Content = new Border { CornerRadius = new CornerRadius(12), BorderThickness = new Thickness(1), Padding = new Thickness(12, 4, 12, 4),
                    Child = new TextBlock { Text = options[i], FontSize = 12 } },
            };
            System.Windows.Automation.AutomationProperties.SetName(b, options[i]);
            b.Click += (_, _) => { selected = idx; Paint(); changed(idx); };
            buttons.Add(b);
            sp.Children.Add(b);
        }
        Paint();
        return new Border
        {
            Child = sp, Padding = new Thickness(3), CornerRadius = new CornerRadius(15), Background = Theme.Brush(Colors.Black, 0.25),
            BorderBrush = Theme.Brush(Colors.White, 0.08), BorderThickness = new Thickness(1), HorizontalAlignment = HorizontalAlignment.Left,
        };
    }
}
