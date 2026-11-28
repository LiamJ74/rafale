// Génère Rafale.icns : carré arrondi macOS, dégradé violet → cyan, double chevron blanc.
// Usage : swift tools/make-icon.swift <dossier-sortie>
import AppKit

let out = URL(fileURLWithPath: CommandLine.arguments.dropFirst().first ?? ".")
let iconset = out.appendingPathComponent("Rafale.iconset")
try? FileManager.default.removeItem(at: iconset)
try FileManager.default.createDirectory(at: iconset, withIntermediateDirectories: true)

func render(_ px: Int) -> Data {
    let s = CGFloat(px)
    let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: px, pixelsHigh: px, bitsPerSample: 8,
                               samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
                               colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
    let ctx = NSGraphicsContext.current!.cgContext

    // grille d'icône macOS : 824/1024 de contenu, coins ~22,5 %
    let inset = s * 100 / 1024
    let rect = CGRect(x: inset, y: inset, width: s - 2 * inset, height: s - 2 * inset)
    let radius = rect.width * 0.225
    let path = CGPath(roundedRect: rect, cornerWidth: radius, cornerHeight: radius, transform: nil)

    // ombre portée
    ctx.saveGState()
    ctx.setShadow(offset: CGSize(width: 0, height: -s * 0.012), blur: s * 0.03,
                  color: NSColor.black.withAlphaComponent(0.35).cgColor)
    ctx.addPath(path); ctx.setFillColor(NSColor.black.cgColor); ctx.fillPath()
    ctx.restoreGState()

    // fond dégradé
    ctx.saveGState()
    ctx.addPath(path); ctx.clip()
    let cs = CGColorSpaceCreateDeviceRGB()
    let grad = CGGradient(colorsSpace: cs, colors: [
        NSColor(red: 0.42, green: 0.30, blue: 0.98, alpha: 1).cgColor,
        NSColor(red: 0.27, green: 0.72, blue: 0.98, alpha: 1).cgColor,
    ] as CFArray, locations: [0, 1])!
    ctx.drawLinearGradient(grad, start: CGPoint(x: rect.minX, y: rect.maxY),
                           end: CGPoint(x: rect.maxX, y: rect.minY), options: [])
    // reflet doux en haut
    let gloss = CGGradient(colorsSpace: cs, colors: [
        NSColor.white.withAlphaComponent(0.22).cgColor, NSColor.white.withAlphaComponent(0).cgColor,
    ] as CFArray, locations: [0, 1])!
    ctx.drawLinearGradient(gloss, start: CGPoint(x: 0, y: rect.maxY), end: CGPoint(x: 0, y: rect.midY), options: [])
    ctx.restoreGState()

    // double chevron (flèche de téléchargement « rafale »)
    let w = rect.width
    ctx.setStrokeColor(NSColor.white.cgColor)
    ctx.setLineWidth(w * 0.105)
    ctx.setLineCap(.round); ctx.setLineJoin(.round)
    for (i, dy) in [0.10, -0.12].enumerated() {
        let cy = rect.midY + w * CGFloat(dy)
        ctx.setAlpha(i == 0 ? 0.65 : 1)
        ctx.move(to: CGPoint(x: rect.midX - w * 0.22, y: cy + w * 0.11))
        ctx.addLine(to: CGPoint(x: rect.midX, y: cy - w * 0.11))
        ctx.addLine(to: CGPoint(x: rect.midX + w * 0.22, y: cy + w * 0.11))
        ctx.strokePath()
    }
    ctx.setAlpha(1)
    NSGraphicsContext.restoreGraphicsState()
    return rep.representation(using: .png, properties: [:])!
}

for base in [16, 32, 128, 256, 512] {
    try render(base).write(to: iconset.appendingPathComponent("icon_\(base)x\(base).png"))
    try render(base * 2).write(to: iconset.appendingPathComponent("icon_\(base)x\(base)@2x.png"))
}
print(iconset.path)
