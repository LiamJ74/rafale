import CryptoKit
import Foundation
import Security

// MARK: - modèles

/// Un stockage distant. Le secret (clé secrète S3, mot de passe, phrase de passe de clé SSH) est dans le Trousseau, jamais ici.
struct CloudStorage: Codable, Identifiable, Equatable, Hashable {
    enum Kind: String, Codable, CaseIterable {
        case s3, webdav, ftp, sftp, scp, kdrive
        var title: String { ["s3": "S3", "webdav": "WebDAV", "ftp": "FTP", "sftp": "SFTP", "scp": "SCP", "kdrive": "kDrive"][rawValue]! }
        /// Lien partageable (URL pré-signée / URL WebDAV / drive kDrive) ; sinon on copie le chemin distant.
        var shareable: Bool { self == .s3 || self == .webdav || self == .kdrive }
        var usesHost: Bool { self == .ftp || self == .sftp || self == .scp }
        var isSSH: Bool { self == .sftp || self == .scp }
        /// sftp/scp sans terminal n'affichent pas de progression.
        var reportsProgress: Bool { !isSSH }
        var icon: String { self == .s3 ? "externaldrive.fill.badge.icloud" : self == .kdrive ? "cloud.fill" : isSSH ? "terminal.fill" : "server.rack" }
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
    // kDrive (API Infomaniak) : ID du drive ; le jeton d'API est le secret
    var driveId = ""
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
    /// WebDAV : envoi par morceaux détecté au test (WebDAVBackend.nextcloud…), "" = pas encore testé.
    var chunkMethod = ""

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
        driveId = v(.driveId, z.driveId); chunkMethod = v(.chunkMethod, z.chunkMethod)
    }

