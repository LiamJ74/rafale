import Foundation

// Téléchargement direct par morceaux vers un stockage : chaque morceau de 1 Gio est téléchargé par plages HTTP,
// envoyé avec la méthode du backend (putChunk), puis effacé du disque. Le reste (petits fichiers, taille inconnue,
// serveur sans Range, SCP, WebDAV sans méthode) passe par aria2 + envoi complet, comme avant.

/// Un téléchargement en mode morceaux, persisté (support/chunked.json) pour la reprise.
struct ChunkJob: Codable, Identifiable {
    var id = UUID()
    var url: String
    var name: String
    var headers: [String: String] = [:]
    var storageID: UUID
    var folder: String                  // dossier distant de ce téléchargement
    var total: Int64
    var connections = 8
    var resume = ChunkResume()
    var state = "active"                // active | paused | error
    var error: String? = nil
    var jobID: String { "chunk-" + id.uuidString }
}

/// Octets reçus (morceau en cours) et connexions actives, mis à jour depuis les files URLSession.
final class ChunkCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var bytes: Int64 = 0, conns = 0, lastBytes: Int64 = 0, lastAt = Date()
    func add(_ n: Int) { lock.lock(); bytes += Int64(n); lock.unlock() }
    func reset() { lock.lock(); bytes = 0; lastBytes = 0; lock.unlock() }
    func conn(_ d: Int) { lock.lock(); conns += d; lock.unlock() }
    /// (octets du morceau en cours, connexions, vitesse depuis la dernière lecture)
    func sample() -> (Int64, Int, Int64) {
        lock.lock(); defer { lock.unlock() }
        let dt = Date().timeIntervalSince(lastAt)
        let speed = dt > 0.2 ? Int64(Double(max(0, bytes - lastBytes)) / dt) : 0
        if dt > 0.2 { lastBytes = bytes; lastAt = Date() }
        return (bytes, conns, speed)
    }
}

/// Une plage [pos, end] écrite dans un fichier à la position pos - shift.
private final class RangeTask: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    let fh: FileHandle, shift: Int64, end: Int64, counter: ChunkCounter
    var pos: Int64
    var cont: CheckedContinuation<Void, Error>?
    var bad: Int?                          // statut HTTP refusé (pas 206)

    init(file: URL, pos: Int64, end: Int64, shift: Int64, counter: ChunkCounter) throws {
        fh = try FileHandle(forWritingTo: file)
        self.pos = pos; self.end = end; self.shift = shift; self.counter = counter
    }
    deinit { try? fh.close() }

    func urlSession(_ s: URLSession, dataTask: URLSessionDataTask, didReceive r: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        let c = (r as? HTTPURLResponse)?.statusCode ?? 0
        if c != 206 { bad = c }
        completionHandler(c == 206 ? .allow : .cancel)
    }
    func urlSession(_ s: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let d = data.prefix(Int(max(0, end - pos + 1)))
        do {
            try fh.seek(toOffset: UInt64(pos - shift))
            try fh.write(contentsOf: d)
        } catch { bad = -1; dataTask.cancel(); return }
        pos += Int64(d.count)
        counter.add(d.count)
        if pos > end { dataTask.cancel() }
    }
    func urlSession(_ s: URLSession, task: URLSessionTask, didCompleteWithError e: Error?) {
        let c = cont; cont = nil
        if pos > end { c?.resume() }
        else if let b = bad { c?.resume(throwing: b == -1 ? CloudError(String(localized: "Plus de place sur le disque"))
                                                     : httpStatus(b)) }
        else { c?.resume(throwing: e ?? URLError(.networkConnectionLost)) }
    }
}

private struct HTTPStatus: LocalizedError { let code: Int; var errorDescription: String? { String(localized: "Le serveur a répondu \(String(code))") } }
private func httpStatus(_ c: Int) -> Error { HTTPStatus(code: c) }

