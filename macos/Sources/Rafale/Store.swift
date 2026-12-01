import AppKit
import CryptoKit
import Foundation
import UserNotifications

struct AppSettings: Codable, Equatable {
    var defaultDir = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0].path
    var maxConcurrent = 3
    var connections = 8
    var speedLimitKBs: Int? = nil
    var organize = false
    // torrents (façon uTorrent)
    var seedEnabled = false
    var seedRatio = 1.0                 // 0 = sans limite de ratio
    var seedMinutes = 0                 // 0 = sans limite de durée
    var listenPort = 6881
    var dht = true
    var lpd = true
    var pex = true
    var forceEncryption = false
    var maxPeers = 55
    var uploadLimitKBs: Int? = nil
    var extraTrackers = ""
    var defaultStorage = ""             // id d'un stockage « téléchargement direct », vide = dossier local
    var removeChoice = ""               // retirer un téléchargement : "" = demander, "keep" = garder le fichier, "delete"
    var theme = "auto"                  // "auto" (suit le système) ou id d'un thème de docs/themes.json
    var askBeforeDownload = true        // false : les captures démarrent aussitôt, avec un simple avis « lancé »
    // planificateur : plages horaires avec leur limite ; hors plage, speedLimitKBs
    var slots: [Slot] = []
    var offPeakOnly = false
    // fin d'un téléchargement local : SHA-256, extraction des archives
    var hashOnDone = true
    var autoExtract = false
    var extractDelete = false
    var siteRules: [SiteRule] = []

    init() {}
    /// Champs absents des anciens settings.json → valeur par défaut (le Codable synthétisé échouerait).
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        let z = AppSettings()
        func v<T: Decodable>(_ k: CodingKeys, _ def: T) -> T { (try? c.decodeIfPresent(T.self, forKey: k)) ?? def }
        defaultDir = v(.defaultDir, z.defaultDir); maxConcurrent = v(.maxConcurrent, z.maxConcurrent)
        connections = v(.connections, z.connections); speedLimitKBs = v(.speedLimitKBs, z.speedLimitKBs)
        organize = v(.organize, z.organize); seedEnabled = v(.seedEnabled, z.seedEnabled)
        seedRatio = v(.seedRatio, z.seedRatio); seedMinutes = v(.seedMinutes, z.seedMinutes)
        listenPort = v(.listenPort, z.listenPort); dht = v(.dht, z.dht); lpd = v(.lpd, z.lpd); pex = v(.pex, z.pex)
        forceEncryption = v(.forceEncryption, z.forceEncryption); maxPeers = v(.maxPeers, z.maxPeers)
        uploadLimitKBs = v(.uploadLimitKBs, z.uploadLimitKBs); extraTrackers = v(.extraTrackers, z.extraTrackers)
        defaultStorage = v(.defaultStorage, z.defaultStorage); removeChoice = v(.removeChoice, z.removeChoice)
        theme = v(.theme, z.theme); askBeforeDownload = v(.askBeforeDownload, z.askBeforeDownload)
        slots = v(.slots, z.slots); offPeakOnly = v(.offPeakOnly, z.offPeakOnly); hashOnDone = v(.hashOnDone, z.hashOnDone)
        autoExtract = v(.autoExtract, z.autoExtract); extractDelete = v(.extractDelete, z.extractDelete)
        siteRules = v(.siteRules, z.siteRules)
    }

    /// Limite aria2 effective maintenant (plage du planificateur, sinon limite globale).
    var limitArg: String { limitAt(minuteNow()).map { "\($0)K" } ?? "0" }
    var uploadArg: String { uploadLimitKBs.map { "\($0)K" } ?? "0" }

    /// Options torrent modifiables à chaud (aria2.changeGlobalOption) ; s'appliquent aux nouveaux torrents.
    var torrentOptions: [String: String] {
        let trackers = extraTrackers.split(whereSeparator: { $0 == "\n" || $0 == "," || $0 == " " })
            .map(String.init).filter { !$0.isEmpty }.joined(separator: ",")
        return [
            // aria2 s'arrête dès que l'une des deux limites est atteinte : « sans limite » = très grande valeur
            "seed-time": seedEnabled ? String(seedMinutes > 0 ? seedMinutes : 525_600) : "0",
            "seed-ratio": String(seedEnabled ? seedRatio : 0),
            "bt-max-peers": "\(maxPeers)",
            "max-overall-upload-limit": uploadArg,
            "bt-tracker": trackers,
        ]
    }
    /// Options lues au lancement d'aria2 uniquement (changement pris en compte au redémarrage de Rafale).
    var torrentLaunchArgs: [String] {
        ["--listen-port=\(listenPort)", "--dht-listen-port=\(listenPort)",
         "--enable-dht=\(dht)", "--bt-enable-lpd=\(lpd)", "--enable-peer-exchange=\(pex)",
         "--bt-require-crypto=\(forceEncryption)"]
            + (forceEncryption ? ["--bt-min-crypto-level=arc4"] : [])
            + torrentOptions.map { "--\($0.key)=\($0.value)" }
    }
}

