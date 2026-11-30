import CryptoKit
import Foundation

// Logique pure (vérifiée par --selftest), même modèle qu'Android (Rules.kt, Extract.kt) :
// planificateur, ajout en masse, règles par site, sommes de contrôle, extraction.

// MARK: - planificateur

/// Plage horaire [start, end) en minutes depuis minuit, avec sa limite (Ko/s, 0 = aucune).
/// end < start : passe minuit ; end == start : toute la journée.
struct Slot: Codable, Equatable, Hashable {
    var start: Int, end: Int, limitKBs: Int
    enum CodingKeys: String, CodingKey { case start = "s", end = "e", limitKBs = "l" }
    func contains(_ m: Int) -> Bool {
        start == end ? true : start < end ? (start..<end).contains(m) : (m >= start || m < end)
    }
}

func slotAt(_ slots: [Slot], _ minute: Int) -> Slot? { slots.first { $0.contains(minute) } }
func minuteNow() -> Int { let c = Calendar.current.dateComponents([.hour, .minute], from: Date()); return c.hour! * 60 + c.minute! }
func hhmm(_ m: Int) -> String { String(format: "%02d:%02d", m / 60 % 24, m % 60) }

extension AppSettings {
    /// Limite effective (Ko/s, nil = aucune) : celle de la plage en cours, sinon la limite globale.
    func limitAt(_ minute: Int) -> Int? {
        if let s = slotAt(slots, minute) { return s.limitKBs > 0 ? s.limitKBs : nil }
        return speedLimitKBs
    }
    /// « Ne démarrer qu'en heures creuses » : vrai dans une plage (ou si l'option est inactive / sans plage).
    func mayStart(_ minute: Int) -> Bool { !offPeakOnly || slots.isEmpty || slotAt(slots, minute) != nil }
}

// MARK: - ajout en masse

let bulkMax = 10_000
private let rangeRx = #/\[(\d+)-(\d+)\]|\[([a-z])-([a-z])\]|\[([A-Z])-([A-Z])\]/#

/// Liens collés, un par ligne ; motifs `[001-200]` (zéros de tête conservés) et `[a-z]` développés, plusieurs par lien.
/// Doublons retirés ; nil si le total dépasse `limit`. Mac : les liens magnet passent tels quels.
func expandLinks(_ text: String, limit: Int = bulkMax) -> [String]? {
    var out: [String] = [], seen = Set<String>()
    for raw in text.split(whereSeparator: \.isNewline) {
        let line = raw.trimmingCharacters(in: .whitespaces)
        if line.hasPrefix("magnet:") {
            if seen.insert(line).inserted { out.append(line) }
            if out.count > limit { return nil }
            continue
        }
        guard line.hasPrefix("http://") || line.hasPrefix("https://") else { continue }
        if !expand(line, &out, &seen, limit) { return nil }
    }
    return out
}

private func expand(_ s: String, _ out: inout [String], _ seen: inout Set<String>, _ limit: Int) -> Bool {
    func keep(_ v: String) -> Bool { if seen.insert(v).inserted { out.append(v) }; return out.count <= limit }
    guard let m = s.firstMatch(of: rangeRx) else { return keep(s) }
    let o = m.output
    let values: [String]
    if let a1 = o.1, let b1 = o.2 {
        guard let a = Int64(a1), let b = Int64(b1) else { return keep(s) }
        if abs(b - a) >= limit { return false }
        let width = a1.count > 1 && a1.hasPrefix("0") ? a1.count : 0
        values = stride(from: a, through: b, by: a <= b ? 1 : -1).map {
            let v = String($0); return String(repeating: "0", count: max(0, width - v.count)) + v
        }
    } else {
        let a = (o.3 ?? o.5!).unicodeScalars.first!.value, b = (o.4 ?? o.6!).unicodeScalars.first!.value
        values = stride(from: Int(a), through: Int(b), by: a <= b ? 1 : -1).map { String(UnicodeScalar(UInt32($0))!) }
    }
    for v in values where !expand(s.replacingCharacters(in: m.range, with: v), &out, &seen, limit) { return false }
    return true
}