enum ChunkEngine {
    private static func request(_ url: URL, _ headers: [String: String], range: String) -> URLRequest {
        var r = URLRequest(url: url, timeoutInterval: 30)
        for (k, v) in headers { r.setValue(v, forHTTPHeaderField: k) }
        r.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        r.setValue("bytes=" + range, forHTTPHeaderField: "Range")
        return r
    }

    /// Taille (Range accepté) et nom donné par le serveur ; nil = pas de mode morceaux.
    static func probe(_ url: URL, headers: [String: String]) async -> (total: Int64, name: String?)? {
        guard let (bytes, resp) = try? await URLSession.shared.bytes(for: request(url, headers, range: "0-0")) else { return nil }
        bytes.task.cancel()     // on ne veut que les en-têtes
        guard let h = resp as? HTTPURLResponse, h.statusCode == 206,
              let total = h.value(forHTTPHeaderField: "Content-Range")?.split(separator: "/").last.flatMap({ Int64($0) }), total > 0
        else { return nil }
        let cd = h.value(forHTTPHeaderField: "Content-Disposition") ?? ""
        let name = cd.firstMatch(of: #/filename\*=(?:UTF-8|utf-8)''([^;]+)/#).flatMap { String($0.1).removingPercentEncoding }
            ?? cd.firstMatch(of: #/filename="?([^";]+)"?/#).map { String($0.1) }
        return (total, name.map { ($0 as NSString).lastPathComponent })
    }

    /// Télécharge [from, to] dans `file` (octet `from` à la position from - shift) avec `n` connexions, 5 essais par plage.
    // ponytail: découpe fixe sans vol de travail (aria2 garde ça pour le mode normal) ; à ajouter si une connexion lente traîne.
    static func fetch(_ url: URL, headers: [String: String], from: Int64, to: Int64, into file: URL, shift: Int64,
                      connections n: Int, counter: ChunkCounter) async throws {
        let parts = Int64(max(1, min(n, Int((to - from + 1) / (1 << 20)))))
        let step = (to - from + parts) / parts
        try await withThrowingTaskGroup(of: Void.self) { g in
            for i in 0..<parts {
                let a = from + i * step, b = min(to, a + step - 1)
                guard a <= b else { continue }
                g.addTask {
                    let t = try RangeTask(file: file, pos: a, end: b, shift: shift, counter: counter)
                    counter.conn(1); defer { counter.conn(-1) }
                    var attempt = 0
                    while t.pos <= t.end {
                        try Task.checkCancellation()
                        do { try await once(t, request(url, headers, range: "\(t.pos)-\(t.end)")) } catch {
                            if Task.isCancelled { throw CancellationError() }
                            if let h = error as? HTTPStatus, (400..<500).contains(h.code), h.code != 408, h.code != 429 { throw error }
                            attempt += 1
                            if attempt > 5 { throw error }
                            try await Task.sleep(nanoseconds: UInt64(2 * attempt) * 1_000_000_000)
                        }
                    }
                }
            }
            try await g.waitForAll()
        }
    }

    private static func once(_ t: RangeTask, _ r: URLRequest) async throws {
        let session = URLSession(configuration: .default, delegate: t, delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }
        let task = session.dataTask(with: r)
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
                t.cont = c
                task.resume()
            }
        } onCancel: { task.cancel() }
    }

