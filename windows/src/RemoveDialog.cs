using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace Rafale;

/// Confirmation stylée avant de retirer un téléchargement : garder le fichier, le supprimer, ou annuler.
static class RemoveDialog
{
    /// "keep", "delete" ou null (annulé). Sans question si l'utilisateur a choisi « Ne plus demander ».
    public static string? Ask(Window? owner, string name, bool finished, bool all = false)
    {
        var mode = Store.Shared.Settings.RemoveMode;
        if (!all && mode is "keep" or "delete") return mode;

        string? choice = null;
        var w = new Window
        {
            Title = "Rafale", Width = 460, SizeToContent = SizeToContent.Height, ResizeMode = ResizeMode.NoResize,
            WindowStartupLocation = owner != null ? WindowStartupLocation.CenterOwner : WindowStartupLocation.CenterScreen,
            Owner = owner, FontSize = 13, UseLayoutRounding = true,
        };
        w.SetResourceReference(Window.BackgroundProperty, "SheetBg");
        w.SetResourceReference(Window.ForegroundProperty, "Text");
        w.SetResourceReference(Window.FontFamilyProperty, "UiFont");
        Dialogs.Sheet(w);

        var root = new StackPanel { Margin = new Thickness(22) };
        var head = new DockPanel();
        head.Children.Add(new Border
        {
            Width = 40, Height = 40, CornerRadius = new CornerRadius(11), Background = Theme.Brush("danger", 0.14),
            BorderBrush = Theme.Brush("danger", 0.28), BorderThickness = new Thickness(1), Margin = new Thickness(0, 0, 14, 0), VerticalAlignment = VerticalAlignment.Top,
            Child = new TextBlock { Text = "\uE74D", FontFamily = new FontFamily("Segoe Fluent Icons, Segoe MDL2 Assets"), FontSize = 16,
                Foreground = Theme.Brush("danger"), HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center },
        });
        var texts = new StackPanel();
        texts.Children.Add(new TextBlock { Text = L10n.T(all ? "Tout supprimer ?" : "Supprimer aussi le fichier ?"), FontSize = 16, FontWeight = FontWeights.Bold });
        texts.Children.Add(new TextBlock { Text = name, FontSize = 12, Foreground = Theme.Brush("muted"), Margin = new Thickness(0, 4, 0, 0), TextTrimming = TextTrimming.CharacterEllipsis, ToolTip = name, Visibility = name == "" ? Visibility.Collapsed : Visibility.Visible });
        texts.Children.Add(new TextBlock
        {
            Text = L10n.T(all ? "Les téléchargements en cours, en pause et en erreur sont arrêtés. Les fichiers partiels ne peuvent pas être récupérés s'ils sont supprimés." : finished ? "Le fichier part dans la Corbeille." : "Le fichier partiel et son fichier .aria2 seront effacés."),
            FontSize = 12, Foreground = Theme.Brush("faint"), Margin = new Thickness(0, 8, 0, 0), TextWrapping = TextWrapping.Wrap,
        });
        head.Children.Add(texts);
        root.Children.Add(head);

        var never = new CheckBox { VerticalAlignment = VerticalAlignment.Center };
        never.SetResourceReference(FrameworkElement.StyleProperty, "Switch");
        System.Windows.Automation.AutomationProperties.SetName(never, L10n.T("Ne plus demander"));
        var neverRow = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(54, 16, 0, 0) };
        neverRow.Children.Add(never);
        neverRow.Children.Add(new TextBlock { Text = L10n.T("Ne plus demander"), FontSize = 12, Foreground = Theme.Brush("muted"), Margin = new Thickness(10, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center });
        if (!all) root.Children.Add(neverRow);

        var bar = new DockPanel { Margin = new Thickness(0, 20, 0, 0), LastChildFill = false };
        Button B(string text, string style, string? result)
        {
            var b = new Button { Content = L10n.T(text), Margin = new Thickness(8, 0, 0, 0) };
            b.SetResourceReference(FrameworkElement.StyleProperty, style);
            b.Click += (_, _) =>
            {
                choice = result;
                if (result != null && never.IsChecked == true) Store.Shared.UpdateSettings(x => x.RemoveMode = result);
                w.Close();
            };
            DockPanel.SetDock(b, Dock.Right);
            return b;
        }
        var del = B(all ? "Supprimer aussi les fichiers" : "Supprimer le fichier", "Secondary", "delete");
        del.Foreground = Theme.Brush("danger");
        del.BorderBrush = Theme.Brush("danger", 0.4);
        var keep = B(all ? "Retirer tout de la liste" : "Retirer de la liste", "Primary", "keep");
        keep.IsDefault = true;
        var cancel = B("Annuler", "Secondary", null);
        cancel.IsCancel = true;
        cancel.Margin = new Thickness(0);
        bar.Children.Add(del); bar.Children.Add(keep);
        DockPanel.SetDock(cancel, Dock.Left);
        bar.Children.Add(cancel);
        root.Children.Add(bar);
        w.Content = root;
        w.ShowDialog();
        return choice;
    }

    /// Fichier (ou dossier de torrent) terminé → Corbeille.
    public static void Recycle(string path)
    {
        try
        {
            if (System.IO.Directory.Exists(path))
                Microsoft.VisualBasic.FileIO.FileSystem.DeleteDirectory(path, Microsoft.VisualBasic.FileIO.UIOption.OnlyErrorDialogs, Microsoft.VisualBasic.FileIO.RecycleOption.SendToRecycleBin);
            else if (System.IO.File.Exists(path))
                Microsoft.VisualBasic.FileIO.FileSystem.DeleteFile(path, Microsoft.VisualBasic.FileIO.UIOption.OnlyErrorDialogs, Microsoft.VisualBasic.FileIO.RecycleOption.SendToRecycleBin);
        }
        catch (System.OperationCanceledException) { }
        catch (System.Exception e) { Program.Notify(L10n.T("Suppression impossible"), e.Message); }
    }
}
