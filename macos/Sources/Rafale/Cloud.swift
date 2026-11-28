import CryptoKit
import Foundation
import Security

// MARK: - modèles

/// Un stockage distant. Le secret (clé secrète S3, mot de passe, phrase de passe de clé SSH) est dans le Trousseau, jamais ici.
struct CloudStorage: Codable, Identifiable, Equatable, Hashable {
    enum Kind: String, Codable, CaseIterable {
        case s3, webdav, ftp, sftp, scp
        var title: String { ["s3": "S3", "webdav": "WebDAV", "ftp": "FTP", "sftp": "SFTP", "scp": "SCP"][rawValue]! }
        /// Lien partageable (URL pré-signée / URL WebDAV) ; sinon on copie le chemin distant.
        var shareable: Bool { self == .s3 || self == .webdav }
        var usesHost: Bool { self == .ftp || self == .sftp || self == .scp }
        var isSSH: Bool { self == .sftp || self == .scp }
        /// sftp/scp sans terminal n'affichent pas de progression.
        var reportsProgress: Bool { !isSSH }
        var icon: String { self == .s3 ? "externaldrive.fill.badge.icloud" : isSSH ? "terminal.fill" : "server.rack" }
    }
    var id = UUID()
    var name = ""
    var kind = Kind.s3
    // S3 compatible (AWS, Cloudflare R2, Backblaze B2, MinIO…)
    var endpoint = ""            // https://s3.eu-west-3.amazonaws.com, https://<compte>.r2.cloudflarestorage.com…
    var region = "us-east-1"     // R2 : « auto »
    var bucket = ""
    var accessKey = ""
    var pathStyle = true         // false = virtual-host (bucket.endpoint)
    // WebDAV
    var url = ""
    var user = ""                // aussi FTP / SSH
    // FTP / SFTP / SCP
    var host = ""
    var port = 0                 // 0 = port standard
    var keyPath = ""             // SSH : clé privée (vide = mot de passe)
    var ftps = false             // FTP : TLS explicite obligatoire
    var insecureTLS = false      // FTPS : accepter un certificat auto-signé
    // commun : préfixe S3 ou dossier WebDAV
    var folder = ""
    // envoi automatique
    var autoUpload = false
    var autoCategories: [String] = []   // Category.rawValue ; vide = toutes
    var deleteLocal = false
    /// Destination de téléchargement directe (dossier tampon puis envoi).
    var direct = false

    init(kind: Kind = .s3) { self.kind = kind }
    /// Même principe qu'AppSettings : un champ absent du JSON prend sa valeur par défaut.
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        let z = CloudStorage()
        func v<T: Decodable>(_ k: CodingKeys, _ def: T) -> T { (try? c.decodeIfPresent(T.self, forKey: k)) ?? def }
        id = v(.id, z.id); name = v(.name, z.name); kind = v(.kind, z.kind)
        endpoint = v(.endpoint, z.endpoint); region = v(.region, z.region); bucket = v(.bucket, z.bucket)
        accessKey = v(.accessKey, z.accessKey); pathStyle = v(.pathStyle, z.pathStyle)
        url = v(.url, z.url); user = v(.user, z.user); folder = v(.folder, z.folder)
        autoUpload = v(.autoUpload, z.autoUpload); autoCategories = v(.autoCategories, z.autoCategories)
        deleteLocal = v(.deleteLocal, z.deleteLocal)
        host = v(.host, z.host); port = v(.port, z.port); keyPath = v(.keyPath, z.keyPath)
        ftps = v(.ftps, z.ftps); insecureTLS = v(.insecureTLS, z.insecureTLS); direct = v(.direct, z.direct)
    }

    var displayName: String {
        guard name.isEmpty else { return name }
        switch kind {
        case .s3: return bucket
        case .webdav: return URL(string: url)?.host ?? url
        default: return host
        }
    }
    var kindTitle: String { kind == .ftp && ftps ? "FTPS" : kind.title }
    var secret: String { Keychain.get(id.uuidString) ?? "" }

    /// Clé distante d'un fichier : dossier/préfixe + nom.
    func key(for name: String) -> String {
        let f = folder.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        return f.isEmpty ? name : f + "/" + name
    }
    /// Dossier distant saisi : sans « . » ni « .. » ni slashes en trop ; garde le « / » initial (chemin absolu FTP/SSH).
    static func cleanFolder(_ raw: String) -> String {
        let t = raw.trimmingCharacters(in: .whitespaces)
        let parts = t.split(whereSeparator: { $0 == "/" || $0 == "\\" }).map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty && $0 != "." && $0 != ".." }
        return (t.hasPrefix("/") ? "/" : "") + parts.joined(separator: "/")
    }
    func accepts(_ fileName: String) -> Bool {
        autoUpload && !direct && (autoCategories.isEmpty || autoCategories.contains(Category.of(fileName).rawValue))
    }
}

struct CloudUpload: Codable, Identifiable, Equatable {
    enum State: String, Codable { case uploading, done, failed }
    var id = UUID()
    var name: String
    var localPath: String
    var storageID: UUID
    var key: String
    var size: Int64
    var sent: Int64 = 0
    var date = Date()
    var state = State.uploading
    var error: String? = nil
    var deleteLocalAfter = false
    var source: UUID? = nil          // entrée d'historique d'origine (regroupe les envois d'un même téléchargement)