struct Job: Identifiable, Equatable {
    var id: String
    var name: String
    var url: String
    var dir: String
    var path: String
    var total: Int64 = 0
    var done: Int64 = 0
    var speed: Int64 = 0
    var connections = 0
    var status: String          // active waiting paused error complete removed
    var error: String? = nil
    var isHLS = false
    var isTorrent = false
    var seeders = 0
    var upload: Int64 = 0
    var isMetadata = false      // étape « récupération des métadonnées » d'un magnet

    var progress: Double { total > 0 ? Double(done) / Double(total) : 0 }
    var eta: Int64? { speed > 0 && total > done ? (total - done) / speed : nil }
}

struct Finished: Codable, Identifiable, Equatable {
    var id = UUID()
    var name: String
    var url: String
    var path: String
    var size: Int64
    var date = Date()
    var sha256: String? = nil
    var storageID: UUID? = nil      // téléchargé directement dans ce stockage
    var remoteKey: String? = nil
    var remoteFileId: String? = nil  // kDrive : id du fichier créé (lien direct)
}

/// Ce que l'extension (via rafale-host) ou la fenêtre d'ajout demande.
struct AddRequest: Codable {
    var url: String
    var filename: String? = nil
    var referrer: String? = nil
    var cookies: String? = nil
    var userAgent: String? = nil
    var kind: String? = nil      // "http" | "hls"
    var dir: String? = nil
    var connections: Int? = nil
    var sha256: String? = nil
    var size: Int64? = nil       // taille connue du navigateur (affichage seulement)
    var ask: Bool? = nil         // true = montrer la fenêtre de confirmation
    var paused: Bool? = nil      // true = « Plus tard » : ajouté en pause
    var storage: String? = nil   // id d'un stockage direct ; "" = dossier local ; nil = destination par défaut
    var remoteFolder: String? = nil   // dossier distant pour ce téléchargement (nil = celui du stockage)
}

@MainActor
final class Store: ObservableObject {
    static let shared = Store()

    @Published var jobs: [Job] = []
    @Published var history: [Finished] = []
    @Published var settings = AppSettings() { didSet { settingsChanged(oldValue) } }
    @Published var showAdd = false
    @Published var showExtensionHelp = false
    @Published var speedSamples: [Int64] = Array(repeating: 0, count: 60)
    @Published var fatal: String? = nil
    @Published var selectedDone = Set<UUID>()      // terminés sélectionnés (⌘-clic)
    @Published var focusSearch = false             // ⌘F (menu) → champ de recherche
    @Published var clipLink: String? = nil         // lien vu dans le presse-papiers à l'activation
    @Published private(set) var held: Set<String> = []   // ids mis en pause en attendant les heures creuses
    var dismissedClips = Set<String>()
    private var appliedLimit = ""

    private let aria = Aria2()
    private var ready = false
    private var pending: [AddRequest] = []
    private var headersByGid: [String: [String]] = [:]
    private var hls: [String: (Process, Job)] = [:]
    private var timer: Timer?

    /// RAFALE_SUPPORT_DIR : dossier de données séparé (tests, captures) pour ne jamais toucher aux vraies données.
    nonisolated static let supportDir: URL = {
        let u = ProcessInfo.processInfo.environment["RAFALE_SUPPORT_DIR"].map { URL(fileURLWithPath: $0) }
            ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("Rafale")
        try? FileManager.default.createDirectory(at: u, withIntermediateDirectories: true)
        return u
    }()
    var support: URL { Store.supportDir }
    private var settingsURL: URL { support.appendingPathComponent("settings.json") }
    private var historyURL: URL { support.appendingPathComponent("history.json") }
    private var heldURL: URL { support.appendingPathComponent("held.json") }

