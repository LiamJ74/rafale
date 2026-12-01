import Foundation

/// Déclare rafale-host auprès des navigateurs (manifests native messaging).
enum NativeHost {
    static let name = "com.liamj74.rafale"   // = com.LiamJ74.rafale : Chrome exige des minuscules
    static let legacyName = "com.liam.rafale"
    static let chromeExtensionID = "dkiljjhljialmobebpknmeofpdcilllm"   // fixé par "key" dans extension/manifest.json
    /// Extension autorisée : chargée depuis le dossier (ID fixé par "key"), Edge Add-ons, Chrome Web Store
    static let edgeStoreURL = URL(string: "https://microsoftedge.microsoft.com/addons/detail/lihheeahhabbdlcpndgbbblikcnnghdl")!
    static let extensionIDs = [chromeExtensionID, "lihheeahhabbdlcpndgbbblikcnnghdl", "paelfkfgihidmlcjbjpimmgagaipncfe"]

    static let chromiumDirs = [
        "Google/Chrome", "Google/Chrome Beta", "Chromium", "BraveSoftware/Brave-Browser",
        "Vivaldi", "Microsoft Edge", "Arc/User Data", "Google/Chrome Canary", "Chromium Beta",
        "com.operasoftware.Opera", "com.operasoftware.OperaGX", "Yandex/YandexBrowser", "Comet",
    ]

    static var hostPath: String {
        Bundle.main.bundleURL.appendingPathComponent("Contents/MacOS/rafale-host").path
    }

    /// Copie hors du paquet .app : le Finder et le sélecteur « Charger l'extension non empaquetée » n'entrent pas dans un .app.
    static var extensionDir: URL? {
        guard let src = Bundle.main.resourceURL?.appendingPathComponent("extension") else { return nil }
        let dst = Store.supportDir.appendingPathComponent("extension")
        let fm = FileManager.default
        try? fm.removeItem(at: dst)
        return (try? fm.copyItem(at: src, to: dst)) != nil ? dst : nil
    }

    static func install() {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let chrome: [String: Any] = [
            "name": name, "description": "Rafale", "path": hostPath, "type": "stdio",
            "allowed_origins": extensionIDs.map { "chrome-extension://\($0)/" },
        ]
        for d in chromiumDirs { write(chrome, browserDir: support.appendingPathComponent(d)) }
    }

    private static func write(_ manifest: [String: Any], browserDir: URL) {
        let fm = FileManager.default
        guard fm.fileExists(atPath: browserDir.path) else { return }  // navigateur absent
        let dir = browserDir.appendingPathComponent("NativeMessagingHosts")
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        if let d = try? JSONSerialization.data(withJSONObject: manifest, options: [.prettyPrinted, .withoutEscapingSlashes]) {
            try? d.write(to: dir.appendingPathComponent("\(name).json"))
        }
        try? fm.removeItem(at: dir.appendingPathComponent("\(legacyName).json"))   // ancien nom
    }
}
