import AppKit
import SwiftUI

/// Petite fenêtre flottante « Lien capturé » quand l'extension envoie un fichier.
@MainActor
enum ConfirmPanel {
    private static var open: [NSPanel] = []

    static func show(_ req: AddRequest) {
        let panel = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 500, height: 228),
                            styleMask: [.titled, .closable, .fullSizeContentView],
                            backing: .buffered, defer: false)
        panel.titleVisibility = .hidden
        panel.titlebarAppearsTransparent = true
        panel.isMovableByWindowBackground = true
        panel.appearance = NSAppearance(named: .darkAqua)
        panel.standardWindowButton(.miniaturizeButton)?.isHidden = true
        panel.standardWindowButton(.zoomButton)?.isHidden = true
        panel.level = .floating
        panel.isReleasedWhenClosed = false
        panel.hidesOnDeactivate = false
        let close = { [weak panel] in
            guard let panel else { return }
            panel.close()
            open.removeAll { $0 === panel }
        }
        panel.contentView = NSHostingView(rootView: ConfirmView(req: req, close: close)
            .environmentObject(Store.shared))
        panel.center()
        if let last = open.last { panel.setFrameTopLeftPoint(NSPoint(x: last.frame.minX + 24, y: last.frame.maxY - 24)) }
        open.append(panel)
        NSApp.activate(ignoringOtherApps: true)
        panel.makeKeyAndOrderFront(nil)
    }
}

struct ConfirmView: View {
    @EnvironmentObject var store: Store
    let req: AddRequest
    let close: () -> Void
    @State private var name = ""
    @State private var dir = ""
    @State private var dest = ""          // "" = dossier local, sinon id d'un stockage direct
    @ObservedObject private var cloud = Cloud.shared

    private var ext: String { (name as NSString).pathExtension.uppercased() }
    private var category: Category { req.kind == "hls" ? .video : Category.of(name) }
    private var meta: String {
        var p = [category.title]
        if let s = req.size, s > 0 { p.append(fmtBytes(s)) }
        if let h = URL(string: req.url)?.host { p.append(h) }
        return p.joined(separator: "  ·  ")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            VStack(alignment: .leading, spacing: 14) {
                HStack(spacing: 7) {
                    Circle().fill(Theme.cyan).frame(width: 7, height: 7)
                    Text("Lien capturé").font(.system(size: 12, weight: .semibold)).foregroundStyle(Theme.cyan)
                }
                .padding(.leading, 56)   // laisse la place au bouton fermer
                HStack(spacing: 14) {
                    IconTile(category: category, size: 54)
                    VStack(alignment: .leading, spacing: 5) {
                        HStack(spacing: 8) {
                            TextField("Nom du fichier", text: $name).textFieldStyle(.plain)
                                .font(.system(size: 16, weight: .bold))
                            if !ext.isEmpty {
                                Text(ext).font(.system(size: 10, weight: .bold)).foregroundStyle(category.color)
                                    .padding(.horizontal, 6).padding(.vertical, 2)
                                    .background(category.color.opacity(0.15), in: RoundedRectangle(cornerRadius: 5))
                            }
                        }
                        Text(meta).font(.system(size: 12)).foregroundStyle(Theme.muted).lineLimit(1)
                    }
                }
                HStack(spacing: 8) {
                    if !cloud.directTargets.isEmpty {
                        DestinationPicker(selection: $dest).frame(width: 150)
                    }
                    if let s = cloud.storage(UUID(uuidString: dest) ?? UUID()) {
                        FieldBox {
                            HStack(spacing: 8) {
                                Image(systemName: s.kind.icon).font(.system(size: 11)).foregroundStyle(Theme.cyan)
                                Text("→ \(s.displayName) · \(s.key(for: name))").font(.system(size: 12)).lineLimit(1).truncationMode(.middle)
                                Spacer(minLength: 0)
                            }
                        }
                    } else {
                        FieldBox {
                            HStack(spacing: 8) {
                                Image(systemName: "folder.fill").font(.system(size: 11)).foregroundStyle(Theme.violet)
                                Text(dir).font(.system(size: 12)).lineLimit(1).truncationMode(.middle)
                                Spacer(minLength: 0)
                            }
                        }
                        Button { if let d = chooseFolder(dir) { dir = d } } label: { Image(systemName: "folder.badge.plus") }
                            .buttonStyle(SecondaryButtonStyle()).help("Changer de dossier")
                    }
                }
            }
            .padding(.horizontal, 20).padding(.top, 12).padding(.bottom, 16)

            Rectangle().fill(Theme.stroke).frame(height: 1)

            HStack(spacing: 10) {
                Text("\(store.settings.connections) connexions").font(.system(size: 11)).foregroundStyle(Theme.faint)
                Spacer()
                Button("Plus tard") { start(paused: true) }.buttonStyle(SecondaryButtonStyle())
                Button { start(paused: false) } label: { Label("Télécharger", systemImage: "arrow.down") }
                    .buttonStyle(PrimaryButtonStyle()).keyboardShortcut(.defaultAction)
            }
            .padding(.horizontal, 20).padding(.vertical, 14)
        }
        .frame(width: 500)
        .background(Backdrop())
        .foregroundStyle(Theme.text)
        .preferredColorScheme(.dark)
        .onExitCommand { close() }
        .onAppear {
            dir = store.settings.defaultDir
            dest = cloud.directTargets.contains { $0.id.uuidString == store.settings.defaultStorage } ? store.settings.defaultStorage : ""
            name = req.filename.flatMap { $0.isEmpty ? nil : $0 }
                ?? URL(string: req.url)?.lastPathComponent.removingPercentEncoding ?? ""
        }
    }

    private func start(paused: Bool) {
        var r = req
        r.filename = name.isEmpty ? nil : name
        r.dir = dir
        r.storage = dest
        r.ask = nil
        r.paused = paused
        Task { await store.add(r) }
        close()
    }
}