// MARK: - règles par site

/// Règle de capture : `domain` (sous-domaines compris), `filter` ("" = tout, "torrent", ou catégorie Android :
/// VIDEO, MUSIC, DOCUMENT, ARCHIVE, APP, IMAGE), destination (`dest` = id de stockage + `folder` distant,
/// sinon `dir` local, sinon destination par défaut), `auto` = sans fenêtre.
struct SiteRule: Codable, Equatable, Hashable {
    var domain: String
    var filter = ""
    var dest: String? = nil
    var dir: String? = nil
    var folder: String? = nil
    var auto = false

    func matches(url: String, name: String, referrer: String?) -> Bool {
        guard hostMatches(hostOf(url), domain) || hostMatches(hostOf(referrer), domain) else { return false }
        switch filter {
        case "": return true
        case "torrent":
            return url.hasPrefix("magnet:") || url.split(separator: "?", maxSplits: 1).first.map { $0.lowercased().hasSuffix(".torrent") } == true
                || name.lowercased().hasSuffix(".torrent")
        default: return Category.of(name).rawValue.uppercased() == filter
        }
    }
}

func hostOf(_ url: String?) -> String? {
    guard let u = url, let h = URL(string: u.trimmingCharacters(in: .whitespaces))?.host, !h.isEmpty else { return nil }
    return h.lowercased().replacingOccurrences(of: "\\.+$", with: "", options: .regularExpression)
}

/// Domaine saisi (« c411.org », « *.c411.org », « https://www.c411.org/x ») → « c411.org ».
func cleanDomain(_ raw: String) -> String {
    let t = raw.trimmingCharacters(in: .whitespaces).lowercased()
    var h = t.contains("://") ? hostOf(t) ?? "" : String(t.split(separator: "/", omittingEmptySubsequences: false).first ?? "")
    for p in ["*.", ".", "www."] where h.hasPrefix(p) { h.removeFirst(p.count) }
    while h.hasSuffix(".") { h.removeLast() }
    return h
}

/// `host` est `domain` ou un de ses sous-domaines (« evilc411.org » ne correspond pas à « c411.org »).
func hostMatches(_ host: String?, _ domain: String) -> Bool {
    let d = cleanDomain(domain)
    guard let host, !d.isEmpty else { return false }
    return host == d || host.hasSuffix("." + d)
}

/// Première règle qui correspond.
func ruleFor(_ rules: [SiteRule], url: String, name: String, referrer: String?) -> SiteRule? {
    rules.first { $0.matches(url: url, name: name, referrer: referrer) }
}

// MARK: - sommes de contrôle

/// Somme collée (« abc… », « abc…  fichier.iso », « SHA256 (f) = abc… ») → (algorithme deviné par la longueur, hex minuscule).
func parseSum(_ input: String) -> (algo: String, hex: String)? {
    for m in input.matches(of: #/\b[0-9a-fA-F]+\b/#.wordBoundaryKind(.simple)) {
        let algo: String? = [32: "MD5", 40: "SHA-1", 64: "SHA-256", 128: "SHA-512"][m.output.count]
        if let algo { return (algo, m.output.lowercased()) }
    }
    return nil
}

/// Empreinte hex d'un fichier ; `progress` reçoit les octets lus. Hors du fil principal.
func digest(_ path: String, algo: String = "SHA-256", progress: (Int64) -> Void = { _ in }) throws -> String {
    switch algo {
    case "MD5": return try hashFile(Insecure.MD5(), path, progress)
    case "SHA-1": return try hashFile(Insecure.SHA1(), path, progress)
    case "SHA-512": return try hashFile(SHA512(), path, progress)
    default: return try hashFile(SHA256(), path, progress)
    }
}

private func hashFile<H: HashFunction>(_ hasher: H, _ path: String, _ progress: (Int64) -> Void) throws -> String {
    var h = hasher, read: Int64 = 0
    let f = try FileHandle(forReadingFrom: URL(fileURLWithPath: path))
    defer { try? f.close() }
    while let c = try f.read(upToCount: 4 << 20), !c.isEmpty {
        h.update(data: c); read += Int64(c.count); progress(read)
    }
    return h.finalize().map { String(format: "%02x", $0) }.joined()
}