    init(name: String, localPath: String, storageID: UUID, key: String, size: Int64, deleteLocalAfter: Bool) {
        self.name = name; self.localPath = localPath; self.storageID = storageID
        self.key = key; self.size = size; self.deleteLocalAfter = deleteLocalAfter
    }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        func v<T: Decodable>(_ k: CodingKeys, _ def: T) -> T { (try? c.decodeIfPresent(T.self, forKey: k)) ?? def }
        name = v(.name, ""); localPath = v(.localPath, ""); storageID = v(.storageID, UUID())
        key = v(.key, ""); size = v(.size, 0); sent = v(.sent, 0); id = v(.id, UUID())
        date = v(.date, Date()); state = v(.state, .failed); error = v(.error, nil)
        deleteLocalAfter = v(.deleteLocalAfter, false); source = v(.source, nil)
    }
    var progress: Double { size > 0 ? Double(sent) / Double(size) : 0 }
}

struct CloudError: LocalizedError {
    let message: String
    init(_ m: String) { message = m }
    var errorDescription: String? { message }
}

// MARK: - Trousseau

enum Keychain {
    private static let service = "com.LiamJ74.rafale.cloud"
    private static func query(_ account: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
         kSecAttrAccount as String: account]
    }
    static func get(_ account: String) -> String? {
        var q = query(account)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return nil }
        return String(data: d, encoding: .utf8)
    }
    static func set(_ value: String, _ account: String) {
        let q = query(account)
        guard !value.isEmpty else { SecItemDelete(q as CFDictionary); return }
        let data = Data(value.utf8)
        if SecItemUpdate(q as CFDictionary, [kSecValueData as String: data] as CFDictionary) == errSecItemNotFound {
            var a = q
            a[kSecValueData as String] = data
            a[kSecAttrLabel as String] = "Rafale (stockage cloud)"
            SecItemAdd(a as CFDictionary, nil)
        }
    }
}

// MARK: - signature AWS SigV4

struct SigV4 {
    let accessKey: String, secret: String, region: String
    var service = "s3"

    private static let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
    /// Encodage URI strict d'AWS (tout sauf A-Z a-z 0-9 - . _ ~).
    static func encode(_ s: String) -> String { s.addingPercentEncoding(withAllowedCharacters: unreserved) ?? s }
    /// Idem mais garde les « / » d'une clé S3.
    static func encodePath(_ s: String) -> String { s.split(separator: "/", omittingEmptySubsequences: false).map { encode(String($0)) }.joined(separator: "/") }

    private static func hex<D: Sequence>(_ d: D) -> String where D.Element == UInt8 { d.map { String(format: "%02x", $0) }.joined() }
    static func sha256Hex(_ d: Data) -> String { hex(SHA256.hash(data: d)) }
    private static func hmac(_ key: SymmetricKey, _ s: String) -> SymmetricKey {
        SymmetricKey(data: Data(HMAC<SHA256>.authenticationCode(for: Data(s.utf8), using: key)))
    }

    private static func stamps(_ date: Date) -> (String, String) {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX"); f.timeZone = TimeZone(identifier: "UTC")
        f.dateFormat = "yyyyMMdd'T'HHmmss'Z'"
        let full = f.string(from: date)
        return (full, String(full.prefix(8)))
    }

    private static func hostHeader(_ url: URL) -> String {
        let h = url.host ?? ""
        guard let p = url.port, !(url.scheme == "https" && p == 443), !(url.scheme == "http" && p == 80) else { return h }
        return "\(h):\(p)"
    }

    /// Requête canonique : les paramètres sont décodés puis ré-encodés strictement et triés.
    private static func canonicalQuery(_ items: [(String, String)]) -> String {
        // tri par clé encodée puis par valeur (pas sur « clé=valeur », faux si une clé en préfixe une autre)
        let pairs: [(k: String, v: String)] = items.map { (encode($0.0), encode($0.1)) }
        let sorted = pairs.sorted { (a: (k: String, v: String), b: (k: String, v: String)) -> Bool in a.k == b.k ? a.v < b.v : a.k < b.k }
        return sorted.map { $0.k + "=" + $0.v }.joined(separator: "&")
    }
    private static func queryItems(_ url: URL) -> [(String, String)] {
        (URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []).map { ($0.name, $0.value ?? "") }
    }

    private func signature(method: String, url: URL, query: [(String, String)], headers: [String: String],
                           payload: String, full: String, day: String) -> (signature: String, signed: String) {
        var h = Dictionary(uniqueKeysWithValues: headers.map { ($0.key.lowercased(), $0.value.trimmingCharacters(in: .whitespaces)) })
        h["host"] = Self.hostHeader(url)
        let names = h.keys.sorted()
        let signed = names.joined(separator: ";")
        let path = url.path(percentEncoded: true)
        let canonical = [method, path.isEmpty ? "/" : path, Self.canonicalQuery(query),
                         names.map { "\($0):\(h[$0]!)\n" }.joined(), signed, payload].joined(separator: "\n")
        let scope = "\(day)/\(region)/\(service)/aws4_request"
        let toSign = ["AWS4-HMAC-SHA256", full, scope, Self.sha256Hex(Data(canonical.utf8))].joined(separator: "\n")
        var k = SymmetricKey(data: Data(("AWS4" + secret).utf8))
        for part in [day, region, service, "aws4_request"] { k = Self.hmac(k, part) }
        let sig = Self.hex(HMAC<SHA256>.authenticationCode(for: Data(toSign.utf8), using: k))
        return (sig, signed)
    }

    /// En-têtes à poser sur la requête (les vôtres + x-amz-date + Authorization). Host est ajouté par URLSession.
    func sign(method: String, url: URL, headers: [String: String] = [:], payload: String = "UNSIGNED-PAYLOAD",
              date: Date = Date()) -> [String: String] {
        let (full, day) = Self.stamps(date)
        var h = headers
        h["x-amz-content-sha256"] = h["x-amz-content-sha256"] ?? payload
        h["x-amz-date"] = full
        let s = signature(method: method, url: url, query: Self.queryItems(url), headers: h, payload: payload, full: full, day: day)
        h["Authorization"] = "AWS4-HMAC-SHA256 Credential=\(accessKey)/\(day)/\(region)/\(service)/aws4_request, SignedHeaders=\(s.signed), Signature=\(s.signature)"
        return h
    }

