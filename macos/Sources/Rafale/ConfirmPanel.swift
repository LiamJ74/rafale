import AppKit
import SwiftUI

/// Petite fenêtre flottante « Lien capturé » quand l'extension envoie un fichier.
@MainActor
enum ConfirmPanel {
    private static var open: [NSPanel] = []

    static func show(_ request: AddRequest) {
        // règle par site : destination pré-remplie ; « sans demander » = départ direct comme sans confirmation
        let (req, auto) = Store.shared.withRule(request)
        if !Store.shared.settings.askBeforeDownload || auto { StartedToast.show(req); return }
        let panel = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 500, height: 228),
                            styleMask: [.titled, .closable, .fullSizeContentView],
                            backing: .buffered, defer: false)
        panel.titleVisibility = .hidden
        panel.titlebarAppearsTransparent = true
        panel.isMovableByWindowBackground = true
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
    @State private var folder = ""        // dossier distant (pré-rempli avec celui du stockage)
    @State private var browsing = false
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
                    Circle().fill(Theme.info).frame(width: 7, height: 7)
                    Text("Lien capturé").font(.system(size: 12, weight: .semibold)).foregroundStyle(Theme.info)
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
                                Image(systemName: s.kind.icon).font(.system(size: 11)).foregroundStyle(Theme.info)
                                Text("\(s.displayName) ·").font(.system(size: 12)).lineLimit(1).fixedSize()
                                TextField("Dossier dans le stockage", text: $folder).textFieldStyle(.plain)
                                    .font(.system(size: 12)).help("Dossier dans le stockage")
                            }
                        }
                        Button { browsing = true } label: { Image(systemName: "folder.badge.gearshape") }
                            .buttonStyle(SecondaryButtonStyle()).help("Parcourir")
                            .popover(isPresented: $browsing) {
                                FolderBrowser(storage: s, start: folder) { folder = $0; browsing = false }
                            }
                    } else {
                        FieldBox {
                            HStack(spacing: 8) {
                                Image(systemName: "folder.fill").font(.system(size: 11)).foregroundStyle(Theme.accent)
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
        .onExitCommand { close() }
        .onChange(of: dest) { folder = folderFor(dest) }
        .onAppear {
            dir = req.dir ?? store.settings.defaultDir
            dest = req.storage ?? (cloud.directTargets.contains { $0.id.uuidString == store.settings.defaultStorage } ? store.settings.defaultStorage : "")
            folder = folderFor(dest)
            name = req.filename.flatMap { $0.isEmpty ? nil : $0 }
                ?? URL(string: req.url)?.lastPathComponent.removingPercentEncoding ?? ""
        }
    }

    /// Dossier distant : celui de la règle pour sa destination, sinon celui du stockage.
    private func folderFor(_ dest: String) -> String {
        if dest == req.storage, let f = req.remoteFolder { return f }
        return cloud.storage(UUID(uuidString: dest) ?? UUID())?.folder ?? ""
    }

    private func start(paused: Bool) {
        var r = req
        r.filename = name.isEmpty ? nil : name
        r.dir = dir
        r.storage = dest
        if !dest.isEmpty { r.remoteFolder = folder }   // ignoré s'il ne change rien (Cloud.directDir)
        r.ask = nil
        r.paused = paused
        Task { await store.add(r) }
        close()
    }
}

/// Mode sans confirmation : le téléchargement part tout de suite, un avis discret permet de l'annuler.
@MainActor
enum StartedToast {
    private static var open: [NSPanel] = []

    static func show(_ req: AddRequest) {
        var r = req
        r.ask = nil
        Task { await Store.shared.add(r) }
        let name = r.filename.flatMap { $0.isEmpty ? nil : $0 }
            ?? URL(string: r.url)?.lastPathComponent.removingPercentEncoding ?? r.url
        let panel = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 360, height: 92),
                            styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: false)
        panel.level = .floating
        panel.isReleasedWhenClosed = false
        panel.backgroundColor = .clear
        panel.hasShadow = true
        let close = { [weak panel] in
            guard let panel else { return }
            panel.orderOut(nil)
            open.removeAll { $0 === panel }
        }
        panel.contentView = NSHostingView(rootView: StartedView(name: name, url: r.url, close: close).environmentObject(Store.shared))
        if let screen = NSScreen.main?.visibleFrame {
            let y = screen.maxY - 16 - CGFloat(open.count) * 104
            panel.setFrameTopLeftPoint(NSPoint(x: screen.maxX - 360 - 16, y: y))
        }
        open.append(panel)
        panel.orderFrontRegardless()      // sans voler le focus au navigateur
        DispatchQueue.main.asyncAfter(deadline: .now() + 6) { close() }
    }
}

struct StartedView: View {
    @EnvironmentObject var store: Store
    let name: String, url: String, close: () -> Void

    var body: some View {
        HStack(spacing: 12) {
            IconTile(category: Category.of(name), size: 40)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Circle().fill(Theme.success).frame(width: 7, height: 7)
                    Text("Téléchargement lancé").font(.system(size: 11, weight: .semibold)).foregroundStyle(Theme.success)
                }
                Text(name).font(.system(size: 13, weight: .bold)).lineLimit(1).truncationMode(.middle)
            }
            Spacer(minLength: 6)
            Button("Annuler") {
                Task {
                    // le job le plus récent pour ce lien (ou ce nom, pour un .torrent ouvert depuis un fichier)
                    if let j = store.jobs.last(where: { $0.url == url || $0.name == name }) { await store.remove(j, deleteFile: true) }
                }
                close()
            }
            .buttonStyle(SecondaryButtonStyle())
        }
        .padding(14)
        .frame(width: 360)
        .background(Backdrop())
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Theme.stroke))
        .foregroundStyle(Theme.text)
    }
}
