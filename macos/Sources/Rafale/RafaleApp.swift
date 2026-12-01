import AppKit
import SwiftUI
import UserNotifications

@main
struct RafaleApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) var delegate
    @StateObject private var store = Store.shared
    @StateObject private var cloud = Cloud.shared

    init() {
        // `Rafale --selftest` : vérifie la signature SigV4 avec les vecteurs AWS, puis quitte
        if CommandLine.arguments.contains("--selftest") { exit([SigV4.selfTest(), CloudCheck.selfTest(), RulesCheck.selfTest()].allSatisfy { $0 } ? 0 : 1) }
        if let code = CloudCheck.run(CommandLine.arguments) { exit(code) }
    }

    var body: some Scene {
        Window("Rafale", id: "main") {
            ContentView().environmentObject(store).environmentObject(cloud)
                .ignoresSafeArea(.container, edges: .top)
        }
        .windowStyle(.hiddenTitleBar)
        .defaultSize(width: 1060, height: 680)
        .commands {
            CommandGroup(replacing: .newItem) {
                Button("Ajouter des liens…") { store.showAdd = true }.keyboardShortcut("n")
            }
            CommandGroup(after: .textEditing) {
                Button("Rechercher") { store.focusSearch = true }.keyboardShortcut("f")
            }
        }
        Settings { SettingsView().environmentObject(store).environmentObject(cloud) }
        // icône dans la barre des menus : fenêtre fermée ou réduite, Rafale vit ici et quitte le Dock
        MenuBarExtra {
            MenuBarMenu().environmentObject(store)
        } label: {
            Image(systemName: store.activeCount > 0 ? "arrow.down.circle.fill" : "arrow.down.circle")
        }
    }
}

struct MenuBarMenu: View {
    @EnvironmentObject var store: Store
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        Button("Afficher Rafale") { AppDelegate.show(openWindow) }
        Text("\(store.activeCount) en cours  ·  \(fmtSpeed(store.totalSpeed))")
        Divider()
        Button("Ajouter des liens…") { AppDelegate.show(openWindow); store.showAdd = true }
        Button("Tout suspendre") { Task { await store.pauseAll() } }
        Button("Tout reprendre") { Task { await store.resumeAll() } }
        Divider()
        Button("Quitter Rafale") { NSApp.terminate(nil) }.keyboardShortcut("q")
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate, UNUserNotificationCenterDelegate {
    func applicationDidFinishLaunching(_ n: Notification) {
        let c = UNUserNotificationCenter.current()
        c.delegate = self
        c.requestAuthorization(options: [.alert, .sound]) { _, _ in }
        NativeHost.install()
        _ = NativeHost.extensionDir  // copie à jour : « Recharger » dans le navigateur prend la nouvelle version
        MainActor.assumeIsolated { Themes.shared.updateDockIcon() }
        // une seule fois : Rafale devient l'app par défaut des liens magnet (modifiable ensuite)
        if !UserDefaults.standard.bool(forKey: "magnetHandlerSet") {
            LSSetDefaultHandlerForURLScheme("magnet" as CFString, "com.LiamJ74.rafale" as CFString)
            UserDefaults.standard.set(true, forKey: "magnetHandlerSet")
        }
        Task { @MainActor in Store.shared.start() }
        let nc = NotificationCenter.default
        // fermeture de la fenêtre principale : plus d'icône dans le Dock, seulement dans la barre des menus
        nc.addObserver(forName: NSWindow.willCloseNotification, object: nil, queue: .main) { n in
            guard Self.isMain(n.object as? NSWindow) else { return }
            NSApp.setActivationPolicy(.accessory)
        }
        // le bouton jaune (et ⌘M) range la fenêtre dans la barre des menus au lieu du Dock
        nc.addObserver(forName: NSWindow.didBecomeMainNotification, object: nil, queue: .main) { n in
            guard let w = n.object as? NSWindow, Self.isMain(w), let b = w.standardWindowButton(.miniaturizeButton) else { return }
            b.target = self; b.action = #selector(self.hideToMenuBar(_:))
        }
    }

    static func isMain(_ w: NSWindow?) -> Bool { w?.identifier?.rawValue.hasPrefix("main") == true }

    @objc func hideToMenuBar(_ sender: Any?) {
        NSApp.windows.filter { Self.isMain($0) }.forEach { $0.orderOut(nil) }
        NSApp.setActivationPolicy(.accessory)
    }

    @MainActor static func show(_ openWindow: OpenWindowAction) {
        NSApp.setActivationPolicy(.regular)
        Themes.shared.updateDockIcon()
        if let w = NSApp.windows.first(where: isMain) { w.makeKeyAndOrderFront(nil) } else { openWindow(id: "main") }
        NSApp.activate()
    }

    func application(_ app: NSApplication, open urls: [URL]) {
        Task { @MainActor in urls.forEach { Store.shared.handle(url: $0) } }
    }

    func applicationWillTerminate(_ n: Notification) {
        MainActor.assumeIsolated { Store.shared.stop() }
    }

    // fermer la fenêtre ne coupe pas les téléchargements
    func applicationShouldTerminateAfterLastWindowClosed(_ s: NSApplication) -> Bool { false }

    // afficher les notifications même app au premier plan
    func userNotificationCenter(_ c: UNUserNotificationCenter, willPresent n: UNNotification,
                                withCompletionHandler h: @escaping (UNNotificationPresentationOptions) -> Void) {
        h([.banner, .sound])
    }
}
