// Hôte native messaging : le navigateur lance ce binaire, envoie un message JSON
// (4 octets de longueur + JSON), on le relaie à l'app via rafale://add?d=…
import Foundation

func readMessage() -> Data? {
    let len = FileHandle.standardInput.readData(ofLength: 4)
    guard len.count == 4 else { return nil }
    let n = len.withUnsafeBytes { $0.loadUnaligned(as: UInt32.self) }
    guard n > 0, n < 4_000_000 else { return nil }
    return FileHandle.standardInput.readData(ofLength: Int(n))
}

func send(_ obj: [String: Any]) {
    let d = (try? JSONSerialization.data(withJSONObject: obj)) ?? Data("{}".utf8)
    var n = UInt32(d.count)
    FileHandle.standardOutput.write(Data(bytes: &n, count: 4))
    FileHandle.standardOutput.write(d)
}

guard let msg = readMessage(),
      let obj = try? JSONSerialization.jsonObject(with: msg) as? [String: Any]
else { exit(1) }

if obj["action"] as? String == "ping" { send(["ok": true]); exit(0) }

/// Lance `open` et répond au navigateur selon son code de sortie.
func openWithRafale(_ args: [String]) -> Never {
    let p = Process()
    p.executableURL = URL(fileURLWithPath: "/usr/bin/open")
    p.arguments = ["-g", "-b", "com.LiamJ74.rafale"] + args
    do {
        try p.run()
        p.waitUntilExit()
        send(["ok": p.terminationStatus == 0])
    } catch {
        send(["ok": false, "error": "\(error)"])
    }
    exit(0)
}

// .torrent transmis par son contenu (page qui l'enregistre via showSaveFilePicker) :
// écrit dans les caches puis ouvert avec Rafale, qui sait déjà ouvrir les fichiers .torrent.
if let b64 = obj["torrentBase64"] as? String, let data = Data(base64Encoded: b64) {
    let dir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("Rafale/incoming", isDirectory: true)
    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    var name = ((obj["filename"] as? String) ?? "fichier.torrent").replacingOccurrences(of: "/", with: "_")
    if !name.lowercased().hasSuffix(".torrent") { name += ".torrent" }
    let file = dir.appendingPathComponent(name)
    guard (try? data.write(to: file)) != nil else { send(["ok": false, "error": "écriture impossible"]); exit(0) }
    openWithRafale([file.path])
}

let b64 = msg.base64EncodedString()
    .replacingOccurrences(of: "+", with: "-")
    .replacingOccurrences(of: "/", with: "_")
    .replacingOccurrences(of: "=", with: "")

openWithRafale(["rafale://add?d=\(b64)"])