    // MARK: cycle de vie

    func start() {
        if let d = try? Data(contentsOf: settingsURL),
           let s = try? JSONDecoder().decode(AppSettings.self, from: d) { settings = s }
        if let d = try? Data(contentsOf: historyURL),
           let h = try? JSONDecoder().decode([Finished].self, from: d) { history = h }
        if let d = try? Data(contentsOf: heldURL), let h = try? JSONDecoder().decode(Set<String>.self, from: d) { held = h }
        appliedLimit = settings.limitArg
        do {
            try aria.launch(dir: settings.defaultDir,
                            session: support.appendingPathComponent("session.txt"),
                            settings: settings)
        } catch {
            fatal = error.localizedDescription
            return
        }
        Task {
            guard await aria.waitReady() else { fatal = String(localized: "aria2 ne répond pas"); return }
            ready = true
            Chunker.shared.load()
            let p = pending; pending = []
            for r in p { await add(r) }
            timer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { _ in
                Task { @MainActor in
                    let s = Store.shared
                    await s.poll()
                    await s.schedule()
                    s.speedSamples = Array((s.speedSamples + [s.totalSpeed]).suffix(60))
                }
            }
            await poll()
        }
    }

    func stop() {
        hls.values.forEach { $0.0.terminate() }
        aria.shutdown()
    }

    // MARK: entrée depuis l'extension

    func handle(url: URL) {
        if url.scheme == "magnet" {
            ConfirmPanel.show(AddRequest(url: url.absoluteString, filename: Store.magnetName(url.absoluteString), kind: "torrent", ask: true))
            return
        }
        if url.isFileURL, url.pathExtension.lowercased() == "torrent" {
            // même confirmation que les autres captures (« Plus tard » / « Télécharger »)
            ConfirmPanel.show(AddRequest(url: url.absoluteString, filename: url.deletingPathExtension().lastPathComponent,
                                         kind: "torrent", ask: true))
            return
        }
        guard url.scheme == "rafale", url.host == "add",
              let d = URLComponents(url: url, resolvingAgainstBaseURL: false)?
                .queryItems?.first(where: { $0.name == "d" })?.value
        else { return }
        var b64 = d.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while b64.count % 4 != 0 { b64 += "=" }
        guard let data = Data(base64Encoded: b64),
              let req = try? JSONDecoder().decode(AddRequest.self, from: data) else { return }
        if req.ask == true { ConfirmPanel.show(req) } else { Task { await add(withRule(req).req) } }
    }

    /// Règle par site (domaine du lien ou de la page d'origine) : destination reportée dans la requête, `auto` = sans fenêtre.
    func withRule(_ req: AddRequest) -> (req: AddRequest, auto: Bool) {
        let name = req.filename.flatMap { $0.isEmpty ? nil : $0 } ?? URL(string: req.url)?.lastPathComponent ?? ""
        guard let rule = ruleFor(settings.siteRules, url: req.url, name: name, referrer: req.referrer) else { return (req, false) }
        var r = req
        if let id = rule.dest.flatMap(UUID.init(uuidString:)), Cloud.shared.storage(id) != nil {
            r.storage = rule.dest; r.remoteFolder = rule.folder
        } else if let d = rule.dir {
            r.storage = ""; r.dir = d
        }
        return (r, rule.auto)
    }

    // MARK: actions

    /// Ajout en masse : une seule mise à jour de la liste à la fin.
    func addMany(_ list: [AddRequest]) async {
        for r in list { await add(r, refresh: false) }
        await poll()
    }

