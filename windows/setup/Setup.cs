using System;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

/// Installe Rafale pour l'utilisateur courant (sans admin) dans %LOCALAPPDATA%\Programs\Rafale,
/// crée le raccourci du menu Démarrer et l'entrée « Applications installées ». `/uninstall` désinstalle, `/S` = silencieux.
static class Setup
{
    static readonly string Dst = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", "Rafale");
    static readonly string Lnk = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), "Rafale.lnk");
    const string Key = @"Software\Microsoft\Windows\CurrentVersion\Uninstall\Rafale";
    static bool fr = Thread.CurrentThread.CurrentUICulture.TwoLetterISOLanguageName == "fr";
    static string T(string f, string e) => fr ? f : e;

    [STAThread]
    static int Main(string[] args)
    {
        bool silent = args.Any(a => a.Equals("/S", StringComparison.OrdinalIgnoreCase));
        try
        {
            if (args.Any(a => a.Equals("/uninstall", StringComparison.OrdinalIgnoreCase))) return Uninstall(silent);
            if (!silent && MessageBox.Show(T($"Installer Rafale dans {Dst} ?", $"Install Rafale to {Dst}?"), "Rafale",
                    MessageBoxButtons.OKCancel, MessageBoxIcon.Question) != DialogResult.OK) return 1;
            StopRunning();
            Directory.CreateDirectory(Dst);
            using (var z = new ZipArchive(Assembly.GetExecutingAssembly().GetManifestResourceStream("payload.zip")))
                foreach (var e in z.Entries)
                {
                    var p = Path.GetFullPath(Path.Combine(Dst, e.FullName));
                    if (!p.StartsWith(Dst + Path.DirectorySeparatorChar)) continue;
                    if (e.FullName.EndsWith("/")) { Directory.CreateDirectory(p); continue; }
                    Directory.CreateDirectory(Path.GetDirectoryName(p));
                    e.ExtractToFile(p, true);
                }
            var exe = Path.Combine(Dst, "Rafale.exe");
            var un = Path.Combine(Dst, "uninstall.exe");
            if (!string.Equals(Assembly.GetExecutingAssembly().Location, un, StringComparison.OrdinalIgnoreCase))
                File.Copy(Assembly.GetExecutingAssembly().Location, un, true);
            Shortcut(exe);
            using (var k = Registry.CurrentUser.CreateSubKey(Key))
            {
                k.SetValue("DisplayName", "Rafale");
                k.SetValue("DisplayIcon", exe);
                k.SetValue("DisplayVersion", FileVersionInfo.GetVersionInfo(exe).ProductVersion ?? "");
                k.SetValue("Publisher", "LiamJ74");
                k.SetValue("InstallLocation", Dst);
                k.SetValue("UninstallString", $"\"{un}\" /uninstall");
                k.SetValue("QuietUninstallString", $"\"{un}\" /uninstall /S");
                k.SetValue("NoModify", 1); k.SetValue("NoRepair", 1);
            }
            // premier lancement : enregistre rafale://, magnet:, .torrent et le host natif (HKCU)
            Process.Start(new ProcessStartInfo(exe) { WorkingDirectory = Dst, UseShellExecute = true });
            return 0;
        }
        catch (Exception x)
        {
            if (!silent) MessageBox.Show(x.Message, "Rafale", MessageBoxButtons.OK, MessageBoxIcon.Error);
            return 2;
        }
    }

    /// Arrêt propre (aria2 sauvegarde sa session), puis arrêt forcé de ce qui tourne depuis le dossier d'installation.
    static void StopRunning()
    {
        var exe = Path.Combine(Dst, "Rafale.exe");
        if (File.Exists(exe)) { Process.Start(exe, "--quit")?.WaitForExit(10000); Thread.Sleep(3000); }
        foreach (var name in new[] { "Rafale", "aria2c" })
            foreach (var p in Process.GetProcessesByName(name))
                try { if (p.MainModule.FileName.StartsWith(Dst, StringComparison.OrdinalIgnoreCase)) { p.Kill(); p.WaitForExit(5000); } } catch { }
    }

    static void Shortcut(string exe)
    {
        var t = Type.GetTypeFromProgID("WScript.Shell");
        var sh = Activator.CreateInstance(t);
        var s = t.InvokeMember("CreateShortcut", BindingFlags.InvokeMethod, null, sh, new object[] { Lnk });
        var st = s.GetType();
        st.InvokeMember("TargetPath", BindingFlags.SetProperty, null, s, new object[] { exe });
        st.InvokeMember("WorkingDirectory", BindingFlags.SetProperty, null, s, new object[] { Dst });
        st.InvokeMember("Save", BindingFlags.InvokeMethod, null, s, null);
    }

    static int Uninstall(bool silent)
    {
        if (!silent && MessageBox.Show(T("Désinstaller Rafale ? Vos téléchargements ne sont pas supprimés.", "Uninstall Rafale? Your downloads are kept."),
                "Rafale", MessageBoxButtons.OKCancel, MessageBoxIcon.Question) != DialogResult.OK) return 1;
        StopRunning();
        File.Delete(Lnk);
        Registry.CurrentUser.DeleteSubKeyTree(Key, false);
        // ponytail: les associations rafale://, magnet:, .torrent et le host natif écrits par Rafale.exe restent dans HKCU
        // le dossier contient uninstall.exe en cours d'exécution : effacement différé par cmd
        Process.Start(new ProcessStartInfo("cmd.exe", $"/c timeout /t 2 /nobreak >nul & rmdir /s /q \"{Dst}\"")
            { CreateNoWindow = true, UseShellExecute = false, WorkingDirectory = Path.GetTempPath() });
        return 0;
    }
}
