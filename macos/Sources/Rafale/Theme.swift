import AppKit
import Observation
import SwiftUI

/// Une palette de docs/themes.json (source unique, copiée dans Contents/Resources par make-app.sh).
struct Palette: Decodable, Identifiable {
    let id: String, names: [String: String], dark: Bool
    let bg, glow, surface, stroke, text, muted, faint, accentA, accentB, onAccent, success, warning, danger, info: Color
    let sidebar, surfaceHover: Color         // dérivés : mélanges bg/surface/text

    private enum K: String, CodingKey {
        case id, name, dark, bg, glow, surface, stroke, text, muted, faint, accentA, accentB, onAccent, success, warning, danger, info
    }
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: K.self)
        func rgb(_ k: K) throws -> [Double] {
            let v = UInt32(try c.decode(String.self, forKey: k).dropFirst(), radix: 16) ?? 0
            return [Double(v >> 16 & 255) / 255, Double(v >> 8 & 255) / 255, Double(v & 255) / 255]
        }
        func col(_ x: [Double]) -> Color { Color(.sRGB, red: x[0], green: x[1], blue: x[2]) }
        func mix(_ a: [Double], _ b: [Double], _ t: Double) -> Color { col(zip(a, b).map { $0 + ($1 - $0) * t }) }
        id = try c.decode(String.self, forKey: .id)
        names = try c.decode([String: String].self, forKey: .name)
        dark = try c.decode(Bool.self, forKey: .dark)
        bg = col(try rgb(.bg)); glow = col(try rgb(.glow)); surface = col(try rgb(.surface))
        stroke = col(try rgb(.stroke)); text = col(try rgb(.text)); muted = col(try rgb(.muted))
        faint = col(try rgb(.faint)); accentA = col(try rgb(.accentA)); accentB = col(try rgb(.accentB))
        onAccent = col(try rgb(.onAccent)); success = col(try rgb(.success)); warning = col(try rgb(.warning))
        danger = col(try rgb(.danger)); info = col(try rgb(.info))
        sidebar = mix(try rgb(.bg), try rgb(.surface), 0.5)
        surfaceHover = mix(try rgb(.surface), try rgb(.text), 0.05)
    }

    /// Nom dans la langue de l'app (fr/en/es/pt), anglais sinon.
    var name: String { names[Bundle.main.preferredLocalizations.first ?? "en"] ?? names["en"] ?? id }
    var flow: LinearGradient { LinearGradient(colors: [accentA, accentB], startPoint: .leading, endPoint: .trailing) }
}

/// Thème actif. @Observable : toute vue qui lit `Theme.x` se redessine quand il change.
@Observable
final class Themes {
    static let shared = Themes()
    static let all: [Palette] = {
        struct File: Decodable { let themes: [Palette] }
        guard let u = Bundle.main.url(forResource: "themes", withExtension: "json"),
              let d = try? Data(contentsOf: u), let f = try? JSONDecoder().decode(File.self, from: d), !f.themes.isEmpty
        else { fatalError("themes.json absent ou invalide dans Contents/Resources (voir make-app.sh)") }
        return f.themes
    }()

    /// "auto" (suit le système : sombre → nuit, clair → clair) ou l'id d'un thème.
    var choice = "auto" { didSet { if choice != oldValue { apply() } } }
    private(set) var systemDark = true { didSet { if systemDark != oldValue { MainActor.assumeIsolated { updateDockIcon() } } } }
    @ObservationIgnored private var kvo: NSKeyValueObservation?

    /// Icône du Dock aux couleurs du thème (le Dock reprend Rafale.icns une fois l'app quittée).
    @MainActor func updateDockIcon() {
        let r = ImageRenderer(content: AppIcon(p: palette).frame(width: 512, height: 512))
        r.scale = 2
        if let img = r.nsImage { NSApp?.applicationIconImage = img }
    }

    var palette: Palette {
        let id = choice == "auto" ? (systemDark ? "nuit" : "clair") : choice
        return Self.all.first { $0.id == id } ?? Self.all[0]
    }

    private init() { apply() }

    /// Apparence AppKit de toute l'app (fenêtres SwiftUI, réglages, panneau de capture, menus, alertes).
    private func apply() {
        guard let app = NSApp else { return }
        if choice == "auto" {
            app.appearance = nil
            systemDark = Self.isDark(app.effectiveAppearance)
        } else {
            app.appearance = NSAppearance(named: palette.dark ? .darkAqua : .aqua)
        }
        MainActor.assumeIsolated { updateDockIcon() }
        // en auto, NSApp.appearance = nil : effectiveAppearance suit le système et change en direct
        if kvo == nil {
            kvo = app.observe(\.effectiveAppearance) { [weak self] app, _ in
                let dark = Self.isDark(app.effectiveAppearance)
                DispatchQueue.main.async { if let self, self.choice == "auto" { self.systemDark = dark } }
            }
        }
    }
    private static func isDark(_ a: NSAppearance) -> Bool { a.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua }
}

