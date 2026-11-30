using System.Windows;

namespace Rafale;

public partial class ExtensionWindow : Window
{
    public ExtensionWindow()
    {
        InitializeComponent();
        Dialogs.Sheet(this);
        PathBox.Text = Integration.ExtensionDir;
    }

    void Copy_Click(object s, RoutedEventArgs e) => MainWindow.Copy("chrome://extensions");
    void Show_Click(object s, RoutedEventArgs e) => MainWindow.Reveal(Integration.ExtensionDir);
}