    /// URL pré-signée (GET par défaut, 7 jours max chez AWS).
    func presign(url: URL, method: String = "GET", expires: Int = 604_800, date: Date = Date()) -> URL {
        let (full, day) = Self.stamps(date)
        let q = Self.queryItems(url) + [
            ("X-Amz-Algorithm", "AWS4-HMAC-SHA256"),
            ("X-Amz-Credential", "\(accessKey)/\(day)/\(region)/\(service)/aws4_request"),
            ("X-Amz-Date", full), ("X-Amz-Expires", "\(expires)"), ("X-Amz-SignedHeaders", "host"),
        ]
        let s = signature(method: method, url: url, query: q, headers: [:], payload: "UNSIGNED-PAYLOAD", full: full, day: day)
        var c = URLComponents(url: url, resolvingAgainstBaseURL: false)!
        c.percentEncodedQuery = Self.canonicalQuery(q) + "&X-Amz-Signature=" + s.signature
        return c.url!
    }

    /// Auto-contrôle avec les vecteurs officiels de la doc AWS « Signature Calculations » (exemples GET Object et URL pré-signée).
    static func selfTest() -> Bool {
        let d = Date(timeIntervalSince1970: 1_369_353_600)   // 2013-05-24T00:00:00Z
        let v = SigV4(accessKey: "AKIAIOSFODNN7EXAMPLE", secret: "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", region: "us-east-1")
        let empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        let auth = v.sign(method: "GET", url: URL(string: "https://examplebucket.s3.amazonaws.com/test.txt")!,
                          headers: ["Range": "bytes=0-9"], payload: empty, date: d)["Authorization"] ?? ""
        let okGet = auth == "AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"
        let pre = v.presign(url: URL(string: "https://examplebucket.s3.amazonaws.com/test.txt")!, expires: 86_400, date: d)
        let okPre = pre.absoluteString.hasSuffix("X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404")
        print("SigV4 GET Object : \(okGet ? "OK" : "ÉCHEC \(auth)")")
        print("SigV4 URL pré-signée : \(okPre ? "OK" : "ÉCHEC \(pre)")")
        return okGet && okPre
    }
}

// MARK: - clients

protocol CloudBackend {
    func upload(file: URL, size: Int64, key: String, progress: @escaping @Sendable (Int64) -> Void) async throws
    func delete(key: String) async throws
    func link(key: String) throws -> URL
}

func backend(_ s: CloudStorage, secret: String? = nil) -> CloudBackend {
    switch s.kind {
    case .s3: return S3Backend(s: s, secret: secret ?? s.secret)
    case .webdav: return WebDAVBackend(s: s, secret: secret ?? s.secret)
    case .ftp: return FTPBackend(s: s, secret: secret ?? s.secret)
    case .sftp, .scp: return SSHBackend(s: s, secret: secret ?? s.secret)
    }
}

/// Remonte la progression d'envoi d'une tâche URLSession.
final class UploadProgress: NSObject, URLSessionTaskDelegate {
    let report: @Sendable (Int64) -> Void
    init(_ r: @escaping @Sendable (Int64) -> Void) { report = r }
    func urlSession(_ s: URLSession, task: URLSessionTask, didSendBodyData _: Int64, totalBytesSent: Int64,
                    totalBytesExpectedToSend _: Int64) { report(totalBytesSent) }
}

private func http(_ r: URLResponse) -> HTTPURLResponse { r as? HTTPURLResponse ?? HTTPURLResponse() }
private func tag(_ name: String, _ body: Data) -> String? {
    guard let s = String(data: body, encoding: .utf8),
          let r = s.range(of: "<\(name)>([^<]*)</\(name)>", options: .regularExpression) else { return nil }
    return String(s[r]).replacingOccurrences(of: "</?\(name)>", with: "", options: .regularExpression)
}
private func httpError(_ code: Int, _ body: Data) -> CloudError {
    switch code {
    case 401: return CloudError(String(localized: "Identifiants refusés (401)"))
    case 403: return CloudError(tag("Message", body).map { String(localized: "Accès refusé (403) : \($0)") }
                                ?? String(localized: "Accès refusé (403)"))
    case 404: return CloudError(String(localized: "Introuvable (404) : vérifie le bucket ou l'URL"))
    default:
        let m = [tag("Code", body), tag("Message", body)].compactMap { $0 }.joined(separator: " : ")
        return CloudError(m.isEmpty ? String(localized: "Le serveur a répondu \(String(code))") : "\(code) \(m)")
    }
}

struct S3Backend: CloudBackend {
    let s: CloudStorage, secret: String
    private static let partMin: Int64 = 16 << 20
    private var signer: SigV4 {
        SigV4(accessKey: s.accessKey.trimmingCharacters(in: .whitespaces), secret: secret,
              region: s.region.trimmingCharacters(in: .whitespaces).isEmpty ? "us-east-1" : s.region.trimmingCharacters(in: .whitespaces))
    }

    func url(_ key: String, _ query: [(String, String)] = []) throws -> URL {
        var e = s.endpoint.trimmingCharacters(in: .whitespacesAndNewlines)
        if !e.contains("://") { e = "https://" + e }
        let bucket = s.bucket.trimmingCharacters(in: .whitespaces)
        guard var c = URLComponents(string: e), let host = c.host, !host.isEmpty, !bucket.isEmpty
        else { throw CloudError(String(localized: "Endpoint ou bucket invalide")) }
        let k = SigV4.encodePath(key)
        if s.pathStyle { c.percentEncodedPath = "/" + SigV4.encode(bucket) + "/" + k }
        else { c.host = bucket + "." + host; c.percentEncodedPath = "/" + k }
        c.percentEncodedQuery = query.isEmpty ? nil : query.map { "\(SigV4.encode($0.0))=\(SigV4.encode($0.1))" }.joined(separator: "&")
        guard let u = c.url else { throw CloudError(String(localized: "Endpoint ou bucket invalide")) }
        return u
    }