/// Jetons du thème actif, plus quelques dérivés pour les fonds de champs, survols et halos.
enum Theme {
    static var p: Palette { Themes.shared.palette }
    static var bg: Color { p.bg }
    static var sidebar: Color { p.sidebar }
    static var surface: Color { p.surface }
    static var surfaceHover: Color { p.surfaceHover }
    static var stroke: Color { p.stroke }
    static var text: Color { p.text }
    static var muted: Color { p.muted }
    static var faint: Color { p.faint }
    static var accent: Color { p.accentA }
    static var accentB: Color { p.accentB }
    static var onAccent: Color { p.onAccent }
    static var success: Color { p.success }
    static var warning: Color { p.warning }
    static var danger: Color { p.danger }
    static var info: Color { p.info }
    static var flow: LinearGradient { p.flow }
    static var selected: Color { p.accentA.opacity(0.16) }
    /// Champ, compteur, barre d'état : creusé dans le fond (sombre) ou légèrement grisé (clair).
    static var field: Color { p.dark ? p.bg.opacity(0.6) : p.text.opacity(0.045) }
    /// Voile neutre (survol de bouton rond, rail de barre) : dérivé du texte, donc visible en clair comme en sombre.
    static func veil(_ o: Double) -> Color { p.text.opacity(o) }
    /// Halo coloré, atténué en clair (pas d'ombre lourde sur fond blanc).
    static func glow(_ o: Double) -> Color { p.accentA.opacity(p.dark ? o : o * 0.4) }
}

/// Fond avec deux halos discrets teintés par `glow`.
struct Backdrop: View {
    var body: some View {
        ZStack {
            Theme.bg
            RadialGradient(colors: [Theme.p.glow, Theme.p.glow.opacity(0)], center: .topLeading,
                           startRadius: 0, endRadius: 520)
            RadialGradient(colors: [Theme.p.glow.opacity(0.5), Theme.p.glow.opacity(0)], center: .trailing,
                           startRadius: 0, endRadius: 460)
        }
        .ignoresSafeArea()
    }
}

enum Category: String, CaseIterable, Identifiable {
    case video, music, document, archive, app, image, other
    var id: String { rawValue }

    var title: String {
        switch self {
        case .video: return String(localized: "Vidéos")
        case .music: return String(localized: "Musique")
        case .document: return String(localized: "Documents")
        case .archive: return String(localized: "Archives")
        case .app: return String(localized: "Programmes")
        case .image: return String(localized: "Images")
        case .other: return String(localized: "Autres")
        }
    }
    var icon: String {
        switch self {
        case .video: return "play.rectangle.fill"
        case .music: return "waveform"
        case .document: return "doc.text.fill"
        case .archive: return "shippingbox.fill"
        case .app: return "gamecontroller.fill"
        case .image: return "photo.fill"
        case .other: return "doc.fill"
        }
    }
    var color: Color {
        switch self {
        case .video: return Theme.danger
        case .music: return Theme.info
        case .document: return Theme.warning
        case .archive: return Theme.accent
        case .app: return Theme.accentB
        case .image: return Theme.success
        case .other: return Theme.muted
        }
    }
    private var exts: Set<String> {
        switch self {
        case .video: return ["mp4", "mkv", "mov", "avi", "webm", "m4v", "ts"]
        case .music: return ["mp3", "flac", "m4a", "wav", "aac", "ogg", "opus"]
        case .document: return ["pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub", "csv", "odt"]
        case .archive: return ["zip", "rar", "7z", "tar", "gz", "xz", "bz2", "tgz"]
        case .app: return ["dmg", "pkg", "exe", "msi", "apk", "deb", "iso", "xci", "nsp"]
        case .image: return ["jpg", "jpeg", "png", "gif", "webp", "heic", "svg"]
        case .other: return []
        }
    }
    static func of(_ name: String) -> Category {
        let e = (name as NSString).pathExtension.lowercased()
        return allCases.first { $0.exts.contains(e) } ?? .other
    }
}

/// Pastille d'icône colorée (catégorie de fichier).
struct IconTile: View {
    let category: Category
    var size: CGFloat = 36
    var body: some View {
        RoundedRectangle(cornerRadius: size * 0.28, style: .continuous)
            .fill(category.color.opacity(0.14))
            .overlay(RoundedRectangle(cornerRadius: size * 0.28, style: .continuous)
                .strokeBorder(category.color.opacity(0.28), lineWidth: 1))
            .overlay(Image(systemName: category.icon)
                .font(.system(size: size * 0.42, weight: .semibold))
                .foregroundStyle(category.color))
            .frame(width: size, height: size)
    }
}