    var displayName: String {
        guard name.isEmpty else { return name }
        switch kind {
        case .s3: return bucket
        case .webdav: return URL(string: url)?.host ?? url
        case .kdrive: return "kDrive \(driveId)"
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
    var fileId: String? = nil        // kDrive : id du fichier créé (lien direct)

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
        deleteLocalAfter = v(.deleteLocalAfter, false); source = v(.source, nil); fileId = v(.fileId, nil)
    }
    var progress: Double { size > 0 ? Double(sent) / Double(size) : 0 }
}

struct CloudError: LocalizedError {
    let message: String
    /// État distant introuvable (404, envoi expiré) : l'envoi par morceaux reprend tout, une fois.
    var notFound = false
    init(_ m: String, notFound: Bool = false) { message = m; self.notFound = notFound }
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

/// État de reprise d'un envoi par morceaux, persisté avec le téléchargement (classe : les backends le modifient).
final class ChunkResume: Codable, @unchecked Sendable {
    var uploadId: String? = nil     // S3 multipart, dossier d'envoi Nextcloud, session kDrive (« jeton\nurl »)
    var etags: [String] = []        // parties S3 déjà envoyées
    var started = false             // FTP/SFTP/WebDAV : un essai a déjà écrit côté serveur
    var offset: Int64 = 0           // octets confirmés côté serveur
    var method: String? = nil       // WebDAV : méthode figée au départ
    var fileId: String? = nil       // kDrive : id du fichier créé (lien direct)
    init() {}
}

/// Téléchargement direct vers un stockage : taille d'un morceau (espace local nécessaire).
let directChunk: Int64 = 1 << 30

/// Morceau commençant à `offset` : numéro (1…) et dernier octet inclus.
func chunkAt(_ offset: Int64, _ total: Int64, _ size: Int64 = directChunk) -> (part: Int, end: Int64) {
    (Int(offset / size) + 1, min(total, offset + size) - 1)
}
func chunkCount(_ total: Int64, _ size: Int64 = directChunk) -> Int { Int((total + size - 1) / size) }
/// Ajout d'un morceau de `size` octets prévu à `base`, le serveur ayant déjà `have` octets : octets déjà présents (à sauter).
func appendSkip(_ have: Int64, _ base: Int64, _ size: Int64) throws -> Int64 {
    if have < base { throw CloudError("remote \(have) < \(base)", notFound: true) }
    return min(have - base, size)
}
/// Dossier enfant / parent d'un chemin distant (garde le « / » initial d'un chemin absolu).
func childFolder(_ folder: String, _ name: String) -> String {
    CloudStorage.cleanFolder(folder.isEmpty ? name : folder.replacingOccurrences(of: "/+$", with: "", options: .regularExpression) + "/" + name)
}
func parentFolder(_ folder: String) -> String {
    let f = CloudStorage.cleanFolder(folder)
    guard let i = f.lastIndex(of: "/") else { return "" }
    let p = String(f[..<i])
    return p.isEmpty && f.hasPrefix("/") ? "/" : p
}

protocol CloudBackend {
    func upload(file: URL, size: Int64, key: String, progress: @escaping @Sendable (Int64) -> Void) async throws
    func delete(key: String) async throws
    func link(key: String) throws -> URL
    /// Sous-dossiers de `folder` (même forme que CloudStorage.folder ; "" = racine), triés.
    func dirs(_ folder: String) async throws -> [String]
    /// Envoi par morceaux : `file` contient les octets [offset, offset + taille) du fichier final `key` de `total` octets
    /// (SFTP : fichier creux, les données sont déjà à leur position `offset`). Morceau n° `part` (1…), dans l'ordre ;
    /// un morceau peut être renvoyé (reprise) ; le dernier finalise. CloudError.notFound = état distant perdu.
    func putChunk(file: URL, key: String, part: Int, offset: Int64, total: Int64, resume: ChunkResume) async throws
    /// Abandonne un envoi resté à moitié (parties S3 facturées, fichier partiel).
    func abort(key: String, resume: ChunkResume) async
}

extension CloudBackend {
    func putChunk(file: URL, key: String, part: Int, offset: Int64, total: Int64, resume: ChunkResume) async throws {
        throw CloudError("chunks")
    }
    func abort(key: String, resume: ChunkResume) async {}
}

func backend(_ s: CloudStorage, secret: String? = nil) -> CloudBackend {
    switch s.kind {
    case .s3: return S3Backend(s: s, secret: secret ?? s.secret)
    case .webdav: return WebDAVBackend(s: s, secret: secret ?? s.secret)
    case .ftp: return FTPBackend(s: s, secret: secret ?? s.secret)
    case .sftp, .scp: return SSHBackend(s: s, secret: secret ?? s.secret)
    case .kdrive: return KDriveBackend(s: s, token: secret ?? s.secret)
    }
}

private func fileSize(_ u: URL) -> Int64 { (try? FileManager.default.attributesOfItem(atPath: u.path)[.size] as? Int64) ?? 0 }
private func xmlText(_ s: String) -> String {
    s.replacingOccurrences(of: "&lt;", with: "<").replacingOccurrences(of: "&gt;", with: ">")
        .replacingOccurrences(of: "&quot;", with: "\"").replacingOccurrences(of: "&apos;", with: "'").replacingOccurrences(of: "&amp;", with: "&")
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
    case 404: return CloudError(String(localized: "Introuvable (404) : vérifie le bucket ou l'URL"), notFound: true)
    default:
        let m = [tag("Code", body), tag("Message", body)].compactMap { $0 }.joined(separator: " : ")
        return CloudError(m.isEmpty ? String(localized: "Le serveur a répondu \(String(code))") : "\(code) \(m)")
    }
}
/// Requête quelconque (méthodes WebDAV comprises), corps facultatif depuis un fichier ; erreur si pas 2xx.
@discardableResult
private func ok(_ r: URLRequest, file: URL? = nil, body: Data? = nil) async throws -> (Data, HTTPURLResponse) {
    let (d, resp) = if let file { try await URLSession.shared.upload(for: r, fromFile: file) }
                    else if let body { try await URLSession.shared.upload(for: r, from: body) }
                    else { try await URLSession.shared.data(for: r) }
    let h = http(resp)
    guard (200..<300).contains(h.statusCode) else { throw httpError(h.statusCode, d) }
    return (d, h)
}
private extension URLRequest {
    func with(_ headers: [String: String]) -> URLRequest {
        var r = self
        for (k, v) in headers { r.setValue(v, forHTTPHeaderField: k) }
        return r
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

    /// Un morceau = une partie multipart (≥ 5 Mio sauf la dernière : directChunk convient, 10 000 parties = 10 Tio).
    func putChunk(file: URL, key: String, part: Int, offset: Int64, total: Int64, resume: ChunkResume) async throws {
        let last = offset + fileSize(file) >= total
        // multipart perdu alors que les parties précédentes ne sont plus en local : tout reprendre
        let id: String
        if let u = resume.uploadId { id = u } else {
            guard part == 1 else { throw CloudError("multipart", notFound: true) }
            let (d, _) = try await send(request("POST", try url(key, [("uploads", "")]), body: Data()), body: Data())
            guard let u = tag("UploadId", d) else { throw CloudError(String(localized: "Réponse multipart invalide")) }
            id = u; resume.uploadId = u; resume.etags = []
        }
        do {
            let (pd, resp) = try await URLSession.shared.upload(
                for: request("PUT", try url(key, [("partNumber", "\(part)"), ("uploadId", id)])), fromFile: file)
            guard (200..<300).contains(http(resp).statusCode) else { throw httpError(http(resp).statusCode, pd) }
            resume.etags = Array((resume.etags + Array(repeating: "", count: max(0, part - resume.etags.count))).prefix(part))
            resume.etags[part - 1] = http(resp).value(forHTTPHeaderField: "ETag") ?? ""
            guard last else { return }
            let xml = "<CompleteMultipartUpload>"
                + resume.etags.enumerated().map { "<Part><PartNumber>\($0.offset + 1)</PartNumber><ETag>\($0.element)</ETag></Part>" }.joined()
                + "</CompleteMultipartUpload>"
            let (cd, _) = try await send(request("POST", try url(key, [("uploadId", id)]), body: Data(xml.utf8)), body: Data(xml.utf8))
            if tag("Code", cd) != nil { throw httpError(500, cd) }
            resume.uploadId = nil; resume.etags = []
        } catch let e as CloudError where e.notFound && last {
            // déjà assemblé (coupure juste après Complete) : le fichier final est là, entier
            let (_, h) = try await URLSession.shared.data(for: request("HEAD", try url(key)))
            guard http(h).expectedContentLength == total else { throw e }
            resume.uploadId = nil; resume.etags = []
        }
    }

    func abort(key: String, resume: ChunkResume) async {
        guard let id = resume.uploadId else { return }
        _ = try? await send(request("DELETE", try url(key, [("uploadId", id)])))
        resume.uploadId = nil; resume.etags = []
    }

    // ponytail: 1re page (1000 dossiers), suivre ContinuationToken si un jour il en faut plus
    func dirs(_ folder: String) async throws -> [String] {
        let t = folder.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let prefix = t.isEmpty ? "" : t + "/"
        let (d, _) = try await send(request("GET", try url("", [("list-type", "2"), ("delimiter", "/"), ("prefix", prefix)])))
        let body = String(decoding: d, as: UTF8.self)
        return body.matches(of: #/<CommonPrefixes>\s*<Prefix>([^<]*)</Prefix>/#).map { m -> String in
            var n = xmlText(String(m.1))
            if n.hasPrefix(prefix) { n.removeFirst(prefix.count) }
            while n.hasSuffix("/") { n.removeLast() }
            return n
        }.filter { !$0.isEmpty }.sorted()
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
        try await mkdirs(key)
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

    // envoi par morceaux

    static let nextcloud = "nextcloud"       // envoi par morceaux v2 (dossier uploads, MOVE .file)
    static let patch = "sabredav"            // PATCH application/x-sabredav-partialupdate
    static let range = "content-range"       // PUT Content-Range (Apache mod_dav)
    static let none = "none"
    static let chunked: Set = [nextcloud, patch, range]

    /// Dossier d'envoi Nextcloud/ownCloud : …/remote.php/dav/uploads/<utilisateur>/<id>.
    private func uploadDir(_ id: String) throws -> URL {
        var base = s.url.trimmingCharacters(in: .whitespacesAndNewlines)
        while base.hasSuffix("/") { base.removeLast() }
        guard let r = base.range(of: "/remote.php/dav") else { throw CloudError(String(localized: "URL WebDAV invalide")) }
        // utilisateur de l'URL (…/files/<id>/…) : peut différer de l'identifiant de connexion (e-mail)
        let tail = base[r.lowerBound...]
        let user = tail.hasPrefix("/remote.php/dav/files/")
            ? String(tail.dropFirst("/remote.php/dav/files/".count).prefix { $0 != "/" }) : SigV4.encode(s.user)
        guard let u = URL(string: base[..<r.lowerBound] + "/remote.php/dav/uploads/\(user)/\(id)") else { throw CloudError(String(localized: "URL WebDAV invalide")) }
        return u
    }

    func putChunk(file: URL, key: String, part: Int, offset: Int64, total: Int64, resume: ChunkResume) async throws {
        let len = fileSize(file), last = offset + len >= total
        if part == 1 { try await mkdirs(key) }
        let method = resume.method ?? s.chunkMethod
        // fichier partiel effacé ou tronqué : écrire plus loin laisserait un trou (Apache remplit de zéros)
        if part > 1, method == Self.patch || method == Self.range, (await size(key) ?? 0) < offset {
            throw CloudError("remote < \(offset)", notFound: true)
        }
        resume.started = true
        switch method {
        case Self.nextcloud:
            let dest = ["Destination": try url(key).absoluteString, "OC-Total-Length": "\(total)"]
            let id: String
            if let u = resume.uploadId { id = u } else {
                guard part == 1 else { throw CloudError("nextcloud", notFound: true) }
                id = "rafale-" + UUID().uuidString
                try await ok(request("MKCOL", try uploadDir(id)).with(dest))
                resume.uploadId = id
            }
            // morceau renvoyé = écrasé ; dossier disparu (expiré) = 404 → tout reprendre
            try await ok(request("PUT", try uploadDir(id).appendingPathComponent(String(format: "%05d", part))).with(dest), file: file)
            if last { try await ok(request("MOVE", try uploadDir(id).appendingPathComponent(".file")).with(dest)); resume.uploadId = nil }
        // 1er morceau : PUT simple (crée / tronque) ; les suivants écrivent à leur position exacte (renvoi idempotent)
        case Self.patch where part > 1:
            try await ok(request("PATCH", try url(key)).with(["Content-Type": "application/x-sabredav-partialupdate",
                                                              "X-Update-Range": "bytes=\(offset)-\(offset + len - 1)"]), file: file)
        case Self.range where part > 1:
            try await ok(request("PUT", try url(key)).with(["Content-Range": "bytes \(offset)-\(offset + len - 1)/*"]), file: file)
        case Self.patch, Self.range: try await ok(request("PUT", try url(key)), file: file)
        default: throw CloudError("chunks")
        }
    }

    func abort(key: String, resume: ChunkResume) async {
        guard resume.started else { return }
        if (resume.method ?? s.chunkMethod) == Self.nextcloud, let id = resume.uploadId, let u = try? uploadDir(id) {
            _ = try? await URLSession.shared.data(for: request("DELETE", u))
        }
        try? await delete(key: key)
        resume.uploadId = nil
    }

    private func mkdirs(_ key: String) async throws {
        // crée les dossiers manquants un par un (405 = existe déjà : on ignore, le PUT dira s'il y a vraiment un souci)
        let dirs = key.split(separator: "/").dropLast()
        for i in dirs.indices {
            _ = try? await URLSession.shared.data(for: request("MKCOL", try url(dirs[...i].joined(separator: "/") + "/")))
        }
    }

    private func propfind(_ u: URL, depth: String, prop: String) async throws -> String {
        let body = Data(#"<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:\#(prop)/></d:prop></d:propfind>"#.utf8)
        let (d, r) = try await URLSession.shared.upload(
            for: request("PROPFIND", u).with(["Depth": depth, "Content-Type": "application/xml; charset=utf-8"]), from: body)
        guard http(r).statusCode == 207 else { throw httpError(http(r).statusCode, d) }
        return String(decoding: d, as: UTF8.self)
    }

    /// Taille distante (PROPFIND Depth 0).
    func size(_ key: String) async -> Int64? {
        guard let x = try? await propfind(try url(key), depth: "0", prop: "getcontentlength"),
              let m = x.firstMatch(of: #/(?i)<(?:[\w-]+:)?getcontentlength\b[^>]*>\s*(\d+)\s*</#) else { return nil }
        return Int64(m.1)
    }

    /// Méthode d'envoi par morceaux de ce serveur, VÉRIFIÉE : un petit fichier envoyé en 2 morceaux doit arriver entier
    /// (taille et contenu). Essais dans l'ordre Nextcloud/ownCloud, SabreDAV PATCH, PUT Content-Range ; sinon none.
    func detectChunking() async -> String {
        let key = s.key(for: ".rafale-chunk-test.bin")
        let tmp = FileManager.default.temporaryDirectory
        for m in (s.url.contains("/remote.php/dav") ? [Self.nextcloud] : []) + [Self.patch, Self.range] {
            // Nextcloud : morceaux de 5 Mo minimum (sauf le dernier)
            let a = Data((0..<(m == Self.nextcloud ? 5 << 20 : 7)).map { UInt8(97 + $0 % 26) }), b = Data("rafale".utf8)
            let f1 = tmp.appendingPathComponent("rafale-chunk1-\(UUID().uuidString)"), f2 = tmp.appendingPathComponent("rafale-chunk2-\(UUID().uuidString)")
            defer { try? FileManager.default.removeItem(at: f1); try? FileManager.default.removeItem(at: f2) }
            let r = ChunkResume(), total = Int64(a.count + b.count)
            r.method = m
            var good = false
            do {
                try a.write(to: f1); try b.write(to: f2)
                try await putChunk(file: f1, key: key, part: 1, offset: 0, total: total, resume: r)
                try await putChunk(file: f2, key: key, part: 2, offset: Int64(a.count), total: total, resume: r)
                if await size(key) == total { good = try await ok(request("GET", try url(key))).0 == a + b }
            } catch {}
            await abort(key: key, resume: r)
            if good { return m }
        }
        return Self.none
    }

    func dirs(_ folder: String) async throws -> [String] {
        let f = folder.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        var base = s.url.trimmingCharacters(in: .whitespacesAndNewlines)
        while base.hasSuffix("/") { base.removeLast() }
        guard let u = f.isEmpty ? URL(string: base + "/") : URL(string: try url(f).absoluteString + "/"), u.host != nil
        else { throw CloudError(String(localized: "URL WebDAV invalide")) }
        let x = try await propfind(u, depth: "1", prop: "resourcetype")
        var me = u.path(percentEncoded: false)
        while me.hasSuffix("/") { me.removeLast() }
        let names = x.split(separator: #/<(?:[\w-]+:)?response\b/#).dropFirst()
            .filter { $0.contains(#/<(?:[\w-]+:)?collection\b/#) }
            .compactMap { $0.firstMatch(of: #/<(?:[\w-]+:)?href[^>]*>([^<]*)</#).map { xmlText(String($0.1)).trimmingCharacters(in: .whitespaces) } }
            .map { h -> String in
                var p = (URL(string: h)?.path(percentEncoded: false)) ?? h
                while p.hasSuffix("/") { p.removeLast() }
                return p
            }
            .filter { $0 != me && !$0.isEmpty }
            .compactMap { $0.split(separator: "/").last.map(String.init) }
        return Array(Set(names)).sorted()
    }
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
    @discardableResult
    private func curl(_ args: [String], onErr: (@Sendable (String) -> Void)? = nil) async throws -> String {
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
        return r.out
    }

    /// Écrit le morceau à la position `offset` de `key` : reprend après ce que le serveur a déjà (APPE), sinon écrase (STOR).
    func putChunk(file: URL, key: String, part: Int, offset: Int64, total: Int64, resume: ChunkResume) async throws {
        let size = fileSize(file)
        // reprise : seulement si un essai précédent a déjà écrit ce fichier (sinon on écrase)
        var have: Int64 = 0
        if resume.started || offset > 0, let out = try? await curl(["-sS", "-I", try url(key).absoluteString]),
           let m = out.firstMatch(of: #/(?i)content-length:\s*(\d+)/#) { have = Int64(m.1) ?? 0 }
        let skip = offset == 0 && have > size ? 0 : try appendSkip(have, offset, size)
        if skip == size && size > 0 { return }
        resume.started = true
        // -C : saute ces octets du morceau local et ajoute (APPE) ; --append : ajoute tout le morceau
        let mode = offset + skip == 0 ? [] : ["--append"] + (skip > 0 ? ["-C", "\(skip)"] : [])
        try await curl(["-sS", "--ftp-create-dirs"] + mode + ["-T", file.path, try url(key).absoluteString])
    }
    func abort(key: String, resume: ChunkResume) async { if resume.started { try? await delete(key: key) } }

    /// Liste LIST façon « ls -l » (lignes commençant par « d »). ponytail: serveurs Unix ; MLSD si un serveur Windows coince.
    func dirs(_ folder: String) async throws -> [String] {
        let f = folder.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let out = try await curl(["-sS", try url(f.isEmpty ? "" : f + "/").absoluteString])
        return out.split(whereSeparator: { $0 == "\n" || $0 == "\r" }).filter { $0.hasPrefix("d") }
            .compactMap { l in l.split(separator: " ", maxSplits: 8, omittingEmptySubsequences: true).dropFirst(8).first.map(String.init) }
            .filter { $0 != "." && $0 != ".." }.sorted()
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

    @discardableResult
    private func run(_ exe: String, _ args: [String], input: String? = nil) async throws -> String {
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
        return r.out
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

    /// SFTP seulement (SCP ne sait pas écrire à une position). Le fichier est creux : le morceau est déjà à `offset`.
    func putChunk(file: URL, key: String, part: Int, offset: Int64, total: Int64, resume: ChunkResume) async throws {
        guard s.kind == .sftp else { throw CloudError("chunks") }
        let path = remote(key), len = fileSize(file) - offset
        resume.started = true
        if offset == 0 { return try await upload(file: file, size: len, key: key) { _ in } }   // 1er morceau : écrase
        let out = try await run("/usr/bin/sftp", ["-b", "-", target], input: "-ls -ln \(Self.sq(path))\n")
        let have = out.split(separator: "\n").first { !$0.hasPrefix("sftp>") && !$0.isEmpty }
            .flatMap { $0.split(separator: " ").dropFirst(4).first }.flatMap { Int64($0) } ?? 0
        if try appendSkip(have, offset, len) == len { return }
        // reput reprend à la taille distante : dans le fichier creux, les octets attendus sont au même endroit
        try await run("/usr/bin/sftp", ["-b", "-", target], input: "reput \(Self.sq(file.path)) \(Self.sq(path))\n")
    }
    func abort(key: String, resume: ChunkResume) async { if resume.started { try? await delete(key: key) } }

    func dirs(_ folder: String) async throws -> [String] {
        let f = folder.isEmpty ? "." : folder
        let lines: [Substring]
        if s.kind == .sftp {
            lines = try await run("/usr/bin/sftp", ["-b", "-", target], input: "ls -la \(Self.sq(f))\n").split(separator: "\n")
                .filter { $0.hasPrefix("d") }
                .compactMap { $0.split(separator: " ", maxSplits: 8, omittingEmptySubsequences: true).dropFirst(8).first }
                .compactMap { $0.split(separator: "/").last }
        } else {
            // SCP : il faut un shell (ls)
            lines = try await run("/usr/bin/ssh", [target, "ls -1Ap -- " + Self.shq(f)]).split(separator: "\n")
                .filter { $0.hasSuffix("/") }.map { $0.dropLast() }
        }
        return lines.map(String.init).filter { !$0.isEmpty && $0 != "." && $0 != ".." }.sorted()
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

// MARK: - kDrive (API Infomaniak)

/// kDrive via l'API officielle (jeton personnel, portée « kDrive »). Envoi par sessions : morceaux de `size`,
/// numérotés sur tout le fichier ; la session vit 4 h au plus (au-delà : notFound, le mode morceaux reprend tout une fois).
/// Chemins relatifs à la racine du drive (dossier n° 1) ; les dossiers manquants sont créés par l'API.
struct KDriveBackend: CloudBackend {
    let s: CloudStorage, token: String
    /// RAFALE_KDRIVE_API : faux serveur local pour les tests.
    var api = ProcessInfo.processInfo.environment["RAFALE_KDRIVE_API"] ?? "https://api.infomaniak.com"
    /// Morceau kDrive : directChunk en est un multiple ; limite API : 1 Go par morceau. RAFALE_KDRIVE_CHUNK : tests.
    var size = Int64(ProcessInfo.processInfo.environment["RAFALE_KDRIVE_CHUNK"] ?? "") ?? 256 << 20
    private static let root = 1

    private var drive: String {
        get throws {
            let d = s.driveId.trimmingCharacters(in: .whitespaces)
            guard !d.isEmpty, d.allSatisfy(\.isNumber) else { throw CloudError(String(localized: "ID du drive invalide")) }
            return d
        }
    }
    private static func enc(_ v: String) -> String { SigV4.encode(v) }
    private static func json(_ v: Any) -> String { String(decoding: (try? JSONSerialization.data(withJSONObject: v)) ?? Data(), as: UTF8.self) }
    private func dirOf(_ key: String) -> String {
        (key as NSString).deletingLastPathComponent.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    /// Appel JSON : erreur HTTP ou {"result":"error"} → CloudError ; renvoie « data ».
    @discardableResult
    private func call(_ method: String, _ url: String, json: String? = nil, file: URL? = nil, data: Data? = nil,
                      progress: (@Sendable (Int64) -> Void)? = nil) async throws -> Any? {
        guard let u = URL(string: url) else { throw CloudError(String(localized: "ID du drive invalide")) }
        var r = URLRequest(url: u)
        r.httpMethod = method
        r.setValue("Bearer " + token.trimmingCharacters(in: .whitespacesAndNewlines), forHTTPHeaderField: "Authorization")
        r.setValue(json != nil ? "application/json" : "application/octet-stream", forHTTPHeaderField: "Content-Type")
        let delegate = progress.map(UploadProgress.init)
        let (d, resp) = if let file { try await URLSession.shared.upload(for: r, fromFile: file, delegate: delegate) }
                        else if let b = data ?? json.map({ Data($0.utf8) }) ?? (method == "POST" ? Data() : nil) {
                            try await URLSession.shared.upload(for: r, from: b, delegate: delegate)
                        } else { try await URLSession.shared.data(for: r) }
        let code = http(resp).statusCode
        let o = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any]
        guard (200..<300).contains(code), o?["result"] as? String != "error" else {
            let e = o?["error"] as? [String: Any]
            let c = e?["code"] as? String ?? ""
            let desc = [c, e?["description"] as? String ?? ""].filter { !$0.isEmpty }.joined(separator: " : ")
            switch code {
            case 401: throw CloudError(String(localized: "Identifiants refusés (401)"))
            case 403: throw CloudError(desc.isEmpty ? String(localized: "Accès refusé (403)") : String(localized: "Accès refusé (403) : \(desc)"))
            default:
                throw CloudError(desc.isEmpty ? String(localized: "Le serveur a répondu \(String(code))") : "\(code) \(desc)",
                                 notFound: code == 404 || c.contains("not_found") || c.contains("session"))
            }
        }
        return o?["data"]
    }

    func upload(file: URL, size len: Int64, key: String, progress: @escaping @Sendable (Int64) -> Void) async throws {
        _ = try await uploadFile(file: file, size: len, key: key, progress: progress)
    }

    /// Envoi complet ; renvoie l'id du fichier créé (lien direct).
    func uploadFile(file: URL, size len: Int64, key: String, progress: @escaping @Sendable (Int64) -> Void) async throws -> String? {
        if len > size {
            let r = ChunkResume()
            try await putChunk(file: file, key: key, part: 1, offset: 0, total: len, resume: r, progress: progress)
            return r.fileId
        }
        // petit fichier : envoi en une requête
        var q = ["directory_id=\(Self.root)"]
        if !dirOf(key).isEmpty { q.append("directory_path=" + Self.enc(dirOf(key))) }
        q += ["file_name=" + Self.enc((key as NSString).lastPathComponent), "total_size=\(len)", "conflict=version"]
        return Self.fileId(try await call("POST", "\(api)/3/drive/\(try drive)/upload?" + q.joined(separator: "&"), file: file, progress: progress))
    }

    /// Réponse de /upload (data = fichier) ou de /finish (data.file) → id du fichier.
    static func fileId(_ d: Any?) -> String? {
        guard let o = d as? [String: Any] else { return nil }
        let id = ((o["file"] as? [String: Any]) ?? o)["id"] as? Int ?? 0
        return id > 0 ? String(id) : nil
    }

    func putChunk(file: URL, key: String, part: Int, offset: Int64, total: Int64, resume: ChunkResume) async throws {
        try await putChunk(file: file, key: key, part: part, offset: offset, total: total, resume: resume, progress: nil)
    }

    /// Un appel = un morceau directChunk (ou le fichier entier), découpé en morceaux kDrive numérotés globalement.
    private func putChunk(file: URL, key: String, part: Int, offset: Int64, total: Int64, resume: ChunkResume,
                          progress: (@Sendable (Int64) -> Void)?) async throws {
        let len = fileSize(file), d = try drive
        if part == 1 || resume.uploadId == nil {
            guard part == 1 else { throw CloudError("session", notFound: true) }
            if resume.uploadId != nil { await abort(key: key, resume: resume) }
            var body: [String: Any] = ["conflict": "version", "directory_id": Self.root, "file_name": (key as NSString).lastPathComponent,
                                       "total_size": total, "total_chunks": max(1, chunkCount(total, size))]
            if !dirOf(key).isEmpty { body["directory_path"] = dirOf(key) }
            guard let o = try await call("POST", "\(api)/3/drive/\(d)/upload/session/start", json: Self.json(body)) as? [String: Any],
                  let t = o["token"] as? String else { throw CloudError(String(localized: "Réponse multipart invalide")) }
            var host = (o["upload_url"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? api
            while host.hasSuffix("/") { host.removeLast() }
            resume.uploadId = t + "\n" + host
            resume.started = true
        }
        let parts = resume.uploadId!.split(separator: "\n").map(String.init)
        let (token, host) = (parts[0], parts.count > 1 ? parts[1] : api)
        var sent: Int64 = 0
        repeat {
            try Task.checkCancellation()
            let n = (offset + sent) / size + 1, base = sent, count = min(size, len - sent)
            // morceau kDrive = tout le fichier, ou copie de la tranche (envoyée depuis le disque : mémoire constante)
            let piece = count == len ? file : try copyRange(file, from: sent, count: count)
            defer { if piece != file { try? FileManager.default.removeItem(at: piece) } }
            try await call("POST", "\(host)/3/drive/\(d)/upload/session/\(token)/chunk?chunk_number=\(n)&chunk_size=\(count)",
                           file: piece, progress: progress.map { p in { @Sendable (v: Int64) in p(base + v) } })
            sent += count
        } while sent < len
        if offset + len >= total {
            resume.fileId = Self.fileId(try await call("POST", "\(api)/3/drive/\(d)/upload/session/\(token)/finish", json: "{}"))
            resume.uploadId = nil
        }
    }

    /// Copie de [from, from + count) de `file` dans un fichier temporaire voisin.
    private func copyRange(_ file: URL, from: Int64, count: Int64) throws -> URL {
        let out = file.deletingLastPathComponent().appendingPathComponent(".kdrive-" + UUID().uuidString)
        FileManager.default.createFile(atPath: out.path, contents: nil)
        let i = try FileHandle(forReadingFrom: file), o = try FileHandle(forWritingTo: out)
        defer { try? i.close(); try? o.close() }
        try i.seek(toOffset: UInt64(from))
        var left = count
        while left > 0 {
            try autoreleasepool {
                let d = try i.read(upToCount: Int(min(left, 8 << 20))) ?? Data()
                if d.isEmpty { throw CloudError("EOF") }
                try o.write(contentsOf: d)
                left -= Int64(d.count)
            }
        }
        return out
    }

    func abort(key: String, resume: ChunkResume) async {
        guard let t = resume.uploadId?.split(separator: "\n").first, let d = try? drive else { return }
        _ = try? await call("DELETE", "\(api)/2/drive/\(d)/upload/session/\(t)")
        resume.uploadId = nil
    }

    /// Identifiant du fichier/dossier `path` (relatif à la racine), nil s'il n'existe pas.
    private func idOf(_ path: String) async throws -> Int? {
        var id = Self.root
        for name in path.split(separator: "/") where !name.isEmpty {
            do {
                let o = try await call("GET", "\(api)/3/drive/\(try drive)/files/\(id)/name?name=\(Self.enc(String(name)))") as? [String: Any]
                guard let n = o?["id"] as? Int, n > 0 else { return nil }
                id = n
            } catch let e as CloudError where e.notFound { return nil }
        }
        return id
    }

    func delete(key: String) async throws {
        guard let id = try await idOf(key) else { return }
        try await call("DELETE", "\(api)/2/drive/\(try drive)/files/\(id)")   // vers la corbeille kDrive
    }

    /// Pas d'appel réseau : lien vers le drive ; vers le fichier avec son id gardé à la fin de l'envoi.
    func link(key: String) throws -> URL { URL(string: "https://ksuite.infomaniak.com/kdrive/app/drive/\(try drive)")! }
    func link(key: String, fileId: String?) throws -> URL {
        try fileId.map { try link(key: key).appendingPathComponent("redirect/" + $0) } ?? link(key: key)
    }

    // ponytail: 1000 premiers éléments du dossier, paginer (cursor) si besoin
    func dirs(_ folder: String) async throws -> [String] {
        guard let id = try await idOf(folder) else { throw CloudError(String(localized: "Introuvable (404) : vérifie le bucket ou l'URL"), notFound: true) }
        let a = try await call("GET", "\(api)/3/drive/\(try drive)/files/\(id)/files?limit=1000") as? [[String: Any]] ?? []
        return a.filter { $0["type"] as? String == "dir" }.compactMap { $0["name"] as? String }.filter { !$0.isEmpty }.sorted()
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

    /// Envoie puis supprime un petit fichier : vérifie l'URL, les identifiants et le droit d'écriture.
    /// WebDAV : détecte aussi la méthode d'envoi par morceaux (à garder dans CloudStorage.chunkMethod).
    nonisolated static func test(_ s: CloudStorage, secret: String) async -> (error: String?, chunkMethod: String) {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("rafale-test-\(UUID().uuidString).txt")
        defer { try? FileManager.default.removeItem(at: tmp) }
        do {
            try Data("Rafale\n".utf8).write(to: tmp)
            let b = backend(s, secret: secret), key = s.key(for: ".rafale-test.txt")
            try await b.upload(file: tmp, size: 7, key: key) { _ in }
            try await b.delete(key: key)
            return (nil, await (b as? WebDAVBackend)?.detectChunking() ?? "")
        } catch { return (error.localizedDescription, "") }
    }

    /// Envoi par morceaux affiché (nil = copie complète).
    nonisolated static func chunkLabel(_ s: CloudStorage) -> String? {
        switch s.kind {
        case .s3: return "S3 multipart"
        case .ftp: return "FTP APPE"
        case .sftp: return "SFTP"
        case .scp: return nil
        case .kdrive: return "kDrive (sessions)"
        case .webdav:
            return [WebDAVBackend.nextcloud: "Nextcloud/ownCloud", WebDAVBackend.patch: "SabreDAV PATCH",
                    WebDAVBackend.range: "PUT Content-Range"][s.chunkMethod]
        }
    }

    /// Le stockage accepte-t-il l'envoi par morceaux ? WebDAV jamais testé : détection maintenant, mémorisée.
    func chunkable(_ s: CloudStorage) async -> Bool {
        if s.kind == .webdav && s.chunkMethod.isEmpty {
            let m = await WebDAVBackend(s: s, secret: s.secret).detectChunking()
            if let i = storages.firstIndex(where: { $0.id == s.id }) { storages[i].chunkMethod = m }
            return WebDAVBackend.chunked.contains(m)
        }
        return Self.chunkLabel(s) != nil
    }

    /// Sous-dossiers distants de `folder` (navigateur de dossiers) ; `secret` : stockage pas encore enregistré.
    nonisolated static func dirs(_ s: CloudStorage, _ folder: String, secret: String? = nil) async throws -> [String] {
        try await backend(s, secret: secret).dirs(CloudStorage.cleanFolder(folder))
    }

    /// Téléchargement direct par morceaux terminé : l'envoi apparaît comme réussi (lien, suppression distante).
    func directDone(_ f: Finished, storage s: CloudStorage) {
        var u = CloudUpload(name: f.name, localPath: "", storageID: s.id, key: f.remoteKey ?? s.key(for: f.name),
                            size: f.size, deleteLocalAfter: false)
        u.source = f.id; u.state = .done; u.sent = f.size; u.fileId = f.remoteFileId
        uploads.insert(u, at: 0)
        saveUploads()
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

    func link(_ u: CloudUpload) -> String? { link(storage: u.storageID, key: u.key, fileId: u.fileId) }
    func link(storage id: UUID, key: String, fileId: String? = nil) -> String? {
        guard let s = storage(id) else { return nil }
        let b = backend(s)
        return (try? (b as? KDriveBackend)?.link(key: key, fileId: fileId) ?? b.link(key: key))?.absoluteString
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
                let progress: @Sendable (Int64) -> Void = { sent in Task { @MainActor in Cloud.shared.progress(id, sent) } }
                var fileId: String?
                if let k = b as? KDriveBackend { fileId = try await k.uploadFile(file: file, size: u.size, key: u.key, progress: progress) }
                else { try await b.upload(file: file, size: u.size, key: u.key, progress: progress) }
                update(id) { $0.state = .done; $0.sent = $0.size; $0.fileId = fileId }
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
        // `--cloud-test <stockage.json>` : test de l'éditeur (envoi + suppression, méthode d'envoi par morceaux)
        // `--cloud-dirs <stockage.json> <dossier>` : sous-dossiers (navigateur)
        // `--chunk-check <stockage.json> <url> <taille morceau> <état.json>` : téléchargement direct par morceaux ;
        //   RAFALE_CHUNK_STOP=n s'arrête après n morceaux (reprise testée en relançant avec le même état)
        let env = ProcessInfo.processInfo.environment
        func storage(_ p: String) -> CloudStorage? {
            (try? Data(contentsOf: URL(fileURLWithPath: p))).flatMap { try? JSONDecoder().decode(CloudStorage.self, from: $0) }
        }
        if let i = args.firstIndex(of: "--cloud-test"), args.count > i + 1, let s = storage(args[i + 1]) {
            return block {
                let r = await Cloud.test(s, secret: env["RAFALE_SECRET"] ?? "")
                var t = s; t.chunkMethod = r.chunkMethod
                print("test : \(r.error ?? "OK") · méthode : \(r.chunkMethod) · morceaux : \(Cloud.chunkLabel(t) ?? "copie complète")")
                if r.error != nil { throw CloudError("test") }
            }
        }
        if let i = args.firstIndex(of: "--cloud-dirs"), args.count > i + 2, let s = storage(args[i + 1]) {
            return block { print("dossiers : \(try await Cloud.dirs(s, args[i + 2], secret: env["RAFALE_SECRET"] ?? ""))") }
        }
        if let i = args.firstIndex(of: "--chunk-check"), args.count > i + 4, let s = storage(args[i + 1]), let size = Int64(args[i + 3]) {
            let stateURL = URL(fileURLWithPath: args[i + 4])
            nonisolated(unsafe) var j = (try? Data(contentsOf: stateURL)).flatMap { try? JSONDecoder().decode(ChunkJob.self, from: $0) }
                ?? ChunkJob(url: args[i + 2], name: URL(string: args[i + 2])?.lastPathComponent ?? "f", storageID: s.id, folder: s.folder, total: 0)
            let stop = Int(env["RAFALE_CHUNK_STOP"] ?? "") ?? .max
            return block {
                if j.total == 0 {
                    guard let p = await ChunkEngine.probe(URL(string: j.url)!, headers: [:]) else { throw CloudError("pas de Range") }
                    j.total = p.total
                }
                print("total \(j.total), reprise à \(j.resume.offset), \(chunkCount(j.total, size)) morceaux")
                let saves = Seen(), job = j
                let dir = FileManager.default.temporaryDirectory.appendingPathComponent("rafale-chunk-check")
                let t = Task {
                    try await ChunkEngine.run(job, storage: s, secret: env["RAFALE_SECRET"], dir: dir, size: size, counter: ChunkCounter()) {
                        try? JSONEncoder().encode(job).write(to: stateURL)
                        saves.add(job.resume.offset)
                        let left = (try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []
                        print("morceau envoyé, offset \(job.resume.offset), tampon local : \(left)")
                        if saves.count >= stop { withUnsafeCurrentTask { $0?.cancel() } }
                    }
                }
                do { try await t.value } catch where saves.count >= stop { print("arrêt simulé"); return }
                try? FileManager.default.removeItem(at: stateURL)
                print("terminé : \(s.key(for: job.name))")
            }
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
                    var link = try b.link(key: key)
                    if let k = b as? KDriveBackend {
                        link = try k.link(key: key, fileId: try await k.uploadFile(file: file, size: size, key: key) { seen.add($0) })
                    } else { try await b.upload(file: file, size: size, key: key) { seen.add($0) } }
                    print("progression : \(seen.count) remontées, dernière \(seen.last) octets")
                    print(String(format: "envoyé : %@ (%lld octets, %.1f s)", key, size, Date().timeIntervalSince(t)))
                    print("lien : \(link.absoluteString)")
                }
            } catch { print("ÉCHEC : \(error.localizedDescription)"); code = 1 }
            done.signal()
        }
        done.wait()
        return code
    }

    /// Exécute `body` jusqu'au bout (hors de l'acteur principal) ; 0 = OK, 1 = échec affiché.
    private static func block(_ body: @escaping @Sendable () async throws -> Void) -> Int32 {
        let done = DispatchSemaphore(value: 0), seen = Seen()
        Task.detached {
            do { try await body() } catch { print("ÉCHEC : \(error.localizedDescription)"); seen.add(1) }
            done.signal()
        }
        done.wait()
        return seen.count == 0 ? 0 : 1
    }

    /// Logique pure du mode morceaux et du navigateur (lancé par --selftest).
    static func selfTest() -> Bool {
        let g = Int64(1) << 30
        var ok = chunkAt(0, 3 * g).part == 1 && chunkAt(0, 3 * g).end == g - 1 && chunkAt(g, 3 * g).part == 2
            && chunkAt(2 * g, 2 * g + 5).end == 2 * g + 4 && chunkCount(3 * g) == 3 && chunkCount(3 * g + 1) == 4
        ok = ok && (try? appendSkip(10, 10, 5)) == 0 && (try? appendSkip(12, 10, 5)) == 2 && (try? appendSkip(99, 10, 5)) == 5
            && (try? appendSkip(3, 10, 5)) == nil
        ok = ok && childFolder("", "a") == "a" && childFolder("a/", "b") == "a/b" && childFolder("/", "srv") == "/srv"
            && parentFolder("a/b") == "a" && parentFolder("a") == "" && parentFolder("/srv") == "/" && parentFolder("/srv/x") == "/srv"
        print("Mode morceaux / dossiers : \(ok ? "OK" : "ÉCHEC")")
        return ok
    }
}
