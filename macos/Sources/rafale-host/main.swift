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

let b64 = msg.base64EncodedString()
    .replacingOccurrences(of: "+", with: "-")
    .replacingOccurrences(of: "/", with: "_")
    .replacingOccurrences(of: "=", with: "")

let p = Process()
p.executableURL = URL(fileURLWithPath: "/usr/bin/open")
p.arguments = ["-g", "-b", "com.LiamJ74.rafale", "rafale://add?d=\(b64)"]
do {
    try p.run()
    p.waitUntilExit()
    send(["ok": p.terminationStatus == 0])
} catch {
    send(["ok": false, "error": "\(error)"])
}
