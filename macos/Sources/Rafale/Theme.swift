import SwiftUI

enum Theme {
    static let bg = Color(red: 0.043, green: 0.043, blue: 0.067)
    static let sidebar = Color(red: 0.063, green: 0.059, blue: 0.098)
    static let surface = Color.white.opacity(0.035)
    static let surfaceHover = Color.white.opacity(0.065)
    static let selected = Color(red: 0.49, green: 0.42, blue: 1.0).opacity(0.16)
    static let stroke = Color.white.opacity(0.08)
    static let text = Color.white.opacity(0.93)
    static let muted = Color.white.opacity(0.62)      // ≈ 7:1 sur le fond
    static let faint = Color.white.opacity(0.45)      // libellés secondaires courts
    static let violet = Color(red: 0.55, green: 0.45, blue: 1.0)
    static let cyan = Color(red: 0.30, green: 0.80, blue: 0.98)
    static let amber = Color(red: 1.0, green: 0.76, blue: 0.29)
    static let red = Color(red: 1.0, green: 0.42, blue: 0.45)
    static let green = Color(red: 0.36, green: 0.86, blue: 0.58)
    static var flow: LinearGradient {
        LinearGradient(colors: [violet, cyan], startPoint: .leading, endPoint: .trailing)
    }
}

/// Fond sombre avec deux halos de couleur discrets.
struct Backdrop: View {
    var body: some View {
        ZStack {
            Theme.bg
            RadialGradient(colors: [Theme.violet.opacity(0.22), .clear], center: .topLeading,
                           startRadius: 0, endRadius: 520)
            RadialGradient(colors: [Theme.cyan.opacity(0.10), .clear], center: .trailing,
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
        case .video: return Color(red: 1.0, green: 0.45, blue: 0.50)
        case .music: return Theme.cyan
        case .document: return Theme.amber
        case .archive: return Theme.violet
        case .app: return Color(red: 0.45, green: 0.62, blue: 1.0)
        case .image: return Theme.green
        case .other: return Color.white.opacity(0.7)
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

/// Bouton principal (dégradé) et secondaire, cohérents partout.
struct PrimaryButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 13, weight: .semibold))
            .foregroundStyle(.white)
            .padding(.horizontal, 14).padding(.vertical, 8)
            .background(Theme.flow, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
            .shadow(color: Theme.violet.opacity(0.35), radius: 10, y: 3)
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
                Capsule().fill(Color.white.opacity(0.07))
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
                        .shadow(color: Theme.violet.opacity(0.45), radius: 6)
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
                .fill(LinearGradient(colors: [Theme.violet.opacity(0.35), .clear], startPoint: .top, endPoint: .bottom))
                Path { p in
                    guard let f = pts.first else { return }
                    p.move(to: f); pts.dropFirst().forEach { p.addLine(to: $0) }
                }
                .stroke(Theme.flow, style: StrokeStyle(lineWidth: 2, lineCap: .round, lineJoin: .round))
                if let last = pts.last {
                    Circle().fill(Theme.cyan).frame(width: 6, height: 6).position(last)
                }
            }
        }
    }
}
