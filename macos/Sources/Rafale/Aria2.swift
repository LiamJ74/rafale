import Foundation

/// aria2c en sous-processus, piloté en JSON-RPC sur 127.0.0.1.
final class Aria2 {
    enum Err: LocalizedError {
        case missing, rpc(String)
        var errorDescription: String? {
            switch self {
            case .missing: return String(localized: "aria2c introuvable (brew install aria2)")
            case .rpc(let m): return m
            }
        }
    }

    let port = Aria2.freePort()
    // ponytail: le secret est visible dans `ps` pour l'utilisateur local ; passer par --conf-path si multi-utilisateur.
    let secret = UUID().uuidString
    private var proc: Process?

    static var binary: String? {
        ["/opt/homebrew/bin/aria2c", "/usr/local/bin/aria2c"]
            .first { FileManager.default.isExecutableFile(atPath: $0) }
    }

    func launch(dir: String, session: URL, settings: AppSettings) throws {
        guard let bin = Aria2.binary else { throw Err.missing }
        let fm = FileManager.default
        if !fm.fileExists(atPath: session.path) { fm.createFile(atPath: session.path, contents: nil) }
        let p = Process()
        p.executableURL = URL(fileURLWithPath: bin)
        p.arguments = [
            "--enable-rpc", "--rpc-listen-all=false",
            "--rpc-listen-port=\(port)", "--rpc-secret=\(secret)",
            "--input-file=\(session.path)", "--save-session=\(session.path)",
            "--save-session-interval=30",
            "--dir=\(dir)", "--continue=false", "--auto-file-renaming=true",
            "--max-concurrent-downloads=\(settings.maxConcurrent)",
            "--split=\(settings.connections)",
            "--max-connection-per-server=\(min(settings.connections, 16))",
            "--min-split-size=1M", "--file-allocation=none", "--stream-piece-selector=inorder",
            "--max-overall-download-limit=\(settings.limitArg)",
            "--max-tries=5", "--retry-wait=3",
            "--stop-with-process=\(ProcessInfo.processInfo.processIdentifier)",
            "--quiet=true",
            "--bt-save-metadata=false",
            "--dht-file-path=\(session.deletingLastPathComponent().appendingPathComponent("dht.dat").path)",
            "--follow-torrent=true", "--bt-remove-unselected-file=true",
        ] + settings.torrentLaunchArgs
        p.standardOutput = FileHandle.nullDevice
        p.standardError = FileHandle.nullDevice
        try p.run()
        proc = p
    }

    func waitReady() async -> Bool {
        for _ in 0..<50 {
            if (try? await call("aria2.getVersion")) != nil { return true }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return false
    }

    func shutdown() {
        // saveSession + arrêt propre, synchrone pour applicationWillTerminate
        let sem = DispatchSemaphore(value: 0)
        Task.detached { [self] in
            _ = try? await call("aria2.saveSession")
            _ = try? await call("aria2.shutdown")
            sem.signal()
        }
        _ = sem.wait(timeout: .now() + 2)
        proc?.terminate()
    }

    @discardableResult
    func call(_ method: String, _ params: [Any] = []) async throws -> Any {
        var req = URLRequest(url: URL(string: "http://127.0.0.1:\(port)/jsonrpc")!)
        req.httpMethod = "POST"
        req.timeoutInterval = 5
        let body: [String: Any] = ["jsonrpc": "2.0", "id": "r", "method": method,
                                   "params": ["token:\(secret)"] + params]
        req.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, _) = try await URLSession.shared.data(for: req)
        let obj = (try JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
        if let e = obj["error"] as? [String: Any] {
            throw Err.rpc(e["message"] as? String ?? String(localized: "erreur aria2"))
        }
        return obj["result"] ?? NSNull()
    }

    static func freePort() -> Int {
        let s = socket(AF_INET, SOCK_STREAM, 0)
        defer { close(s) }
        var a = sockaddr_in()
        a.sin_family = sa_family_t(AF_INET)
        a.sin_addr.s_addr = inet_addr("127.0.0.1")
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        withUnsafeMutablePointer(to: &a) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                _ = bind(s, $0, len)
                _ = getsockname(s, $0, &len)
            }
        }
        return Int(UInt16(bigEndian: a.sin_port))
    }
}
