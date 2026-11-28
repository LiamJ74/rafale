using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;

namespace Rafale;

/// « Envoyer vers… » : un fichier terminé vers un ou plusieurs stockages à la fois.
public sealed class SendToWindow : Window
{
    public SendToWindow(Finished item)
    {
        Title = L10n.T("Envoyer vers…");
        Width = 440; SizeToContent = SizeToContent.Height; ResizeMode = ResizeMode.NoResize;
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        SetResourceReference(BackgroundProperty, "SheetBg");
        SetResourceReference(ForegroundProperty, "Text");
        SetResourceReference(FontFamilyProperty, "UiFont");
        FontSize = 13; UseLayoutRounding = true;
        Dialogs.Sheet(this);

        var root = new StackPanel { Margin = new Thickness(22) };
        root.Children.Add(new TextBlock { Text = L10n.T("Envoyer vers…"), FontSize = 17, FontWeight = FontWeights.Bold });
        root.Children.Add(new TextBlock { Text = item.Name, FontSize = 12, Margin = new Thickness(0, 8, 0, 12), Foreground = Theme.Brush(Theme.Muted), TextTrimming = TextTrimming.CharacterEllipsis });

        var boxes = new List<(CheckBox box, CloudStorage s)>();
        var storages = Cloud.Shared.Storages;
        if (storages.Count == 0)
            root.Children.Add(new TextBlock { Text = L10n.T("Aucun stockage configuré"), Foreground = Theme.Brush(Theme.Faint), Margin = new Thickness(0, 16, 0, 16), HorizontalAlignment = HorizontalAlignment.Center });
        foreach (var s in storages)
        {
            var row = new DockPanel { Margin = new Thickness(0, 4, 0, 4) };
            var box = new CheckBox { IsChecked = storages.Count == 1, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 10, 0) };
            box.SetResourceReference(StyleProperty, "Switch");
            System.Windows.Automation.AutomationProperties.SetName(box, s.DisplayName);
            row.Children.Add(box);
            row.Children.Add(new TextBlock { Text = s.DisplayName, VerticalAlignment = VerticalAlignment.Center });
            row.Children.Add(new TextBlock { Text = "  " + s.KindTitle, FontSize = 11, Foreground = Theme.Brush(Theme.Faint), VerticalAlignment = VerticalAlignment.Center });
            boxes.Add((box, s));
            root.Children.Add(row);
        }

        var bar = new DockPanel { Margin = new Thickness(0, 16, 0, 0), LastChildFill = false };
        var send = new Button { Content = L10n.T("Envoyer"), IsDefault = true, Margin = new Thickness(8, 0, 0, 0) };
        send.SetResourceReference(StyleProperty, "Primary");
        var cancel = new Button { Content = L10n.T("Annuler"), IsCancel = true };
        cancel.SetResourceReference(StyleProperty, "Secondary");
        DockPanel.SetDock(send, Dock.Right); DockPanel.SetDock(cancel, Dock.Right);
        bar.Children.Add(send); bar.Children.Add(cancel);
        if (storages.Count == 0)
        {
            var conf = new Button { Content = L10n.T("Configurer un stockage") };
            conf.SetResourceReference(StyleProperty, "Secondary");
            conf.Click += (_, _) => { Close(); new SettingsWindow { Owner = Application.Current.MainWindow?.IsVisible == true ? Application.Current.MainWindow : null }.ShowDialog(); };
            bar.Children.Add(conf);
        }
        void Sync() => send.IsEnabled = boxes.Any(b => b.box.IsChecked == true);
        foreach (var (b, _) in boxes) b.Click += (_, _) => Sync();
        Sync();
        send.Click += (_, _) =>
        {
            foreach (var (b, s) in boxes.Where(b => b.box.IsChecked == true)) Cloud.Shared.Upload(item.Path, item.Name, s);
            Close();
        };
        root.Children.Add(bar);
        Content = root;
    }
}