    func add(_ r: AddRequest, refresh: Bool = true) async {
        guard ready else { pending.append(r); return }
        var r = r
        // hors des heures creuses (réglage) : ajouté en pause, relancé par schedule() à l'ouverture d'une plage
        let holdNew = r.paused != true && !settings.mayStart(minuteNow())
        if holdNew { r.paused = true }
        let url = r.url.trimmingCharacters(in: .whitespacesAndNewlines)
        if url.hasPrefix("file://"), let f = URL(string: url), f.pathExtension.lowercased() == "torrent" {
            if let gid = await addTorrentFile(f, dir: directDir(r) ?? r.dir, paused: r.paused == true), holdNew { hold(gid) }
            return
        }
        guard url.hasPrefix("http://") || url.hasPrefix("https://") || url.hasPrefix("magnet:") else { return }
        // idempotence : même URL déjà en cours → on ignore
        if jobs.contains(where: { $0.url == url && ["active", "waiting", "paused"].contains($0.status) }) { return }

        let target = directTarget(r)        // avant de remplacer r.dir par le dossier tampon
        if let dir = directDir(r) { r.dir = dir }
        if r.kind == "hls" || url.lowercased().contains(".m3u8") { startHLS(r, url: url); return }

        var h: [String: String] = [:]
        if let c = r.cookies, !c.isEmpty { h["Cookie"] = c }
        if let ref = r.referrer, !ref.isEmpty { h["Referer"] = ref }
        if let ua = r.userAgent, !ua.isEmpty { h["User-Agent"] = ua }
        let headers = h.sorted { $0.key < $1.key }.map { "\($0.key): \($0.value)" }
        let n = r.connections ?? settings.connections
        // gros fichier vers un stockage : morceaux de 1 Gio téléchargés, envoyés puis effacés un par un
        if !url.hasPrefix("magnet:"), let s = target,
           let id = await Chunker.shared.add(r, url: url, storage: s, headers: h, connections: n) {
            if holdNew { hold(id) }
            if refresh { await poll() }
            return
        }
        var opts: [String: Any] = [
            "dir": r.dir ?? settings.defaultDir,
            "split": "\(n)",
            "max-connection-per-server": "\(min(n, 16))",
        ]
        if !headers.isEmpty { opts["header"] = headers }
        if let f = r.filename, !f.isEmpty, !url.hasPrefix("magnet:") { opts["out"] = f }
        if r.paused == true { opts["pause"] = "true" }
        if let h = r.sha256?.trimmingCharacters(in: .whitespaces), !h.isEmpty {
            opts["checksum"] = "sha-256=\(h.lowercased())"
        }
        do {
            if let gid = try await aria.call("aria2.addUri", [[url], opts]) as? String {
                headersByGid[gid] = headers
                if holdNew { hold(gid) }
            }
        } catch { notify(String(localized: "Ajout impossible"), error.localizedDescription) }
        if refresh { await poll() }
    }

    // MARK: planificateur

    private func hold(_ id: String) { held.insert(id); try? JSONEncoder().encode(held).write(to: heldURL) }

    /// Chaque seconde : limite de la plage en cours ; hors des heures creuses, la file attend (les actifs continuent).
    func schedule() async {
        let lim = settings.limitArg
        if lim != appliedLimit {
            appliedLimit = lim
            _ = try? await aria.call("aria2.changeGlobalOption", [["max-overall-download-limit": lim]])
        }
        if !settings.mayStart(minuteNow()) {
            for j in jobs where j.status == "waiting" && !j.isHLS {
                _ = try? await aria.call("aria2.pause", [j.id]); hold(j.id)
            }
        } else if !held.isEmpty {
            let ids = held
            held = []; try? FileManager.default.removeItem(at: heldURL)
            for j in jobs where ids.contains(j.id) && j.status == "paused" { await resume(j) }
        }
    }
    /// Ligne en pause par le planificateur (pas par l'utilisateur).
    func isHeld(_ j: Job) -> Bool { j.status == "paused" && held.contains(j.id) }

    /// Dossier tampon si la requête (ou la destination par défaut) vise un stockage direct.
    private func directDir(_ r: AddRequest) -> String? {
        directTarget(r).map { Cloud.shared.directDir($0, folder: r.remoteFolder) }
    }
    private func directTarget(_ r: AddRequest) -> CloudStorage? {
        let id = r.storage ?? (r.dir == nil ? settings.defaultStorage : "")
        // stockage choisi explicitement (fenêtre, règle) : tout stockage convient, comme sur Android
        guard let uuid = UUID(uuidString: id), let s = Cloud.shared.storage(uuid), s.direct || r.storage != nil else { return nil }
        return s
    }

    /// Fin d'un téléchargement : historique, notification, puis envoi (direct ou automatique).
    private func record(path rawPath: String, url: String, size: Int64, title: String, isTorrent: Bool = false) {
        let direct = Cloud.shared.directStorage(for: rawPath)
        let path = direct == nil ? organize(rawPath) : rawPath
        let name = (path as NSString).lastPathComponent
        var f = Finished(name: name, url: url, path: path, size: size)
        if let s = direct { f.storageID = s.id; f.remoteKey = s.key(for: name) }
        history.insert(f, at: 0)
        saveHistory()
        notify(title, direct.map { "\(name) → \($0.displayName)" } ?? name)
        if let s = direct { Cloud.shared.upload(f, to: s, deleteLocal: true) } else { post(f, isTorrent: isTorrent) }
    }

