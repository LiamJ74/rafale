using System;
using System.Windows;
using System.Windows.Markup;

namespace Rafale;

sealed class App : Application
{
    public MainWindow? Main;
    bool toldBackground;

    public App()
    {
        ShutdownMode = ShutdownMode.OnExplicitShutdown;   // fermer la fenêtre ne coupe pas les téléchargements
        // une erreur d'interface ne doit pas arrêter les téléchargements : on la note et on continue
        DispatcherUnhandledException += (_, e) => { Log(e.Exception); e.Handled = true; };
        AppDomain.CurrentDomain.UnhandledException += (_, e) => Log(e.ExceptionObject);
        Resources.MergedDictionaries.Add(new ResourceDictionary { Source = new Uri("/Rafale;component/Theme.xaml", UriKind.Relative) });
    }

    static void Log(object e)
    {
        try { System.IO.File.AppendAllText(System.IO.Path.Combine(Store.Support, "erreurs.log"), $"{DateTime.Now:s} {e}\n\n"); } catch { }
    }

    public void ShowMain()
    {
        if (Main == null)
        {
            Main = new MainWindow();
            Main.Closing += (_, e) =>
            {
                e.Cancel = true;
                Main.Hide();
                if (!toldBackground)
                {
                    toldBackground = true;
                    Program.Notify(L10n.T("Rafale continue en arrière-plan"),
                        L10n.T("Les téléchargements continuent. Pour quitter, clic droit sur l'icône Rafale près de l'horloge."));
                }
            };
        }
        Main.Show();
        if (Main.WindowState == WindowState.Minimized) Main.WindowState = WindowState.Normal;
        Main.Activate();
    }
}

/// {local:T 'texte français'} → texte traduit.
public sealed class TExtension(string key) : MarkupExtension
{
    public override object ProvideValue(IServiceProvider sp) => L10n.T(key);
}