    private func request(_ method: String, _ url: URL, body: Data? = nil) -> URLRequest {
        var r = URLRequest(url: url)
        r.httpMethod = method
        let payload = body.map(SigV4.sha256Hex) ?? "UNSIGNED-PAYLOAD"
        for (k, v) in signer.sign(method: method, url: url, payload: payload) { r.setValue(v, forHTTPHeaderField: k) }
        return r
    }

    @discardableResult
    private func send(_ r: URLRequest, body: Data? = nil) async throws -> (Data, HTTPURLResponse) {
        let (d, resp) = if let body { try await URLSession.shared.upload(for: r, from: body) }
                        else { try await URLSession.shared.data(for: r) }
        let h = http(resp)
        guard (200..<300).contains(h.statusCode) else { throw httpError(h.statusCode, d) }
        return (d, h)
    }

    func upload(file: URL, size: Int64, key: String, progress: @escaping @Sendable (Int64) -> Void) async throws {
        let target = try url(key)
        if size <= Cloud.multipartThreshold {
            // streaming direct depuis le fichier, sans tout charger en mémoire
            let (d, r) = try await URLSession.shared.upload(for: request("PUT", target), fromFile: file,
                                                            delegate: UploadProgress(progress))
            guard (200..<300).contains(http(r).statusCode) else { throw httpError(http(r).statusCode, d) }
            return
        }
        // multipart : parties de 16 Mio (plus si le fichier dépasse 10 000 parties), lues une à une
        let (d, _) = try await send(request("POST", try url(key, [("uploads", "")]), body: Data()), body: Data())
        guard let uploadId = tag("UploadId", d) else { throw CloudError(String(localized: "Réponse multipart invalide")) }
        do {
            let partSize = max(Self.partMin, (size + 9_999) / 10_000)
            let fh = try FileHandle(forReadingFrom: file)
            defer { try? fh.close() }
            var etags: [String] = []
            var done: Int64 = 0
            while let chunk = try fh.read(upToCount: Int(partSize)), !chunk.isEmpty {
                try Task.checkCancellation()
                let n = etags.count + 1, base = done
                let r = request("PUT", try url(key, [("partNumber", "\(n)"), ("uploadId", uploadId)]))
                let (pd, resp) = try await URLSession.shared.upload(for: r, from: chunk,
                                                                    delegate: UploadProgress { progress(base + $0) })
                guard (200..<300).contains(http(resp).statusCode) else { throw httpError(http(resp).statusCode, pd) }
                etags.append(http(resp).value(forHTTPHeaderField: "ETag") ?? "")
                done += Int64(chunk.count)
            }
            let xml = "<CompleteMultipartUpload>"
                + etags.enumerated().map { "<Part><PartNumber>\($0.offset + 1)</PartNumber><ETag>\($0.element)</ETag></Part>" }.joined()
                + "</CompleteMultipartUpload>"
            let body = Data(xml.utf8)
            let (cd, _) = try await send(request("POST", try url(key, [("uploadId", uploadId)]), body: body), body: body)
            // S3 peut répondre 200 avec une erreur dans le corps
            if tag("Code", cd) != nil { throw httpError(500, cd) }
        } catch {
            // on abandonne l'envoi pour ne pas laisser de parties facturées
            _ = try? await send(request("DELETE", try url(key, [("uploadId", uploadId)])))
            throw error
        }
    }

    func delete(key: String) async throws { try await send(request("DELETE", try url(key))) }
    func link(key: String) throws -> URL { signer.presign(url: try url(key)) }
}

struct WebDAVBackend: CloudBackend {
    let s: CloudStorage, secret: String

    func url(_ key: String) throws -> URL {
        var base = s.url.trimmingCharacters(in: .whitespacesAndNewlines)
        while base.hasSuffix("/") { base.removeLast() }
        guard let u = URL(string: base + "/" + SigV4.encodePath(key)), u.host != nil
        else { throw CloudError(String(localized: "URL WebDAV invalide")) }
        return u
    }
    private func request(_ method: String, _ url: URL) -> URLRequest {
        var r = URLRequest(url: url)
        r.httpMethod = method
        r.setValue("Basic " + Data("\(s.user):\(secret)".utf8).base64EncodedString(), forHTTPHeaderField: "Authorization")
        return r
    }

    func upload(file: URL, size: Int64, key: String, progress: @escaping @Sendable (Int64) -> Void) async throws {
        // crée les dossiers manquants un par un (405 = existe déjà : on ignore, le PUT dira s'il y a vraiment un souci)
        let dirs = key.split(separator: "/").dropLast()
        for i in dirs.indices {
            let path = dirs[...i].joined(separator: "/") + "/"
            _ = try? await URLSession.shared.data(for: request("MKCOL", try url(path)))
        }
        let (d, r) = try await URLSession.shared.upload(for: request("PUT", try url(key)), fromFile: file,
                                                        delegate: UploadProgress(progress))
        guard (200..<300).contains(http(r).statusCode) else { throw httpError(http(r).statusCode, d) }
    }

    func delete(key: String) async throws {
        let (d, r) = try await URLSession.shared.data(for: request("DELETE", try url(key)))
        let code = http(r).statusCode
        guard (200..<300).contains(code) || code == 404 else { throw httpError(code, d) }
    }
    /// Lien direct (nécessite les identifiants WebDAV pour l'ouvrir).
    func link(key: String) throws -> URL { try url(key) }
}