    /// Après un téléchargement local : SHA-256, extraction, puis envoi automatique vers les stockages. Hors du fil principal.
    private func post(_ f: Finished, isTorrent: Bool) {
        let s = settings
        Task.detached {
            var f = f
            var isDir: ObjCBool = false
            let isFile = FileManager.default.fileExists(atPath: f.path, isDirectory: &isDir) && !isDir.boolValue
            if s.hashOnDone && !isTorrent && isFile, let h = try? digest(f.path) {
                f.sha256 = h
                await Store.shared.patch(f.id) { $0.sha256 = h }
            }
            if s.autoExtract && isFile && Extract.isArchive(f.name) {
                if Extract.multipart(f.path) {
                    await Store.shared.notify(String(localized: "Extraction impossible : \(f.name)"),
                                              String(localized: "Archive en plusieurs parties : non extraite"))
                } else {
                    do {
                        let out = try await Extract.run(f.path)
                        // la ligne pointe vers le dossier extrait
                        if s.extractDelete, (try? FileManager.default.removeItem(atPath: f.path)) != nil {
                            f.path = out; f.name = (out as NSString).lastPathComponent
                            let (p, n) = (f.path, f.name)
                            await Store.shared.patch(f.id) { $0.path = p; $0.name = n }
                        }
                        await Store.shared.notify(String(localized: "Archive extraite : \((out as NSString).lastPathComponent)"),
                                                  out.replacingOccurrences(of: NSHomeDirectory(), with: "~"))
                    } catch {
                        await Store.shared.notify(String(localized: "Extraction impossible : \(f.name)"), error.localizedDescription)
                    }
                }
            }
            let done = f
            await MainActor.run { Cloud.shared.downloadFinished(done) }
        }
    }

    func patch(_ id: UUID, _ change: (inout Finished) -> Void) {
        guard let i = history.firstIndex(where: { $0.id == id }) else { return }
        change(&history[i]); saveHistory()
    }

    @discardableResult
    func addTorrentFile(_ file: URL, dir: String? = nil, paused: Bool = false) async -> String? {
        guard ready, let data = try? Data(contentsOf: file) else { return nil }
        var opts: [String: Any] = ["dir": dir ?? settings.defaultDir]
        if paused { opts["pause"] = "true" }
        var gid: String?
        do {
            gid = try await aria.call("aria2.addTorrent", [data.base64EncodedString(), [], opts]) as? String
        } catch { notify(String(localized: "Torrent illisible"), error.localizedDescription) }
        await poll()
        return gid
    }

    static func magnetName(_ m: String) -> String? {
        URLComponents(string: m)?.queryItems?.first { $0.name == "dn" }?.value
    }

    func pause(_ j: Job) async {
        if j.isHLS { return }
        if j.id.hasPrefix("chunk-") { Chunker.shared.pause(j); return await poll() }
        _ = try? await aria.call("aria2.pause", [j.id]); await poll()
    }
    func resume(_ j: Job) async {
        if j.id.hasPrefix("chunk-") { Chunker.shared.resume(j); return await poll() }
        _ = try? await aria.call("aria2.unpause", [j.id]); await poll()
    }

    struct TorrentFile: Identifiable { let id: Int; let path: String; let length: Int64; var selected: Bool }

    /// Fichiers d'un torrent (index aria2 à partir de 1), chemins relatifs au dossier du téléchargement.
    func torrentFiles(_ j: Job) async -> [TorrentFile] {
        guard let list = try? await aria.call("aria2.getFiles", [j.id]) as? [[String: Any]] else { return [] }
        return list.compactMap { f in
            guard let i = Int(f["index"] as? String ?? "") else { return nil }
            let full = f["path"] as? String ?? ""
            let rel = full.hasPrefix(j.dir + "/") ? String(full.dropFirst(j.dir.count + 1)) : full
            return TorrentFile(id: i, path: rel, length: Int64(f["length"] as? String ?? "") ?? 0,
                               selected: (f["selected"] as? String) == "true")
        }
    }