/// Icône de l'app (double chevron sur le dégradé du thème), dessinée sur une grille de 512.
struct AppIcon: View {
    let p: Palette
    var body: some View {
        Canvas { ctx, size in
            let k = size.width / 512
            func chevron(_ y: CGFloat) -> Path {
                Path { $0.addLines([CGPoint(x: 160 * k, y: y * k), CGPoint(x: 256 * k, y: (y + 92) * k), CGPoint(x: 352 * k, y: y * k)]) }
            }
            let style = StrokeStyle(lineWidth: 46 * k, lineCap: .round, lineJoin: .round)
            ctx.stroke(chevron(164), with: .color(p.onAccent.opacity(0.55)), style: style)
            ctx.stroke(chevron(256), with: .color(p.onAccent), style: style)
        }
        .background(LinearGradient(colors: [p.accentA, p.accentB], startPoint: .topLeading, endPoint: .bottomTrailing),
                    in: RoundedRectangle(cornerRadius: 92, style: .continuous))
        .padding(50)   // marge de la grille d'icônes macOS
        .shadow(color: .black.opacity(0.25), radius: 10, y: 6)
    }
}

/// Bouton principal (dégradé) et secondaire, cohérents partout.
struct PrimaryButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 13, weight: .semibold))
            .foregroundStyle(Theme.onAccent)
            .padding(.horizontal, 14).padding(.vertical, 8)
            .background(Theme.flow, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
            .shadow(color: Theme.glow(0.35), radius: 10, y: 3)
            .opacity(configuration.isPressed ? 0.8 : 1)
    }
}

struct SecondaryButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 13, weight: .medium))
            .foregroundStyle(Theme.text)
            .padding(.horizontal, 14).padding(.vertical, 8)
            .background(configuration.isPressed ? Theme.surfaceHover : Theme.surface,
                        in: RoundedRectangle(cornerRadius: 9, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 9, style: .continuous).strokeBorder(Theme.stroke))
    }
}

/// Barre de progression fine avec dégradé et léger halo.
struct FlowBar: View {
    let value: Double            // 0…1
    var tint: AnyShapeStyle = AnyShapeStyle(Theme.flow)
    var indeterminate = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var phase = false

    var body: some View {
        GeometryReader { g in
            ZStack(alignment: .leading) {
                Capsule().fill(Theme.veil(0.07))
                if indeterminate {
                    Capsule().fill(tint)
                        .frame(width: g.size.width * 0.3)
                        .offset(x: phase ? g.size.width * 0.7 : 0)
                        .opacity(reduceMotion ? 0.6 : 1)
                        .onAppear {
                            guard !reduceMotion else { return }
                            withAnimation(.easeInOut(duration: 1.1).repeatForever(autoreverses: true)) { phase = true }
                        }
                } else {
                    Capsule().fill(tint)
                        .frame(width: max(6, g.size.width * min(1, max(0, value))))
                        .shadow(color: Theme.glow(0.45), radius: 6)
                        .animation(reduceMotion ? nil : .easeOut(duration: 0.25), value: value)
                }
            }
        }
        .frame(height: 6)
    }
}

/// Courbe de vitesse des 60 dernières secondes.
struct Sparkline: View {
    let samples: [Int64]
    var body: some View {
        GeometryReader { g in
            let maxV = max(Double(samples.max() ?? 0), 1)
            let pts = samples.enumerated().map { i, v in
                CGPoint(x: g.size.width * CGFloat(i) / CGFloat(max(samples.count - 1, 1)),
                        y: g.size.height * (1 - CGFloat(Double(v) / maxV)) * 0.9 + 2)
            }
            ZStack {
                Path { p in
                    guard let f = pts.first else { return }
                    p.move(to: CGPoint(x: f.x, y: g.size.height))
                    pts.forEach { p.addLine(to: $0) }
                    p.addLine(to: CGPoint(x: g.size.width, y: g.size.height))
                }
                .fill(LinearGradient(colors: [Theme.accent.opacity(0.35), .clear], startPoint: .top, endPoint: .bottom))
                Path { p in
                    guard let f = pts.first else { return }
                    p.move(to: f); pts.dropFirst().forEach { p.addLine(to: $0) }
                }
                .stroke(Theme.flow, style: StrokeStyle(lineWidth: 2, lineCap: .round, lineJoin: .round))
                if let last = pts.last {
                    Circle().fill(Theme.accentB).frame(width: 6, height: 6).position(last)
                }
            }
        }
    }
}
