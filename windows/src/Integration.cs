using System.Linq;
using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Text.Json;
using Microsoft.Win32;

namespace Rafale;

/// Intégration Windows, tout dans HKCU (pas besoin d'admin) : rafale://, magnet:, .torrent,
/// et déclaration du host native messaging auprès de Chrome / Brave / Edge.
static class Integration
{
    public const string HostName = "com.liamj74.rafale";
    const string OldHostName = "com.liam.rafale";   // ancien nom, nettoyé au démarrage
    public const string ChromeExtensionId = "dkiljjhljialmobebpknmeofpdcilllm";   // fixé par "key" dans extension/manifest.json
    /// Extension autorisée : chargée depuis le dossier (ID fixé par "key"), Edge Add-ons, Chrome Web Store
    static readonly string[] ExtensionIds = [ChromeExtensionId, "lihheeahhabbdlcpndgbbblikcnnghdl", "paelfkfgihidmlcjbjpimmgagaipncfe"];

    static readonly string[] browserKeys =
    [
        @"Software\Google\Chrome\NativeMessagingHosts",
        @"Software\BraveSoftware\Brave-Browser\NativeMessagingHosts",
        @"Software\Microsoft\Edge\NativeMessagingHosts",
        @"Software\Chromium\NativeMessagingHosts",
        @"Software\Vivaldi\NativeMessagingHosts",
        @"Software\Opera Software\NativeMessagingHosts",
    ];

    static string Exe => Environment.ProcessPath!;
    public static string ExtensionDir => Path.Combine(AppContext.BaseDirectory, "extension");

    [DllImport("shell32.dll")]
    static extern void SHChangeNotify(int eventId, int flags, IntPtr a, IntPtr b);

    /// Idempotent : rejoué à chaque lancement pour suivre l'emplacement de l'exe.
    public static void Register()
    {
        try
        {
            var open = $"\"{Exe}\" \"%1\"";
            var icon = $"\"{Exe}\",0";
            using var classes = Registry.CurrentUser.CreateSubKey(@"Software\Classes");

            Protocol(classes, "rafale", "URL:Rafale", open, icon);
            Protocol(classes, "Rafale.magnet", "URL:Magnet (Rafale)", open, icon);

            // magnet: une seule fois, comme sur Mac (modifiable ensuite dans les applis par défaut)
            using (var state = Registry.CurrentUser.CreateSubKey(@"Software\Rafale"))
            {
                if (state.GetValue("magnetHandlerSet") == null)
                {
                    Protocol(classes, "magnet", "URL:Magnet", open, icon);
                    state.SetValue("magnetHandlerSet", 1);
                }
                else if (((string?)Registry.GetValue(@"HKEY_CURRENT_USER\Software\Classes\magnet\shell\open\command", "", null))?.Contains("Rafale", StringComparison.OrdinalIgnoreCase) == true)
                    Protocol(classes, "magnet", "URL:Magnet", open, icon);   // toujours à nous : on met le chemin à jour
            }

            using (var k = classes.CreateSubKey("Rafale.torrent"))
            {
                k.SetValue("", "Torrent");
                using var di = k.CreateSubKey("DefaultIcon"); di.SetValue("", icon);
                using var cmd = k.CreateSubKey(@"shell\open\command"); cmd.SetValue("", open);
            }
            using (var t = classes.CreateSubKey(".torrent"))
            {
                var cur = t.GetValue("") as string;
                if (string.IsNullOrEmpty(cur)) t.SetValue("", "Rafale.torrent");
                using var ow = t.CreateSubKey("OpenWithProgids"); ow.SetValue("Rafale.torrent", Array.Empty<byte>(), RegistryValueKind.None);
            }

            // Visible dans Paramètres > Applications par défaut
            using (var cap = Registry.CurrentUser.CreateSubKey(@"Software\Rafale\Capabilities"))
            {
                cap.SetValue("ApplicationName", "Rafale");
                cap.SetValue("ApplicationDescription", "Rafale");
                cap.SetValue("ApplicationIcon", icon);
                using var u = cap.CreateSubKey("URLAssociations"); u.SetValue("magnet", "Rafale.magnet");
                using var f = cap.CreateSubKey("FileAssociations"); f.SetValue(".torrent", "Rafale.torrent");
            }
            using (var ra = Registry.CurrentUser.CreateSubKey(@"Software\RegisteredApplications"))
                ra.SetValue("Rafale", @"Software\Rafale\Capabilities");

            // Nom affiché des notifications
            using (var aumid = classes.CreateSubKey($@"AppUserModelId\{Program.AppId}"))
                aumid.SetValue("DisplayName", "Rafale");

            InstallNativeHost();
            SHChangeNotify(0x08000000, 0, IntPtr.Zero, IntPtr.Zero);   // SHCNE_ASSOCCHANGED
        }
        catch { /* l'app reste utilisable sans intégration */ }
    }

    static void Protocol(RegistryKey classes, string name, string title, string open, string icon)
    {
        using var k = classes.CreateSubKey(name);
        k.SetValue("", title);
        k.SetValue("URL Protocol", "");
        using var di = k.CreateSubKey("DefaultIcon"); di.SetValue("", icon);
        using var cmd = k.CreateSubKey(@"shell\open\command"); cmd.SetValue("", open);
    }

    public static void InstallNativeHost()
    {
        var manifest = Path.Combine(Store.Support, $"{HostName}.json");
        File.WriteAllText(manifest, JsonSerializer.Serialize(new
        {
            name = HostName, description = "Rafale", path = Exe, type = "stdio",
            allowed_origins = ExtensionIds.Select(id => $"chrome-extension://{id}/").ToArray(),
        }, new JsonSerializerOptions { WriteIndented = true }));
        foreach (var b in browserKeys)
        {
            using var k = Registry.CurrentUser.CreateSubKey($@"{b}\{HostName}");
            k.SetValue("", manifest);
            Registry.CurrentUser.DeleteSubKeyTree($@"{b}\{OldHostName}", false);
        }
        try { File.Delete(Path.Combine(Store.Support, $"{OldHostName}.json")); } catch { }
    }
}