    /// aria2 redémarre le torrent en interne ; les morceaux déjà reçus sont conservés.
    func selectFiles(_ j: Job, _ ids: Set<Int>) async {
        guard !ids.isEmpty else { return }
        _ = try? await aria.call("aria2.changeOption", [j.id, ["select-file": ids.sorted().map(String.init).joined(separator: ",")]])
        await poll()
    }
    func retry(_ j: Job) async {
        if j.id.hasPrefix("chunk-") { Chunker.shared.resume(j); return await poll() }
        // aria2 ne relance pas un téléchargement en erreur : on le recrée, le fichier .aria2 permet la reprise
        let headers = headersByGid[j.id] ?? []
        _ = try? await aria.call("aria2.removeDownloadResult", [j.id])
        var opts: [String: Any] = ["dir": j.dir, "out": j.name]
        if !headers.isEmpty { opts["header"] = headers }
        if let gid = try? await aria.call("aria2.addUri", [[j.url], opts]) as? String {
            headersByGid[gid] = headers
        }
        await poll()
    }
    func remove(_ j: Job, deleteFile: Bool) async {
        if j.isHLS {
            hls[j.id]?.0.terminate(); hls[j.id] = nil
            jobs.removeAll { $0.id == j.id }
            if deleteFile { Self.deleteFiles([j.path]) }
            return
        }
        if j.id.hasPrefix("chunk-") { Chunker.shared.remove(j); return await poll() }
        if ["active", "waiting", "paused"].contains(j.status) {
            _ = try? await aria.call("aria2.forceRemove", [j.id])
            try? await Task.sleep(nanoseconds: 300_000_000)
        }
        _ = try? await aria.call("aria2.removeDownloadResult", [j.id])
        if deleteFile, !j.path.isEmpty { Self.deleteFiles([j.path, j.path + ".aria2"]) }
        await poll()
    }
    func removeAll(deleteFile: Bool) async { for j in jobs { await remove(j, deleteFile: deleteFile) } }

    /// Hors du thread principal : un disque externe qui ne répond plus ne doit pas figer l'app.
    nonisolated static func deleteFiles(_ paths: [String], trash: Bool = false) {
        Task.detached(priority: .utility) {
            for p in paths {
                if trash { try? FileManager.default.trashItem(at: URL(fileURLWithPath: p), resultingItemURL: nil) }
                else { try? FileManager.default.removeItem(atPath: p) }
            }
        }
    }
    func pauseAll() async { Chunker.shared.pauseAll(); _ = try? await aria.call("aria2.pauseAll"); await poll() }
    func resumeAll() async { Chunker.shared.resumeAll(); _ = try? await aria.call("aria2.unpauseAll"); await poll() }

    func clearHistory() { history = []; saveHistory() }
    func forget(_ f: Finished, trash: Bool = false) {
        // fichier terminé : corbeille plutôt que suppression définitive
        if trash { Self.deleteFiles([f.path], trash: true) }
        history.removeAll { $0.id == f.id }; saveHistory()
    }

    // MARK: suivi

    private static let keys = ["gid", "status", "totalLength", "completedLength", "downloadSpeed",
                               "connections", "errorMessage", "dir", "files", "bittorrent", "numSeeders",
                               "uploadSpeed", "infoHash", "followedBy"]

    func poll() async {
        guard ready else { return }
        do {
            let a = try await aria.call("aria2.tellActive", [Store.keys]) as? [[String: Any]] ?? []
            let w = try await aria.call("aria2.tellWaiting", [0, 1000, Store.keys]) as? [[String: Any]] ?? []
            let s = try await aria.call("aria2.tellStopped", [0, 1000, Store.keys]) as? [[String: Any]] ?? []
            var list: [Job] = []
            for d in a + w + s {
                let j = Store.job(d)
                if j.status == "complete" {
                    if j.isMetadata { _ = try? await aria.call("aria2.removeDownloadResult", [j.id]) }
                    else { await finish(j) }
                    continue
                }
                if j.status == "removed" {
                    _ = try? await aria.call("aria2.removeDownloadResult", [j.id]); continue
                }
                if j.status == "error", !notifiedErrors.contains(j.id) {
                    notifiedErrors.insert(j.id)
                    notify(String(localized: "Échec : \(j.name)"), j.error ?? String(localized: "erreur"))
                }
                list.append(j)
            }
            list += hls.values.map { $0.1 }.map(refreshHLS) + Chunker.shared.asJobs
            if list != jobs { jobs = list }
        } catch {}
    }
    private var notifiedErrors = Set<String>()