    /// Échec immédiat si le tampon local ne peut pas recevoir `bytes`.
    static func needSpace(_ dir: URL, _ bytes: Int64) throws {
        let free = (try? dir.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]))?
            .volumeAvailableCapacityForImportantUsage ?? .max
        if free < bytes {
            throw CloudError(String(localized: "Espace insuffisant : il faut \(fmtBytes(bytes)) de libre (\(fmtBytes(free)) disponibles)"))
        }
    }

    /// Boucle complète depuis resume.offset : morceau téléchargé → putChunk → effacé. `saved` après chaque envoi.
    static func run(_ j: ChunkJob, storage s: CloudStorage, secret: String? = nil, dir: URL, size: Int64 = directChunk,
                    counter: ChunkCounter, saved: @escaping @Sendable () async -> Void) async throws {
        guard let url = URL(string: j.url) else { throw CloudError("URL") }
        let r = j.resume, key = s.key(for: j.name), b = backend(s, secret: secret)
        let file = dir.appendingPathComponent(j.id.uuidString + ".part")
        let sparse = s.kind == .sftp        // SFTP (reput) : morceau écrit à sa position finale dans un fichier creux
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: file) }
        var reset = false
        while r.offset < j.total {
            let a = r.offset, (part, e) = chunkAt(a, j.total, size)
            try needSpace(dir, e - a + 1)
            try? FileManager.default.removeItem(at: file)
            FileManager.default.createFile(atPath: file.path, contents: nil)
            counter.reset()
            try await fetch(url, headers: j.headers, from: a, to: e, into: file, shift: sparse ? 0 : a,
                            connections: j.connections, counter: counter)
            var attempt = 0, restart = false
            while true {
                do {
                    try await b.putChunk(file: file, key: key, part: part, offset: a, total: j.total, resume: r)
                    break
                } catch let x as CloudError where x.notFound && a > 0 && !reset {
                    // état distant perdu (multipart expiré, fichier partiel effacé) : on recommence tout, une fois
                    reset = true; restart = true
                    r.offset = 0; r.uploadId = nil; r.etags = []; r.started = false
                    break
                } catch {
                    if Task.isCancelled { throw CancellationError() }
                    attempt += 1
                    if attempt > 2 { await saved(); throw error }
                    try await Task.sleep(nanoseconds: UInt64(attempt == 1 ? 5 : 20) * 1_000_000_000)
                }
            }
            if !restart { r.offset = e + 1 }
            await saved()
        }
    }
}

// MARK: - file des téléchargements par morceaux

@MainActor
final class Chunker {
    static let shared = Chunker()
    private(set) var jobs: [ChunkJob] = []
    private var tasks: [UUID: Task<Void, Never>] = [:]     // gardée jusqu'à la vraie fin (un envoi curl/sftp finit son morceau)
    private var generation: [UUID: Int] = [:]
    private var counters: [UUID: ChunkCounter] = [:]
    nonisolated static let dir = Cloud.directRoot.appendingPathComponent("chunks")
    private var url: URL { Store.supportDir.appendingPathComponent("chunked.json") }

    func load() {
        if let d = try? Data(contentsOf: url), let j = try? JSONDecoder().decode([ChunkJob].self, from: d) { jobs = j }
        for j in jobs where j.state == "active" { start(j.id) }   // comme la session aria2 : on reprend
    }
    func save() { try? JSONEncoder().encode(jobs).write(to: url) }

    /// Mode morceaux si le serveur accepte les plages, la taille dépasse un morceau et le stockage sait ajouter : id de la ligne ; nil = aria2.
    func add(_ r: AddRequest, url: String, storage: CloudStorage, headers: [String: String], connections: Int) async -> String? {
        guard (r.sha256 ?? "").isEmpty, let u = URL(string: url),
              let p = await ChunkEngine.probe(u, headers: headers), p.total > directChunk,
              await Cloud.shared.chunkable(storage) else { return nil }
        let name = r.filename.flatMap { $0.isEmpty ? nil : $0 } ?? p.name
            ?? u.lastPathComponent.removingPercentEncoding.flatMap { $0.isEmpty || $0 == "/" ? nil : $0 } ?? "download"
        var j = ChunkJob(url: url, name: name.replacingOccurrences(of: "/", with: "-"), headers: headers, storageID: storage.id,
                         folder: r.remoteFolder.map(CloudStorage.cleanFolder) ?? storage.folder, total: p.total)
        j.connections = connections
        j.state = r.paused == true ? "paused" : "active"
        jobs.append(j)
        save()
        if j.state == "active" { start(j.id) }
        return j.jobID
    }