// MARK: - outils externes (curl, OpenSSH)

/// Lance un exécutable sans shell ; les secrets passent par stdin ou l'environnement, jamais par argv (visible dans ps).
enum Shell {
    struct Result { let code: Int32; let out: String; let err: String }
    private final class Buf: @unchecked Sendable {
        let lock = NSLock(); var out = Data(), err = Data()
        func add(_ d: Data, err e: Bool) { lock.lock(); if e { err.append(d) } else { out.append(d) }; lock.unlock() }
    }

    static func run(_ exe: String, _ args: [String], input: String? = nil, env: [String: String] = [:],
                    onErr: (@Sendable (String) -> Void)? = nil) async throws -> Result {
        try await withCheckedThrowingContinuation { cont in
            let p = Process(), o = Pipe(), e = Pipe(), i = Pipe(), b = Buf()
            p.executableURL = URL(fileURLWithPath: exe)
            p.arguments = args
            p.environment = ProcessInfo.processInfo.environment.merging(env) { $1 }
            p.standardOutput = o; p.standardError = e; p.standardInput = i
            o.fileHandleForReading.readabilityHandler = { b.add($0.availableData, err: false) }
            e.fileHandleForReading.readabilityHandler = { h in
                let d = h.availableData
                b.add(d, err: true)
                onErr?(String(decoding: d, as: UTF8.self))
            }
            p.terminationHandler = { p in
                o.fileHandleForReading.readabilityHandler = nil
                e.fileHandleForReading.readabilityHandler = nil
                b.add(o.fileHandleForReading.readDataToEndOfFile(), err: false)
                b.add(e.fileHandleForReading.readDataToEndOfFile(), err: true)
                b.lock.lock(); defer { b.lock.unlock() }
                cont.resume(returning: Result(code: p.terminationStatus, out: String(decoding: b.out, as: UTF8.self),
                                              err: String(decoding: b.err, as: UTF8.self)))
            }
            do { try p.run() } catch { cont.resume(throwing: error); return }
            if let input { try? i.fileHandleForWriting.write(contentsOf: Data(input.utf8)) }
            try? i.fileHandleForWriting.close()
        }
    }
}

/// FTP / FTPS explicite via /usr/bin/curl. Identifiants passés en config curl sur stdin (-K -).
struct FTPBackend: CloudBackend {
    let s: CloudStorage, secret: String

    private func url(_ path: String) throws -> URL {
        let h = s.host.trimmingCharacters(in: .whitespaces)
        guard !h.isEmpty, let u = URL(string: "ftp://\(h)\(s.port > 0 ? ":\(s.port)" : "")/" + SigV4.encodePath(path))
        else { throw CloudError(String(localized: "Hôte invalide")) }
        return u
    }
    /// Config curl : les guillemets et antislashs sont échappés.
    private var config: String {
        func q(_ v: String) -> String { "\"" + v.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"") + "\"" }
        var c = s.user.isEmpty ? "" : "user = \(q(s.user + ":" + secret))\n"
        if s.ftps { c += "ssl-reqd\n" }
        if s.ftps && s.insecureTLS { c += "insecure\n" }
        return c + "connect-timeout = 20\n"
    }
    private func curl(_ args: [String], onErr: (@Sendable (String) -> Void)? = nil) async throws {
        let r = try await Shell.run("/usr/bin/curl", ["-K", "-"] + args, input: config, onErr: onErr)
        guard r.code == 0 else {
            // ex. « curl: (67) Access denied: 530 »
            let line = r.err.split(whereSeparator: { $0 == "\n" || $0 == "\r" }).last { $0.hasPrefix("curl:") }
            switch r.code {
            case 67: throw CloudError(String(localized: "Identifiants refusés (401)"))
            case 7: throw CloudError(String(localized: "Connexion impossible au serveur"))
            case 60: throw CloudError(String(localized: "Certificat du serveur non reconnu (auto-signé ?)"))
            default: throw CloudError(line.map(String.init) ?? "curl \(r.code)")
            }
        }
    }

    func upload(file: URL, size: Int64, key: String, progress: @escaping @Sendable (Int64) -> Void) async throws {
        // la barre de progression de curl (stderr) commence par le pourcentage global
        try await curl(["--ftp-create-dirs", "-T", file.path, try url(key).absoluteString]) { chunk in
            for line in chunk.split(whereSeparator: { $0 == "\r" || $0 == "\n" }) {
                if let pct = line.split(separator: " ").first.flatMap({ Int64($0) }), pct <= 100 { progress(size * pct / 100) }
            }
        }
    }
    func delete(key: String) async throws {
        // -Q part avant le CWD de l'URL : chemin complet depuis le dossier de connexion
        try await curl(["-sS", "-o", "/dev/null", "-Q", "DELE \(key)", try url("").absoluteString])
    }
    /// Pas de lien partageable : adresse du fichier, sans mot de passe.
    func link(key: String) throws -> URL {
        var c = URLComponents(url: try url(key), resolvingAgainstBaseURL: false)!
        if !s.user.isEmpty { c.user = s.user }
        return c.url!
    }
}

/// SFTP (sftp -b) et SCP (scp + ssh pour mkdir/rm) via OpenSSH système.
/// Mot de passe ou phrase de passe : SSH_ASKPASS forcé vers un script temporaire qui lit une variable d'environnement.
struct SSHBackend: CloudBackend {
    let s: CloudStorage, secret: String

    private var target: String { (s.user.isEmpty ? "" : s.user + "@") + s.host.trimmingCharacters(in: .whitespaces) }
    /// Dossier absolu si le dossier saisi commence par « / », sinon relatif au dossier personnel distant.
    private func remote(_ key: String) -> String { s.folder.hasPrefix("/") ? "/" + key : key }
    private static var knownHosts: String { Store.supportDir.appendingPathComponent("known_hosts").path }

