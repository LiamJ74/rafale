// Génère Rafale.ico (même dessin que macos/tools/make-icon.swift : dégradé violet → cyan,
// double chevron blanc), avec la marge réduite des icônes Windows.
// Usage (sur le Mac) : swift tools/make-ico.swift src/Rafale.ico
import AppKit

let out = URL(fileURLWithPath: CommandLine.arguments.dropFirst().first ?? "Rafale.ico")

func render(_ px: Int) -> Data {
    let s = CGFloat(px)
    let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: px, pixelsHigh: px, bitsPerSample: 8,
                               samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
                               colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
    let ctx = NSGraphicsContext.current!.cgContext

    // Windows : presque plein cadre (les petites tailles restent lisibles)
    // 256 px : carré plein bord à bord. macOS (Finder via Parallels) pose les icônes Windows sur un carreau blanc
    // arrondi : sans transparence il n'y a plus de bord blanc ; Windows n'utilise cette taille qu'en « très grandes icônes »
    let full = px >= 256
    let inset = px <= 32 || full ? 0 : s * 0.04
    let rect = CGRect(x: inset, y: inset, width: s - 2 * inset, height: s - 2 * inset)
    let radius = full ? 0 : rect.width * 0.225
    let path = CGPath(roundedRect: rect, cornerWidth: radius, cornerHeight: radius, transform: nil)

    ctx.saveGState()
    ctx.addPath(path); ctx.clip()
    let cs = CGColorSpaceCreateDeviceRGB()
    let grad = CGGradient(colorsSpace: cs, colors: [
        NSColor(red: 0.42, green: 0.30, blue: 0.98, alpha: 1).cgColor,
        NSColor(red: 0.27, green: 0.72, blue: 0.98, alpha: 1).cgColor,
    ] as CFArray, locations: [0, 1])!
    ctx.drawLinearGradient(grad, start: CGPoint(x: rect.minX, y: rect.maxY),
                           end: CGPoint(x: rect.maxX, y: rect.minY), options: [])
    let gloss = CGGradient(colorsSpace: cs, colors: [
        NSColor.white.withAlphaComponent(0.22).cgColor, NSColor.white.withAlphaComponent(0).cgColor,
    ] as CFArray, locations: [0, 1])!
    ctx.drawLinearGradient(gloss, start: CGPoint(x: 0, y: rect.maxY), end: CGPoint(x: 0, y: rect.midY), options: [])
    ctx.restoreGState()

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
    NSGraphicsContext.restoreGraphicsState()
    return rep.representation(using: .png, properties: [:])!
}

// ICO avec entrées PNG (accepté depuis Windows Vista)
let sizes = [16, 20, 24, 32, 40, 48, 64, 128, 256]
let pngs = sizes.map(render)
var ico = Data()
func u16(_ v: Int) { var x = UInt16(v).littleEndian; ico.append(Data(bytes: &x, count: 2)) }
func u32(_ v: Int) { var x = UInt32(v).littleEndian; ico.append(Data(bytes: &x, count: 4)) }
u16(0); u16(1); u16(sizes.count)
var offset = 6 + 16 * sizes.count
for (s, p) in zip(sizes, pngs) {
    ico.append(UInt8(s == 256 ? 0 : s)); ico.append(UInt8(s == 256 ? 0 : s))
    ico.append(0); ico.append(0)
    u16(1); u16(32); u32(p.count); u32(offset)
    offset += p.count
}
pngs.forEach { ico.append($0) }
try ico.write(to: out)
try render(256).write(to: out.deletingPathExtension().appendingPathExtension("png"))
print(out.path)
