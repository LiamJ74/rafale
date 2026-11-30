using System;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace Rafale;

/// Compteur « − n + » compact (NumberStepper de la version Mac).
public sealed class NumberStepper : Border
{
    readonly TextBlock label = new() { Width = 34, TextAlignment = TextAlignment.Center, FontWeight = FontWeights.Bold, FontSize = 13, VerticalAlignment = VerticalAlignment.Center };
    readonly Button minus, plus;
    int value;
    public int Min { get; set; } = 1;
    public int Max { get; set; } = 16;
    public event Action<int>? ValueChanged;

    public int Value
    {
        get => value;
        set
        {
            this.value = Math.Clamp(value, Min, Max);
            label.Text = $"{this.value}";
            minus.IsEnabled = this.value > Min;
            plus.IsEnabled = this.value < Max;
        }
    }

    public NumberStepper()
    {
        Padding = new Thickness(3);
        CornerRadius = new CornerRadius(15);
        Background = Theme.Brush("recess");
        BorderBrush = Theme.Brush("stroke");
        BorderThickness = new Thickness(1);
        HorizontalAlignment = HorizontalAlignment.Right;
        minus = Step("\uE738", -1, "−");
        plus = Step("\uE710", +1, "+");
        var row = new StackPanel { Orientation = Orientation.Horizontal };
        row.Children.Add(minus); row.Children.Add(label); row.Children.Add(plus);
        Child = row;
        Value = 1;
    }

    Button Step(string glyph, int delta, string name)
    {
        var b = new Button { Content = glyph, Width = 24, Height = 24, FontSize = 10 };
        b.SetResourceReference(StyleProperty, "Round");
        System.Windows.Automation.AutomationProperties.SetName(b, name);
        b.Click += (_, _) => { Value += delta; ValueChanged?.Invoke(Value); };
        return b;
    }
}

static class Dialogs
{
    public static string? ChooseFolder(string start, Window? owner)
    {
        var d = new Microsoft.Win32.OpenFolderDialog { InitialDirectory = start };
        return d.ShowDialog(owner) == true ? d.FolderName : null;
    }

    /// Réglages communs aux petites fenêtres (feuilles) sombres.
    public static void Sheet(Window w)
    {
        Theme.TitleBar(w, "sheet");
        w.SourceInitialized += (_, _) => w.ShowInTaskbar = w.Owner == null;
        w.KeyDown += (_, e) => { if (e.Key == System.Windows.Input.Key.Escape) w.Close(); };
    }
}

/// Liste « Destination » : ce PC ou un stockage (téléchargement direct dedans).
static class Destinations
{
    public static void Fill(System.Windows.Controls.ComboBox box, FrameworkElement row)
    {
        var items = new System.Collections.Generic.List<object> { L10n.T("Ce PC (dossier ci-dessous)") };
        foreach (var s in Cloud.Shared.Storages) items.Add(new StorageItem(s));
        box.ItemsSource = items;
        box.SelectedIndex = 0;
        row.Visibility = Cloud.Shared.Storages.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    public static CloudStorage? Selected(System.Windows.Controls.ComboBox box) => (box.SelectedItem as StorageItem)?.Storage;

    /// Sélectionne le stockage [id] s'il existe encore.
    public static bool Select(System.Windows.Controls.ComboBox box, string? id)
    {
        var it = box.Items.OfType<StorageItem>().FirstOrDefault(x => x.Storage.Id.ToString() == id);
        if (it != null) box.SelectedItem = it;
        return it != null;
    }

    sealed record StorageItem(CloudStorage Storage)
    {
        public override string ToString() => $"{Storage.DisplayName}  ·  {Storage.KindTitle}";
    }
}