    private var options: [String] {
        // BatchMode=no en premier : sftp -b ajoute BatchMode=yes, et ssh garde la première valeur lue
        var o = ["-o", "BatchMode=no", "-o", "StrictHostKeyChecking=accept-new", "-o", "UserKnownHostsFile=\(Self.knownHosts)",
                 "-o", "ConnectTimeout=20", "-o", "NumberOfPasswordPrompts=1"]
        if s.port > 0 { o += ["-o", "Port=\(s.port)"] }
        if !s.keyPath.isEmpty { o += ["-i", (s.keyPath as NSString).expandingTildeInPath, "-o", "IdentitiesOnly=yes"] }
        return o
    }

    private func run(_ exe: String, _ args: [String], input: String? = nil) async throws {
        guard !s.host.trimmingCharacters(in: .whitespaces).isEmpty else { throw CloudError(String(localized: "Hôte invalide")) }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("rafale-askpass-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        defer { try? FileManager.default.removeItem(at: dir) }
        let askpass = dir.appendingPathComponent("askpass")
        try Data("#!/bin/sh\nprintf '%s\\n' \"$RAFALE_ASKPASS\"\n".utf8).write(to: askpass)
        try FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: askpass.path)
        let r = try await Shell.run(exe, options + args, input: input, env: [
            "SSH_ASKPASS": askpass.path, "SSH_ASKPASS_REQUIRE": "force", "RAFALE_ASKPASS": secret, "DISPLAY": ":0",
        ])
        guard r.code == 0 else { throw Self.error(r.err) }
    }

    static func error(_ err: String) -> CloudError {
        if err.contains("REMOTE HOST IDENTIFICATION HAS CHANGED") || err.contains("Host key verification failed") {
            return CloudError(String(localized: "L'empreinte du serveur a changé. Si c'est normal (serveur réinstallé), retire sa ligne dans \(knownHosts)"))
        }
        if err.contains("Permission denied") { return CloudError(String(localized: "Identifiants refusés (401)")) }
        if err.contains("Connection refused") || err.contains("timed out") || err.contains("Could not resolve") {
            return CloudError(String(localized: "Connexion impossible au serveur"))
        }
        let last = err.split(separator: "\n").map { $0.trimmingCharacters(in: .whitespaces) }.last { !$0.isEmpty }
        return CloudError(last ?? "ssh")
    }

    /// Guillemets pour le mode batch de sftp (qui développe aussi les jokers).
    private static func sq(_ v: String) -> String {
        var r = ""
        for ch in v { if "\\\"*?[]".contains(ch) { r.append("\\") }; r.append(ch) }
        return "\"" + r + "\""
    }
    /// Guillemets pour une commande shell distante (ssh).
    private static func shq(_ v: String) -> String { "'" + v.replacingOccurrences(of: "'", with: "'\\''") + "'" }

    func upload(file: URL, size: Int64, key: String, progress: @escaping @Sendable (Int64) -> Void) async throws {
        let path = remote(key), parent = (path as NSString).deletingLastPathComponent
        if s.kind == .sftp {
            var cmds = ""
            var acc = path.hasPrefix("/") ? "/" : ""
            for part in parent.split(separator: "/") {          // « - » : on ignore l'échec si le dossier existe déjà
                acc += part
                cmds += "-mkdir \(Self.sq(acc))\n"
                acc += "/"
            }
            cmds += "put \(Self.sq(file.path)) \(Self.sq(path))\n"
            try await run("/usr/bin/sftp", ["-b", "-", target], input: cmds)
        } else {
            if !parent.isEmpty { try await run("/usr/bin/ssh", [target, "mkdir -p -- " + Self.shq(parent)]) }
            // scp récent passe par le protocole SFTP : le chemin distant n'est pas interprété par un shell
            try await run("/usr/bin/scp", ["-q", file.path, target + ":" + path])
        }
        progress(size)
    }

    func delete(key: String) async throws {
        if s.kind == .sftp { try await run("/usr/bin/sftp", ["-b", "-", target], input: "rm \(Self.sq(remote(key)))\n") }
        else { try await run("/usr/bin/ssh", [target, "rm -f -- " + Self.shq(remote(key))]) }
    }
    /// Pas de lien partageable : adresse sftp:// du fichier.
    func link(key: String) throws -> URL {
        var c = URLComponents()
        c.scheme = "sftp"; c.host = s.host; c.user = s.user.isEmpty ? nil : s.user
        c.port = s.port > 0 ? s.port : nil
        c.path = "/" + (s.folder.hasPrefix("/") ? String(remote(key).dropFirst()) : remote(key))
        guard let u = c.url else { throw CloudError(String(localized: "Hôte invalide")) }
        return u
    }
}

// MARK: - file d'envois

@MainActor
final class Cloud: ObservableObject {
    static let shared = Cloud()
    /// Au-delà : envoi S3 multipart. ponytail: seuil fixe, à exposer en réglage si un fournisseur limite plus bas.
    nonisolated static let multipartThreshold: Int64 = 100 << 20

    @Published var storages: [CloudStorage] = [] { didSet { save(storages, storagesURL) } }
    @Published var uploads: [CloudUpload] = []
    private var tasks: [UUID: Task<Void, Never>] = [:]

    private var storagesURL: URL { Store.shared.support.appendingPathComponent("cloud-storages.json") }
    private var uploadsURL: URL { Store.shared.support.appendingPathComponent("cloud-uploads.json") }