    private static func job(_ d: [String: Any]) -> Job {
        let file = (d["files"] as? [[String: Any]])?.first
        let path = file?["path"] as? String ?? ""
        let uri = ((file?["uris"] as? [[String: Any]])?.first?["uri"] as? String) ?? ""
        var name = path.isEmpty ? (URL(string: uri)?.lastPathComponent ?? uri) : (path as NSString).lastPathComponent
        func i(_ k: String) -> Int64 { Int64(d[k] as? String ?? "0") ?? 0 }
        let bt = d["bittorrent"] as? [String: Any]
        let dir = d["dir"] as? String ?? ""
        var fullPath = path
        var link = uri
        if let bt {
            let hash = d["infoHash"] as? String ?? ""
            link = "magnet:?xt=urn:btih:\(hash)"
            if let n = (bt["info"] as? [String: Any])?["name"] as? String {
                name = n
                fullPath = (dir as NSString).appendingPathComponent(n)   // dossier ou fichier du torrent
            } else {
                name = String(localized: "Récupération des infos du torrent…")
            }
        }
        var j = Job(id: d["gid"] as? String ?? "", name: name, url: link,
                    dir: dir, path: fullPath,
                    total: i("totalLength"), done: i("completedLength"), speed: i("downloadSpeed"),
                    connections: Int(i("connections")), status: d["status"] as? String ?? "",
                    error: humanError(d["errorMessage"] as? String))
        j.isTorrent = bt != nil
        j.seeders = Int(i("numSeeders"))
        j.upload = i("uploadSpeed")
        j.isMetadata = bt != nil && path.hasPrefix("[METADATA]")
            || ((d["followedBy"] as? [String])?.isEmpty == false)
        return j
    }

    /// Traduit les erreurs HTTP courantes d'aria2 en langage clair (localisé).
    static func humanError(_ m: String?) -> String? {
        guard let m, !m.isEmpty else { return nil }
        if let r = m.range(of: #"status=(\d{3})"#, options: .regularExpression) {
            let code = m[r].dropFirst(7)
            switch code {
            case "403": return String(localized: "Accès refusé (403) : lien expiré ou connexion au site requise")
            case "404": return String(localized: "Fichier introuvable sur le serveur (404)")
            case "429": return String(localized: "Le serveur refuse autant de connexions (429) : réessaie avec moins de connexions")
            case "500", "502", "503", "504": return String(localized: "Le serveur a un problème (\(String(code))), réessaie plus tard")
            default: return String(localized: "Le serveur a répondu \(String(code))")
            }
        }
        if m.localizedCaseInsensitiveContains("timeout") { return String(localized: "Le serveur ne répond pas (délai dépassé)") }
        if m.localizedCaseInsensitiveContains("No space") { return String(localized: "Plus de place sur le disque") }
        return m
    }

    private var finishedGids = Set<String>()

    private func finish(_ j: Job) async {
        // poll() peut tourner en parallèle (timer + action) : ne traiter chaque fin qu'une fois
        guard finishedGids.insert(j.id).inserted else { return }
        _ = try? await aria.call("aria2.removeDownloadResult", [j.id])
        headersByGid[j.id] = nil
        record(path: j.path, url: j.url, size: j.total, title: String(localized: "Téléchargement terminé"), isTorrent: j.isTorrent)
    }

    // MARK: HLS via ffmpeg