    private func update(_ id: UUID, _ f: (inout ChunkJob) -> Void) {
        if let i = jobs.firstIndex(where: { $0.id == id }) { f(&jobs[i]) }
    }
    private func id(_ job: Job) -> UUID? { UUID(uuidString: String(job.id.dropFirst("chunk-".count))) }

    func start(_ id: UUID) {
        if let t = tasks[id], !t.isCancelled { return }      // déjà en cours
        guard let j = jobs.first(where: { $0.id == id }) else { return }
        guard var s = Cloud.shared.storage(j.storageID) else {
            update(id) { $0.state = "error"; $0.error = String(localized: "Stockage supprimé") }; return
        }
        s.folder = j.folder
        update(id) { $0.state = "active"; $0.error = nil }
        save()
        let c = ChunkCounter(), previous = tasks[id], g = generation[id, default: 0] + 1
        counters[id] = c
        generation[id] = g
        tasks[id] = Task {
            await previous?.value          // reprise juste après une pause : l'ancienne boucle doit avoir lâché le morceau
            do {
                try Task.checkCancellation()
                try await ChunkEngine.run(j, storage: s, dir: Self.dir, counter: c) { await MainActor.run { Chunker.shared.save() } }
                finished(id, storage: s)
            } catch {
                if !Task.isCancelled {
                    update(id) { $0.state = "error"; $0.error = error.localizedDescription }
                    save()
                    Store.shared.notify(String(localized: "Échec : \(j.name)"), error.localizedDescription)
                }
            }
            if generation[id] == g { tasks[id] = nil }
        }
    }

    private func finished(_ id: UUID, storage s: CloudStorage) {
        guard let j = jobs.first(where: { $0.id == id }) else { return }
        jobs.removeAll { $0.id == id }
        save()
        var f = Finished(name: j.name, url: j.url, path: "", size: j.total)
        f.storageID = s.id; f.remoteKey = s.key(for: j.name); f.remoteFileId = j.resume.fileId
        Store.shared.history.insert(f, at: 0)
        Store.shared.saveHistory()
        Cloud.shared.directDone(f, storage: s)
        Store.shared.notify(String(localized: "Téléchargement terminé"), "\(j.name) → \(s.displayName)")
    }

    func pause(_ job: Job) {
        guard let id = id(job) else { return }
        tasks[id]?.cancel()
        update(id) { $0.state = "paused" }
        save()
    }
    func resume(_ job: Job) { if let id = id(job) { start(id) } }
    func pauseAll() { jobs.filter { $0.state == "active" }.forEach { pause(asJob($0)) } }
    func resumeAll() { jobs.filter { $0.state == "paused" }.forEach { start($0.id) } }

    /// Retirer = abandonner aussi l'envoi distant à moitié fait (inutile sans l'état de reprise).
    func remove(_ job: Job) {
        guard let id = id(job), let j = jobs.first(where: { $0.id == id }) else { return }
        let t = tasks[id]
        t?.cancel()
        jobs.removeAll { $0.id == id }
        save()
        try? FileManager.default.removeItem(at: Self.dir.appendingPathComponent(id.uuidString + ".part"))
        if var s = Cloud.shared.storage(j.storageID) {
            s.folder = j.folder
            let key = s.key(for: j.name), b = backend(s), r = j.resume
            Task.detached { await t?.value; await b.abort(key: key, resume: r) }
        }
    }

    private func asJob(_ j: ChunkJob) -> Job {
        let (bytes, conns, speed) = j.state == "active" ? counters[j.id]?.sample() ?? (0, 0, 0) : (0, 0, 0)
        return Job(id: j.jobID, name: j.name, url: j.url, dir: Self.dir.path, path: "", total: j.total,
                   done: min(j.total, j.resume.offset + bytes), speed: speed, connections: conns, status: j.state, error: j.error)
    }
    var asJobs: [Job] { jobs.map(asJob) }
}