// MARK: - extraction

/// Extraction automatique (.zip, .7z, .rar) avec /usr/bin/bsdtar (libarchive, RAR5 compris) dans un dossier du même nom
/// à côté de l'archive. bsdtar refuse seul les chemins « .. » et absolus ; espace libre vérifié avant (tailles annoncées).
enum Extract {
    private static let margin: Int64 = 64 << 20      // on laisse toujours 64 Mo libres

    static func isArchive(_ name: String) -> Bool { ["zip", "7z", "rar"].contains((name as NSString).pathExtension.lowercased()) }

    /// Archive en plusieurs parties (.part2.rar, .z01, .r00 à côté…) : ignorée.
    static func multipart(_ path: String) -> Bool {
        let n = (path as NSString).lastPathComponent.lowercased(), base = (path as NSString).deletingPathExtension
        return n.contains(#/\.part\d+\.rar$/#) || ["z01", "r00", "Z01", "R00"].contains { FileManager.default.fileExists(atPath: base + "." + $0) }
    }

    /// Extrait `path` ; renvoie le dossier créé (effacé en cas d'échec). Erreur = message localisé.
    static func run(_ path: String) async throws -> String {
        let out = unique((path as NSString).deletingPathExtension)
        let list = try await Shell.run("/usr/bin/bsdtar", ["-tvf", path])
        if list.code != 0 { throw error(list.err) }
        // ls -l : droits, liens, propriétaire, groupe, taille…
        let declared = list.out.split(separator: "\n").reduce(Int64(0)) { s, l in
            let f = l.split(separator: " ", omittingEmptySubsequences: true)
            return s + (f.count > 4 ? Int64(f[4]) ?? 0 : 0)
        }
        let free = (try? URL(fileURLWithPath: (path as NSString).deletingLastPathComponent)
            .resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage) ?? .max
        if declared > free - margin {
            throw CloudError(String(localized: "Espace libre insuffisant pour extraire (\(fmtBytes(declared)))"))
        }
        try FileManager.default.createDirectory(atPath: out, withIntermediateDirectories: true)
        // ponytail: pas de compteur pendant l'écriture (une archive peut mentir) : bsdtar échoue sur disque plein, on efface
        let r = try await Shell.run("/usr/bin/bsdtar", ["-xf", path, "-C", out])
        if r.code != 0 { try? FileManager.default.removeItem(atPath: out); throw error(r.err) }
        return out
    }

    private static func error(_ err: String) -> CloudError {
        let e = err.lowercased()
        if e.contains("passphrase") || e.contains("encrypt") || e.contains("password") {
            return CloudError(String(localized: "Archive protégée par mot de passe"))
        }
        if e.contains("'..'") || e.contains("absolute") {
            return CloudError(String(localized: "Chemin dangereux refusé dans l'archive"))
        }
        if e.contains("no space") { return CloudError(String(localized: "Plus de place sur le disque")) }
        let last = err.split(separator: "\n").last.map(String.init) ?? ""
        return CloudError(last.replacingOccurrences(of: "bsdtar: ", with: ""))
    }

    private static func unique(_ d: String) -> String {
        guard FileManager.default.fileExists(atPath: d) else { return d }
        var i = 1
        while FileManager.default.fileExists(atPath: "\(d) (\(i))") { i += 1 }
        return "\(d) (\(i))"
    }
}

// MARK: - vérification (--selftest)

enum RulesCheck {
    static func selfTest() -> Bool {
        func m(_ h: Int, _ min: Int = 0) -> Int { h * 60 + min }
        var fails: [String] = []
        func check(_ ok: Bool, _ what: String) { if !ok { fails.append(what) } }

        // plages
        let night = Slot(start: m(23), end: m(7), limitKBs: 0)
        check(night.contains(m(23)) && night.contains(m(0)) && night.contains(m(6, 59)) && !night.contains(m(7)) && !night.contains(m(12)), "plage de nuit")
        let day = Slot(start: m(1), end: m(7), limitKBs: 0)
        check(day.contains(m(1)) && !day.contains(m(7)) && !day.contains(m(0, 59)), "plage de jour")
        check(Slot(start: m(5), end: m(5), limitKBs: 1).contains(m(17)), "plage toute la journée")
        var s = AppSettings(); s.speedLimitKBs = 5120; s.slots = [day]
        check(s.limitAt(m(3)) == nil && s.limitAt(m(12)) == 5120 && s.mayStart(m(12)), "limite par plage")
        s.offPeakOnly = true
        check(!s.mayStart(m(12)) && s.mayStart(m(2)), "heures creuses")
        let back = (try? JSONDecoder().decode(AppSettings.self, from: JSONEncoder().encode(s)))
        check(back?.slots == s.slots && back?.offPeakOnly == true && back?.hashOnDone == true, "réglages persistés")
        check((try? JSONSerialization.jsonObject(with: JSONEncoder().encode(day))) as? [String: Int] == ["s": 60, "e": 420, "l": 0], "JSON des plages (Android)")

        // ajout en masse
        let l = expandLinks("https://x/img[001-200].jpg") ?? []
        check(l.count == 200 && l.first == "https://x/img001.jpg" && l.last == "https://x/img200.jpg", "motif [001-200]")
        check(expandLinks("https://x/[1-3].jpg") == ["https://x/1.jpg", "https://x/2.jpg", "https://x/3.jpg"], "motif [1-3]")
        check(expandLinks("https://x/[a-b]/[09-10]") == ["https://x/a/09", "https://x/a/10", "https://x/b/09", "https://x/b/10"], "motifs imbriqués")
        check(expandLinks(" https://a/1 \n\nfoo\nhttps://a/1\nhttp://[::1]:8080/f") == ["https://a/1", "http://[::1]:8080/f"], "doublons, IPv6")
        check(expandLinks("https://x/[1-10001]") == nil && expandLinks("https://x/[1-200]/[1-100]") == nil, "trop de liens")
        check(expandLinks("https://x/[1-100]/[1-100]")?.count == 10_000, "10 000 liens")

        // règles par site
        let c411 = SiteRule(domain: "c411.org", filter: "torrent", dest: "dav", folder: "X", auto: true)
        check(c411.matches(url: "https://c411.org/t/1.torrent", name: "1.torrent", referrer: nil), "règle : domaine")
        check(c411.matches(url: "https://www.c411.org/get?id=3", name: "film.torrent", referrer: nil), "règle : sous-domaine")
        check(!c411.matches(url: "https://evilc411.org/a.torrent", name: "a.torrent", referrer: nil), "règle : faux domaine")
        check(!c411.matches(url: "https://c411.org.evil.com/a.torrent", name: "a.torrent", referrer: nil), "règle : suffixe piégé")
        check(c411.matches(url: "https://cdn.other.net/dl/42.torrent", name: "42.torrent", referrer: "https://c411.org/torrents/42"), "règle : page d'origine")
        check(c411.matches(url: "magnet:?xt=urn:btih:abc&dn=x", name: "x", referrer: "https://tracker.c411.org/"), "règle : magnet")
        check(!c411.matches(url: "https://c411.org/a.zip", name: "a.zip", referrer: nil), "règle : filtre torrent")
        let video = SiteRule(domain: "https://www.example.com/page", filter: "VIDEO")
        check(video.matches(url: "https://media.example.com/v.mkv", name: "v.mkv", referrer: nil)
              && !video.matches(url: "https://example.com/v.pdf", name: "v.pdf", referrer: nil), "règle : catégorie")
        let all = SiteRule(domain: "c411.org", dir: "/tmp/Other")
        check(ruleFor([c411, all], url: "https://c411.org/a.torrent", name: "a.torrent", referrer: nil) == c411
              && ruleFor([c411, all], url: "https://c411.org/a.zip", name: "a.zip", referrer: nil) == all
              && ruleFor([c411, all], url: "https://other.org/a.zip", name: "a.zip", referrer: nil) == nil, "première règle")
        var withRules = AppSettings(); withRules.siteRules = [c411, all]
        check((try? JSONDecoder().decode(AppSettings.self, from: JSONEncoder().encode(withRules)))?.siteRules == [c411, all], "règles persistées")
        check(cleanDomain(" *.C411.org. ") == "c411.org" && cleanDomain("https://www.c411.org/x") == "c411.org", "domaine nettoyé")

        // sommes
        let f = FileManager.default.temporaryDirectory.appendingPathComponent("rafale-sum-\(UUID().uuidString).txt")
        try? Data("abc".utf8).write(to: f)
        defer { try? FileManager.default.removeItem(at: f) }
        check((try? digest(f.path)) == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", "SHA-256")
        check((try? digest(f.path, algo: "MD5")) == "900150983cd24fb0d6963f7d28e17f72", "MD5")
        check((try? digest(f.path, algo: "SHA-1")) == "a9993e364706816aba3e25717850c26c9cd0d89d", "SHA-1")
        let p = parseSum("BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD  file.iso")
        check(p?.algo == "SHA-256" && p?.hex == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", "somme collée")
        check(parseSum("MD5 (f) = 900150983cd24fb0d6963f7d28e17f72")?.algo == "MD5"
              && parseSum("SHA256 (f) = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")?.algo == "SHA-256"
              && parseSum("a9993e364706816aba3e25717850c26c9cd0d89d")?.algo == "SHA-1"
              && parseSum(String(repeating: "a", count: 128))?.algo == "SHA-512" && parseSum("pas une somme 1234") == nil, "algorithme deviné")

        // extraction : zip créé par ditto, extrait à côté (dossier du même nom, « (1) » s'il existe déjà)
        let x = FileManager.default.temporaryDirectory.appendingPathComponent("rafale-x-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: x) }
        try? FileManager.default.createDirectory(at: x.appendingPathComponent("src"), withIntermediateDirectories: true)
        try? FileManager.default.createDirectory(at: x.appendingPathComponent("a"), withIntermediateDirectories: true)
        try? Data("hi".utf8).write(to: x.appendingPathComponent("src/f.txt"))
        let zip = x.appendingPathComponent("a.zip").path
        final class Box: @unchecked Sendable { var out: String? }
        let box = Box(), done = DispatchSemaphore(value: 0)
        Task.detached {
            _ = try? await Shell.run("/usr/bin/ditto", ["-c", "-k", x.appendingPathComponent("src").path, zip])
            box.out = try? await Extract.run(zip)
            done.signal()
        }
        done.wait()
        check(box.out == x.appendingPathComponent("a (1)").path
              && (try? String(contentsOfFile: x.appendingPathComponent("a (1)/f.txt").path, encoding: .utf8)) == "hi", "extraction")
        check(Extract.isArchive("A.ZIP") && Extract.isArchive("x.7z") && !Extract.isArchive("x.tar")
              && Extract.multipart("/tmp/film.part2.rar"), "archives reconnues")

        // kDrive : id du fichier (/upload : data.id, /finish : data.file.id) et lien direct
        check(KDriveBackend.fileId(["id": 7]) == "7" && KDriveBackend.fileId(["file": ["id": 42]]) == "42"
              && KDriveBackend.fileId(["file": [:]]) == nil && KDriveBackend.fileId(nil) == nil, "kDrive : id du fichier")
        var kd = CloudStorage(kind: .kdrive); kd.driveId = "42"
        let kb = KDriveBackend(s: kd, token: "")
        check((try? kb.link(key: "a/x.txt", fileId: "9"))?.absoluteString == "https://ksuite.infomaniak.com/kdrive/app/drive/42/redirect/9"
              && (try? kb.link(key: "a/x.txt", fileId: nil))?.absoluteString == "https://ksuite.infomaniak.com/kdrive/app/drive/42", "kDrive : lien direct")

        print("Planificateur / ajout en masse / règles / sommes / kDrive : \(fails.isEmpty ? "OK" : "ÉCHEC \(fails)")")
        return fails.isEmpty
    }
}