    private init() {
        if let d = try? Data(contentsOf: storagesURL),
           let s = try? JSONDecoder().decode([CloudStorage].self, from: d) { storages = s }
        if let d = try? Data(contentsOf: uploadsURL),
           let u = try? JSONDecoder().decode([CloudUpload].self, from: d) {
            // un envoi coupé par la fermeture de l'app ne reprend pas tout seul : on le marque à réessayer
            uploads = u.map { var x = $0; if x.state == .uploading { x.state = .failed; x.error = String(localized: "Interrompu") }; return x }
        }
    }

    private func save<T: Encodable>(_ v: T, _ url: URL) { try? JSONEncoder().encode(v).write(to: url) }
    private func saveUploads() { save(uploads, uploadsURL) }

    func storage(_ id: UUID) -> CloudStorage? { storages.first { $0.id == id } }
    var activeCount: Int { uploads.filter { $0.state == .uploading }.count }
    func filtered(_ q: String) -> [CloudUpload] {
        uploads.filter { matches(q, $0.name, $0.key, storage($0.storageID)?.displayName ?? "") }
    }

    // stockages

    func save(_ s: CloudStorage, secret: String) {
        Keychain.set(secret, s.id.uuidString)
        if let i = storages.firstIndex(where: { $0.id == s.id }) { storages[i] = s } else { storages.append(s) }
    }
    func remove(_ s: CloudStorage) {
        Keychain.set("", s.id.uuidString)
        storages.removeAll { $0.id == s.id }
    }

    /// Envoie puis supprime un petit fichier : vérifie l'URL, les identifiants et le droit d'écriture. nil = OK.
    func test(_ s: CloudStorage, secret: String) async -> String? {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("rafale-test-\(UUID().uuidString).txt")
        defer { try? FileManager.default.removeItem(at: tmp) }
        do {
            try Data("Rafale\n".utf8).write(to: tmp)
            let b = backend(s, secret: secret), key = s.key(for: ".rafale-test.txt")
            try await b.upload(file: tmp, size: 7, key: key) { _ in }
            try await b.delete(key: key)
            return nil
        } catch { return error.localizedDescription }
    }

    // envois

    /// Appelé à chaque téléchargement terminé : envoi vers les stockages en mode automatique.
    func downloadFinished(_ f: Finished) {
        for s in storages where s.accepts(f.name) { upload(f, to: s, deleteLocal: s.deleteLocal) }
    }

    // téléchargement direct dans un stockage
    // ponytail: aria2 écrit d'abord dans un dossier tampon puis on envoie ; un vrai flux GET→PUT casserait
    // le multi-connexions et la reprise. À revoir seulement si le disque local devient la limite.

    /// Caches/Rafale/direct/<id du stockage>[/=<dossier distant encodé>] : le dossier encode la destination
    /// (et le dossier distant choisi à la capture), ce qui survit à un redémarrage d'aria2.
    nonisolated static let directRoot: URL = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("Rafale/direct")
    var directTargets: [CloudStorage] { storages }   // tout stockage peut servir de destination directe

    func directDir(_ s: CloudStorage, folder: String? = nil) -> String {
        var d = Self.directRoot.appendingPathComponent(s.id.uuidString)
        if let f = folder.map(CloudStorage.cleanFolder), f != CloudStorage.cleanFolder(s.folder),
           let enc = f.addingPercentEncoding(withAllowedCharacters: .alphanumerics) {
            d = d.appendingPathComponent("=" + enc)
        }
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d.path
    }
    /// Stockage de destination si le fichier a été téléchargé dans le dossier tampon (avec le dossier distant choisi).
    func directStorage(for path: String) -> CloudStorage? {
        let root = Self.directRoot.path + "/"
        guard path.hasPrefix(root) else { return nil }
        let parts = path.dropFirst(root.count).split(separator: "/", maxSplits: 2)
        guard let first = parts.first, let id = UUID(uuidString: String(first)), var s = storage(id) else { return nil }
        // ponytail: SSH garde le chemin absolu/relatif du stockage (« / » initial du dossier enregistré)
        if parts.count > 2, parts[1].hasPrefix("="), let f = String(parts[1].dropFirst()).removingPercentEncoding { s.folder = f }
        return s
    }

    func upload(_ f: Finished, to s: CloudStorage, deleteLocal: Bool = false) {
        let size = (try? FileManager.default.attributesOfItem(atPath: f.path)[.size] as? Int64) ?? f.size
        var u = CloudUpload(name: f.name, localPath: f.path, storageID: s.id, key: s.key(for: f.name),
                            size: size, deleteLocalAfter: deleteLocal)
        u.source = f.id
        uploads.insert(u, at: 0)
        run(u.id)
    }

    func retry(_ u: CloudUpload) { run(u.id) }

    func forget(_ u: CloudUpload) {
        tasks[u.id]?.cancel(); tasks[u.id] = nil
        uploads.removeAll { $0.id == u.id }
        saveUploads()
    }

    func deleteRemote(_ u: CloudUpload) async {
        guard let s = storage(u.storageID) else { forget(u); return }
        do { try await backend(s).delete(key: u.key); forget(u) } catch {
            Store.shared.notify(String(localized: "Suppression impossible"), error.localizedDescription)
        }
    }

    func link(_ u: CloudUpload) -> String? { link(storage: u.storageID, key: u.key) }
    func link(storage id: UUID, key: String) -> String? {
        guard let s = storage(id) else { return nil }
        return (try? backend(s).link(key: key))?.absoluteString
    }

    private func update(_ id: UUID, _ f: (inout CloudUpload) -> Void) {
        if let i = uploads.firstIndex(where: { $0.id == id }) { f(&uploads[i]) }
    }

    private func progress(_ id: UUID, _ sent: Int64) {
        guard let i = uploads.firstIndex(where: { $0.id == id }), uploads[i].state == .uploading else { return }
        // ne republie qu'à chaque 0,5 % pour ne pas noyer SwiftUI
        if sent - uploads[i].sent >= max(uploads[i].size / 200, 1) { uploads[i].sent = min(sent, uploads[i].size) }
    }