    private func startHLS(_ r: AddRequest, url: String) {
        guard let ffmpeg = ["/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg"]
            .first(where: { FileManager.default.isExecutableFile(atPath: $0) })
        else { notify(String(localized: "ffmpeg introuvable"), "brew install ffmpeg"); return }
        let dir = r.dir ?? settings.defaultDir
        var base = r.filename.flatMap { $0.isEmpty ? nil : ($0 as NSString).deletingPathExtension }
            ?? "video-\(Int(Date().timeIntervalSince1970))"
        base = base.replacingOccurrences(of: "/", with: "-")
        let out = uniquePath((dir as NSString).appendingPathComponent(base + ".mp4"))
        var headers = ""
        if let c = r.cookies, !c.isEmpty { headers += "Cookie: \(c)\r\n" }
        if let ref = r.referrer, !ref.isEmpty { headers += "Referer: \(ref)\r\n" }
        let p = Process()
        p.executableURL = URL(fileURLWithPath: ffmpeg)
        var args = ["-nostdin", "-loglevel", "error", "-y"]
        if let ua = r.userAgent, !ua.isEmpty { args += ["-user_agent", ua] }
        if !headers.isEmpty { args += ["-headers", headers] }
        args += ["-i", url, "-c", "copy", "-bsf:a", "aac_adtstoasc", out]
        p.arguments = args
        p.standardOutput = FileHandle.nullDevice
        let errPipe = Pipe(); p.standardError = errPipe
        let id = "hls-" + UUID().uuidString
        let job = Job(id: id, name: (out as NSString).lastPathComponent, url: url, dir: dir,
                      path: out, status: "active", isHLS: true)
        p.terminationHandler = { proc in
            let msg = String(data: errPipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
            Task { @MainActor in Store.shared.hlsEnded(id, code: proc.terminationStatus, err: msg) }
        }
        do { try p.run(); hls[id] = (p, job) } catch { notify("ffmpeg", error.localizedDescription) }
        Task { await poll() }
    }

    private func refreshHLS(_ j: Job) -> Job {
        var j = j
        let size = (try? FileManager.default.attributesOfItem(atPath: j.path)[.size] as? Int64) ?? 0
        j.speed = max(0, (size ?? 0) - j.done)
        j.done = size ?? 0
        hls[j.id]?.1 = j
        return j
    }

    private func hlsEnded(_ id: String, code: Int32, err: String) {
        guard var j = hls[id]?.1 else { return }   // nil = annulé par l'utilisateur
        hls[id] = nil
        if code == 0 {
            j.total = j.done
            record(path: j.path, url: j.url, size: j.done, title: String(localized: "Vidéo terminée"))
        } else {
            notify(String(localized: "Échec vidéo : \(j.name)"), String(err.suffix(200)))
        }
        jobs.removeAll { $0.id == id }
    }

    // MARK: rangement

    /// Déplace un fichier terminé dans son sous-dossier par type ; renvoie le chemin final.
    func organize(_ path: String) -> String {
        guard settings.organize, !path.isEmpty else { return path }
        let cat = Category.of(path)
        guard cat != .other else { return path }
        let folder = cat.title
        let dir = ((path as NSString).deletingLastPathComponent as NSString).appendingPathComponent(folder)
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        let dest = uniquePath((dir as NSString).appendingPathComponent((path as NSString).lastPathComponent))
        do { try FileManager.default.moveItem(atPath: path, toPath: dest); return dest } catch { return path }
    }

    private func uniquePath(_ p: String) -> String {
        let fm = FileManager.default
        guard fm.fileExists(atPath: p) else { return p }
        let base = (p as NSString).deletingPathExtension, ext = (p as NSString).pathExtension
        for i in 1... {
            let c = ext.isEmpty ? "\(base) (\(i))" : "\(base) (\(i)).\(ext)"
            if !fm.fileExists(atPath: c) { return c }
        }
        return p
    }

    // MARK: persistance / réglages / notifs

    func saveHistory() {
        if history.count > 500 { history = Array(history.prefix(500)) }
        try? JSONEncoder().encode(history).write(to: historyURL)
    }

    private func settingsChanged(_ old: AppSettings) {
        guard settings != old else { return }
        Themes.shared.choice = settings.theme
        try? JSONEncoder().encode(settings).write(to: settingsURL)
        guard ready else { return }
        appliedLimit = settings.limitArg
        Task {
            _ = try? await aria.call("aria2.changeGlobalOption", [[
                "max-concurrent-downloads": "\(settings.maxConcurrent)",
                "max-overall-download-limit": settings.limitArg,
                "dir": settings.defaultDir,
            ].merging(settings.torrentOptions) { a, _ in a }])
        }
    }

    func notify(_ title: String, _ body: String) {
        let c = UNMutableNotificationContent()
        c.title = title; c.body = body; c.sound = .default
        UNUserNotificationCenter.current().add(
            UNNotificationRequest(identifier: UUID().uuidString, content: c, trigger: nil))
    }

    var totalSpeed: Int64 { jobs.reduce(0) { $0 + $1.speed } }
}
