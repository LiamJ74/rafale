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
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate, UNUserNotificationCenterDelegate {
    func applicationDidFinishLaunching(_ n: Notification) {
        let c = UNUserNotificationCenter.current()
        c.delegate = self
        c.requestAuthorization(options: [.alert, .sound]) { _, _ in }
        NativeHost.install()
        MainActor.assumeIsolated { Themes.shared.updateDockIcon() }
        // une seule fois : Rafale devient l'app par défaut des liens magnet (modifiable ensuite)
        if !UserDefaults.standard.bool(forKey: "magnetHandlerSet") {
            LSSetDefaultHandlerForURLScheme("magnet" as CFString, "com.LiamJ74.rafale" as CFString)
            UserDefaults.standard.set(true, forKey: "magnetHandlerSet")
        }
        Task { @MainActor in Store.shared.start() }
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