    private func run(_ id: UUID) {
        guard let u = uploads.first(where: { $0.id == id }) else { return }
        update(id) { $0.state = .uploading; $0.sent = 0; $0.error = nil; $0.date = Date() }
        saveUploads()
        guard let s = storage(u.storageID) else { return fail(id, String(localized: "Stockage supprimé")) }
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: u.localPath, isDirectory: &isDir) else {
            return fail(id, String(localized: "Fichier local introuvable"))
        }
        // ponytail: pas d'envoi de dossier (torrents multi-fichiers) ; à faire fichier par fichier si besoin
        guard !isDir.boolValue else { return fail(id, String(localized: "Les dossiers ne sont pas pris en charge")) }
        // secret lu seulement maintenant, au moment de l'envoi (jamais au lancement)
        let secret = Keychain.get(s.id.uuidString)
        if s.kind == .s3 && (secret ?? "").isEmpty {
            return fail(id, String(localized: "Secret introuvable dans le Trousseau (accès refusé ?) : ouvre le stockage et enregistre-le à nouveau"))
        }
        let b = backend(s, secret: secret ?? ""), file = URL(fileURLWithPath: u.localPath)
        tasks[id] = Task {
            do {
                try await b.upload(file: file, size: u.size, key: u.key) { sent in
                    Task { @MainActor in Cloud.shared.progress(id, sent) }
                }
                update(id) { $0.state = .done; $0.sent = $0.size }
                saveUploads()
                Store.shared.notify(String(localized: "Envoi terminé"), "\(u.name) → \(s.displayName)")
                deleteLocalIfDone(u)
            } catch {
                if !Task.isCancelled { fail(id, error.localizedDescription) }
            }
            tasks[id] = nil
        }
    }

    private func fail(_ id: UUID, _ message: String) {
        update(id) { $0.state = .failed; $0.error = message }
        saveUploads()
        if let u = uploads.first(where: { $0.id == id }) {
            Store.shared.notify(String(localized: "Échec de l'envoi : \(u.name)"), message)
        }
    }

    /// Supprime le fichier local quand tous les envois de ce téléchargement sont terminés et que l'un d'eux le demande.
    /// Regroupement par entrée d'historique, pas par chemin : un ancien envoi du même chemin ne doit rien déclencher.
    private func deleteLocalIfDone(_ u: CloudUpload) {
        guard let src = u.source else { return }
        let same = uploads.filter { $0.source == src }
        guard same.contains(where: \.deleteLocalAfter), same.allSatisfy({ $0.state == .done }) else { return }
        try? FileManager.default.removeItem(atPath: u.localPath)
    }
}

// MARK: - vérification en ligne de commande

/// `Rafale --cloud-check <stockage.json> <fichier>` envoie le fichier et affiche le lien ;
/// `Rafale --cloud-delete <stockage.json> <clé>` le supprime. Secret lu dans RAFALE_SECRET.
private final class Seen: @unchecked Sendable {
    let lock = NSLock(); var count = 0, last: Int64 = 0
    func add(_ v: Int64) { lock.lock(); count += 1; last = v; lock.unlock() }
}

enum CloudCheck {
    static func run(_ args: [String]) -> Int32? {
        // `--keychain-set <compte>` : range RAFALE_SECRET dans le Trousseau depuis l'app elle-même (élément dont elle est propriétaire)
        // `--keychain-check <compte>` : affiche si le secret est lisible et l'empreinte SHA-256 (jamais le secret)
        if let i = args.firstIndex(of: "--keychain-set"), args.count > i + 1 {
            Keychain.set(ProcessInfo.processInfo.environment["RAFALE_SECRET"] ?? "", args[i + 1]); return 0
        }
        if let i = args.firstIndex(of: "--keychain-check"), args.count > i + 1 {
            let v = Keychain.get(args[i + 1])
            print(v.map { "lisible, sha256 " + SigV4.sha256Hex(Data($0.utf8)).prefix(12) } ?? "illisible")
            return v == nil ? 1 : 0
        }
        guard let i = args.firstIndex(where: { $0 == "--cloud-check" || $0 == "--cloud-delete" }), args.count > i + 2,
              let d = try? Data(contentsOf: URL(fileURLWithPath: args[i + 1])),
              let s = try? JSONDecoder().decode(CloudStorage.self, from: d) else { return nil }
        let b = backend(s, secret: ProcessInfo.processInfo.environment["RAFALE_SECRET"] ?? "")
        let arg = args[i + 2], deleting = args[i] == "--cloud-delete"
        let done = DispatchSemaphore(value: 0)
        var code: Int32 = 0
        Task.detached {
            do {
                if deleting {
                    try await b.delete(key: arg); print("supprimé : \(arg)")
                } else {
                    let file = URL(fileURLWithPath: arg)
                    let size = (try FileManager.default.attributesOfItem(atPath: arg)[.size] as? Int64) ?? 0
                    let key = s.key(for: file.lastPathComponent)
                    print(s.kind != .s3 ? "mode : \(s.kind.title)" : size > Cloud.multipartThreshold ? "mode : multipart" : "mode : PUT simple")
                    let t = Date(), seen = Seen()
                    try await b.upload(file: file, size: size, key: key) { seen.add($0) }
                    print("progression : \(seen.count) remontées, dernière \(seen.last) octets")
                    print(String(format: "envoyé : %@ (%lld octets, %.1f s)", key, size, Date().timeIntervalSince(t)))
                    print("lien : \(try b.link(key: key).absoluteString)")
                }
            } catch { print("ÉCHEC : \(error.localizedDescription)"); code = 1 }
            done.signal()
        }
        done.wait()
        return code
    }
}
