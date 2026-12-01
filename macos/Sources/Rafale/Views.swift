import AppKit
import SwiftUI

// MARK: - helpers

func fmtBytes(_ b: Int64) -> String { ByteCountFormatter.string(fromByteCount: b, countStyle: .file) }
func fmtSpeed(_ b: Int64) -> String { b > 0 ? fmtBytes(b) + "/s" : String(localized: "0 o/s") }
func fmtETA(_ s: Int64) -> String {
    s >= 3600 ? "\(s / 3600) h \(s % 3600 / 60) min" : s >= 60 ? "\(s / 60) min \(s % 60) s" : "\(s) s"
}

func reveal(_ path: String) {
    if FileManager.default.fileExists(atPath: path) {
        NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: path)])
    } else {
        NSWorkspace.shared.open(URL(fileURLWithPath: (path as NSString).deletingLastPathComponent))
    }
}

func chooseFolder(_ start: String) -> String? {
    let p = NSOpenPanel()
    p.canChooseDirectories = true; p.canChooseFiles = false; p.canCreateDirectories = true
    p.directoryURL = URL(fileURLWithPath: start)
    return p.runModal() == .OK ? p.url?.path : nil
}

func chooseFile() -> String? {
    let p = NSOpenPanel()
    p.canChooseFiles = true; p.canChooseDirectories = false; p.showsHiddenFiles = true
    p.directoryURL = URL(fileURLWithPath: NSHomeDirectory() + "/.ssh")
    return p.runModal() == .OK ? p.url?.path : nil
}

/// Recherche insensible à la casse et aux accents.
func matches(_ query: String, _ fields: String...) -> Bool {
    let q = query.trimmingCharacters(in: .whitespaces)
    return q.isEmpty || fields.contains { $0.localizedStandardContains(q) }
}

func copy(_ s: String) {
    NSPasteboard.general.clearContents()
    NSPasteboard.general.setString(s, forType: .string)
}

// MARK: - navigation

enum StatusFilter: String, CaseIterable, Hashable {
    case all = "Tout", downloading = "En cours", completed = "Terminés", paused = "En pause", failed = "Échecs"
    var title: String { NSLocalizedString(rawValue, comment: "filtre d'état") }
    var icon: String {
        switch self {
        case .all: return "square.stack.3d.up.fill"
        case .downloading: return "arrow.down"
        case .completed: return "checkmark"
        case .paused: return "pause.fill"
        case .failed: return "exclamationmark.triangle.fill"
        }
    }
    var color: Color {
        switch self {
        case .all: return Theme.accent
        case .downloading: return Theme.info
        case .completed: return Theme.success
        case .paused: return Theme.warning
        case .failed: return Theme.danger
        }
    }
}

enum Nav: Hashable {
    case status(StatusFilter), category(Category), cloud, stats
    var title: String {
        switch self {
        case .status(let s): return s.title
        case .category(let c): return c.title
        case .cloud: return String(localized: "Cloud")
        case .stats: return String(localized: "Statistiques")
        }
    }
}

/// Une ligne affichée : téléchargement en cours ou terminé.
enum Entry: Identifiable {
    case job(Job), done(Finished)
    var id: String {
        switch self {
        case .job(let j): return j.id
        case .done(let f): return f.id.uuidString
        }
    }
    var name: String {
        switch self {
        case .job(let j): return j.name
        case .done(let f): return f.name
        }
    }
    var url: String {
        switch self {
        case .job(let j): return j.url
        case .done(let f): return f.url
        }
    }
    var category: Category { Category.of(name) }
}

extension Store {
    func entries(_ nav: Nav) -> [Entry] {
        let live = jobs.map(Entry.job), done = history.map(Entry.done)
        switch nav {
        case .status(.all): return live + done
        case .status(.downloading): return jobs.filter { ["active", "waiting"].contains($0.status) }.map(Entry.job)
        case .status(.paused): return jobs.filter { $0.status == "paused" }.map(Entry.job)
        case .status(.failed): return jobs.filter { $0.status == "error" }.map(Entry.job)
        case .status(.completed): return done
        case .category(let c): return (live + done).filter { $0.category == c }
        case .cloud, .stats: return []
        }
    }
    var activeCount: Int { jobs.filter { $0.status == "active" }.count }
    var selectedItems: [Finished] { history.filter { selectedDone.contains($0.id) } }
    var waitingCount: Int { jobs.filter { $0.status == "waiting" }.count }
}

// MARK: - fenêtre principale

struct ContentView: View {
    @EnvironmentObject var store: Store
    @EnvironmentObject var cloud: Cloud
    // RAFALE_SCREEN=stats|settings : écran de départ pour les captures (avec RAFALE_SUPPORT_DIR)
    private static let screen = ProcessInfo.processInfo.environment["RAFALE_SCREEN"]
    @State private var nav: Nav = ContentView.screen == "stats" ? .stats : .status(.all)
    @Environment(\.openSettings) private var openSettings
    @State private var sendSelection = false
    @State private var query = ""
    @FocusState private var searchFocused: Bool
    @State private var confirmRemoveAll = false

    private var items: [Entry] { store.entries(nav).filter { matches(query, $0.name, $0.url) } }

    var body: some View {
        HStack(spacing: 0) {
            Sidebar(nav: $nav)
                .frame(width: 236)
                .background(Theme.sidebar.opacity(0.92))
                .overlay(alignment: .trailing) { Rectangle().fill(Theme.stroke).frame(width: 1) }
            VStack(spacing: 0) {
                header
                if let f = store.fatal { FatalBanner(message: f).padding(.horizontal, 24).padding(.bottom, 12) }
                ClipboardBanner()
                content
                StatusBar()
            }
        }
        .background(Backdrop())
        .foregroundStyle(Theme.text)
        .sheet(isPresented: $store.showAdd) { AddView().environmentObject(store) }
        .sheet(isPresented: $store.showExtensionHelp) { ExtensionHelp() }
        .sheet(isPresented: $sendSelection) { SendToSheet(items: store.selectedItems).environmentObject(cloud) }
        .frame(minWidth: 860, minHeight: 540)
        .onChange(of: nav) { store.selectedDone = [] }
        .onAppear { if Self.screen == "settings" { openSettings() }; if Self.screen == "extension" { store.showExtensionHelp = true } }
        .onChange(of: store.focusSearch) { if store.focusSearch { searchFocused = true; store.focusSearch = false } }
    }

    private var header: some View {
        HStack(spacing: 10) {
            Text(nav.title).font(.system(size: 24, weight: .bold))
            if nav != .stats {
                Text("\(nav == .cloud ? cloud.filtered(query).count : items.count)")
                    .font(.system(size: 12, weight: .semibold)).monospacedDigit()
                    .foregroundStyle(Theme.muted)
                    .padding(.horizontal, 8).padding(.vertical, 3)
                    .background(Theme.surface, in: Capsule())
                    .overlay(Capsule().strokeBorder(Theme.stroke))
            }
            Spacer()
            if nav != .stats { searchField }
            if !store.selectedDone.isEmpty {
                Text("\(store.selectedDone.count) sélectionnés").font(.system(size: 12)).foregroundStyle(Theme.muted)
                Button { sendSelection = true } label: { Label("Envoyer vers…", systemImage: "icloud.and.arrow.up") }
                    .buttonStyle(SecondaryButtonStyle())
                Button { store.selectedDone = [] } label: { Image(systemName: "xmark") }
                    .buttonStyle(SecondaryButtonStyle()).help("Désélectionner").keyboardShortcut(.cancelAction)
            }
            if nav == .status(.completed), !store.history.isEmpty {
                Button("Vider") { store.clearHistory() }.buttonStyle(SecondaryButtonStyle())
            }
            if !store.jobs.isEmpty {
                Button { confirmRemoveAll = true } label: { Image(systemName: "trash") }
                    .buttonStyle(SecondaryButtonStyle()).help("Tout supprimer")
                    .confirmationDialog("Tout supprimer ?", isPresented: $confirmRemoveAll) {
                        Button("Retirer tout de la liste") { Task { await store.removeAll(deleteFile: false) } }
                        Button("Supprimer aussi les fichiers", role: .destructive) { Task { await store.removeAll(deleteFile: true) } }
                        Button("Annuler", role: .cancel) {}
                    } message: {
                        Text("Les téléchargements en cours, en pause et en erreur sont arrêtés. Les fichiers partiels ne peuvent pas être récupérés s'ils sont supprimés.")
                    }
            }
            Button { Task { await store.pauseAll() } } label: { Image(systemName: "pause.fill") }
                .buttonStyle(SecondaryButtonStyle()).help("Tout suspendre")
            Button { Task { await store.resumeAll() } } label: { Image(systemName: "play.fill") }
                .buttonStyle(SecondaryButtonStyle()).help("Tout reprendre")
            Button { store.showAdd = true } label: { Label("Ajouter", systemImage: "plus") }
                .buttonStyle(PrimaryButtonStyle()).keyboardShortcut("n")
        }
        .padding(.horizontal, 24).padding(.top, 22).padding(.bottom, 16)
    }

    private var searchField: some View {
        HStack(spacing: 6) {
            Image(systemName: "magnifyingglass").font(.system(size: 11, weight: .semibold)).foregroundStyle(Theme.faint)
            TextField("Rechercher", text: $query).textFieldStyle(.plain).font(.system(size: 12))
                .focused($searchFocused)
                .onExitCommand { query = ""; searchFocused = false }
            if !query.isEmpty {
                Button { query = "" } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(Theme.faint) }
                    .buttonStyle(.plain).help("Effacer")
            }
        }
        .padding(.horizontal, 10).frame(width: 220, height: 32)
        .background(Theme.field, in: Capsule())
        .overlay(Capsule().strokeBorder(searchFocused ? Theme.accent.opacity(0.6) : Theme.stroke))
        .help("Rechercher (⌘F)")
    }

    @ViewBuilder private var content: some View {
        let items = self.items
        if nav == .cloud { CloudView(query: query) } else if nav == .stats { StatsView() } else if items.isEmpty && !query.isEmpty {
            NoResults(query: query)
        } else if items.isEmpty {
            if nav == .status(.all) { EmptyHero() } else {
                VStack(spacing: 8) {
                    Image(systemName: "tray").font(.system(size: 30)).foregroundStyle(Theme.faint)
                    Text("Rien ici pour l'instant").foregroundStyle(Theme.muted)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        } else {
            ScrollView {
                LazyVStack(spacing: 8) {
                    ForEach(items) { e in
                        switch e {
                        case .job(let j): JobRow(job: j)
                        case .done(let f): DoneRow(item: f)
                        }
                    }
                }
                .padding(.horizontal, 24).padding(.bottom, 20)
            }
        }
    }
}

// MARK: - barre latérale

struct Sidebar: View {
    @EnvironmentObject var store: Store
    @EnvironmentObject var cloud: Cloud
    @Binding var nav: Nav

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 9) {
                RoundedRectangle(cornerRadius: 7, style: .continuous).fill(Theme.flow)
                    .overlay(Image(systemName: "chevron.down.2").font(.system(size: 11, weight: .heavy)).foregroundStyle(Theme.onAccent))
                    .frame(width: 24, height: 24)
                Text("Rafale").font(.system(size: 15, weight: .bold))
            }
            .padding(.leading, 18).padding(.top, 44).padding(.bottom, 18)

            ScrollView {
                VStack(alignment: .leading, spacing: 2) {
                    sectionTitle("État")
                    ForEach(StatusFilter.allCases, id: \.self) { s in
                        NavRow(icon: s.icon, color: s.color, title: s.title,
                               count: store.entries(.status(s)).count, selected: nav == .status(s)) { nav = .status(s) }
                    }
                    sectionTitle("Catégories").padding(.top, 14)
                    ForEach(Category.allCases) { c in
                        NavRow(icon: c.icon, color: c.color, title: c.title,
                               count: store.entries(.category(c)).count, selected: nav == .category(c)) { nav = .category(c) }
                    }
                    sectionTitle("Suivi").padding(.top, 14)
                    NavRow(icon: "icloud.and.arrow.up.fill", color: Theme.info, title: String(localized: "Cloud"),
                           count: cloud.activeCount > 0 ? cloud.activeCount : cloud.uploads.count, selected: nav == .cloud) { nav = .cloud }
                    NavRow(icon: "chart.bar.xaxis", color: Theme.accent, title: String(localized: "Statistiques"),
                           count: nil, selected: nav == .stats) { nav = .stats }
                    Rectangle().fill(Theme.stroke).frame(height: 1).padding(.vertical, 12).padding(.horizontal, 8)
                    NavRow(icon: "puzzlepiece.extension.fill", color: Theme.muted, title: String(localized: "Extension navigateur"),
                           count: nil, selected: false) { store.showExtensionHelp = true }
                    SettingsLink {
                        NavRowLabel(icon: "gearshape.fill", color: Theme.muted, title: String(localized: "Réglages"), count: nil, selected: false)
                    }
                    .buttonStyle(.plain)
                }
                .padding(.horizontal, 10)
            }
            SpeedCard().padding(10)
        }
    }

    private func sectionTitle(_ t: LocalizedStringKey) -> some View {
        Text(t).font(.system(size: 11, weight: .semibold)).foregroundStyle(Theme.faint)
            .padding(.leading, 10).padding(.bottom, 4)
    }
}

struct NavRow: View {
    let icon: String, color: Color, title: String, count: Int?, selected: Bool
    let action: () -> Void
    var body: some View {
        Button(action: action) { NavRowLabel(icon: icon, color: color, title: title, count: count, selected: selected) }
            .buttonStyle(.plain)
    }
}

struct NavRowLabel: View {
    let icon: String, color: Color, title: String, count: Int?, selected: Bool
    @State private var hover = false
    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: icon).font(.system(size: 12, weight: .semibold)).foregroundStyle(color)
                .frame(width: 18)
            Text(title).font(.system(size: 13, weight: selected ? .semibold : .regular))
            Spacer()
            if let count, count > 0 {
                Text("\(count)").font(.system(size: 11, weight: .medium)).monospacedDigit().foregroundStyle(Theme.faint)
            }
        }
        .padding(.horizontal, 10).frame(height: 30)
        .background(RoundedRectangle(cornerRadius: 8, style: .continuous)
            .fill(selected ? Theme.selected : hover ? Theme.surface : .clear))
        .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous)
            .strokeBorder(selected ? Theme.accent.opacity(0.35) : .clear))
        .contentShape(Rectangle())
        .onHover { hover = $0 }
        .animation(.easeOut(duration: 0.15), value: hover)
    }
}

struct SpeedCard: View {
    @EnvironmentObject var store: Store
    var body: some View {
        let parts = splitSpeed(store.totalSpeed)
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Circle().fill(store.activeCount > 0 ? Theme.success : Theme.faint).frame(width: 7, height: 7)
                Text("Vitesse").font(.system(size: 12, weight: .medium)).foregroundStyle(Theme.muted)
                Spacer()
                Text("\(store.activeCount) actifs")
                    .font(.system(size: 11)).foregroundStyle(Theme.faint)
            }
            HStack(alignment: .firstTextBaseline, spacing: 4) {
                Text(parts.0).font(.system(size: 30, weight: .bold, design: .rounded)).monospacedDigit()
                    .contentTransition(.numericText())
                Text(parts.1).font(.system(size: 13, weight: .semibold)).foregroundStyle(Theme.muted)
            }
            .animation(.easeOut(duration: 0.2), value: store.totalSpeed)
            Sparkline(samples: store.speedSamples).frame(height: 34)
            if store.jobs.contains(where: store.isHeld) {
                Text("En attente des heures creuses").font(.system(size: 11)).foregroundStyle(Theme.warning)
            }
            SettingsLink {
                HStack(spacing: 6) {
                    Image(systemName: "gauge.with.dots.needle.33percent").font(.system(size: 11))
                    Text(store.settings.limitAt(minuteNow()).map { String(localized: "Limité à \(fmtBytes(Int64($0) * 1024))/s") }
                         ?? String(localized: "Sans limite"))
                        .font(.system(size: 11, weight: .medium))
                    Spacer()
                    Text("\(store.settings.connections) connexions").font(.system(size: 11)).foregroundStyle(Theme.faint)
                }
                .foregroundStyle(Theme.muted)
            }
            .buttonStyle(.plain)
        }
        .padding(14)
        .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Theme.surface))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous)
            .strokeBorder(LinearGradient(colors: [Theme.accent.opacity(0.5), Theme.accentB.opacity(0.25)],
                                         startPoint: .topLeading, endPoint: .bottomTrailing)))
    }

    private func splitSpeed(_ b: Int64) -> (String, String) {
        let s = fmtSpeed(b)
        guard let i = s.firstIndex(of: " ") else { return (s, "") }
        return (String(s[..<i]), String(s[s.index(after: i)...]))
    }
}

// MARK: - lignes

struct RowShell<Content: View>: View {
    var selected = false
    @ViewBuilder let content: Content
    @State private var hover = false
    var body: some View {
        content
            .padding(.horizontal, 14).padding(.vertical, 12)
            .background(RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(selected ? Theme.selected : hover ? Theme.surfaceHover : Theme.surface))
            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(selected ? Theme.accent.opacity(0.45) : Theme.stroke))
            .onHover { hover = $0 }
            .animation(.easeOut(duration: 0.15), value: hover)
    }
}

struct RoundIconButton: View {
    let icon: String, help: LocalizedStringKey
    var tint: Color = Theme.text
    let action: () async -> Void
    @State private var hover = false
    var body: some View {
        Button { Task { await action() } } label: {
            Image(systemName: icon).font(.system(size: 11, weight: .bold)).foregroundStyle(tint)
                .frame(width: 28, height: 28)
                .background(Circle().fill(hover ? Theme.veil(0.12) : Theme.veil(0.06)))
        }
        .buttonStyle(.plain).help(help).onHover { hover = $0 }
    }
}

struct JobRow: View {
    @EnvironmentObject var store: Store
    let job: Job
    @State private var showFiles = false
    @State private var confirmRemove = false

    var body: some View {
        RowShell {
            HStack(spacing: 14) {
                IconTile(category: job.isHLS ? .video : Category.of(job.name), size: 42)
                VStack(alignment: .leading, spacing: 7) {
                    HStack(alignment: .firstTextBaseline) {
                        Text(job.name).font(.system(size: 13, weight: .semibold)).lineLimit(1).truncationMode(.middle)
                        Spacer(minLength: 12)
                        trailingStat
                    }
                    FlowBar(value: job.progress, tint: tint, indeterminate: job.isHLS && job.status == "active")
                    Text(detail).font(.system(size: 11)).foregroundStyle(job.status == "error" ? Theme.danger : Theme.muted)
                        .monospacedDigit().lineLimit(1)
                }
                actions
            }
        }
        .contextMenu {
            Button("Copier le lien") { copy(job.url) }
            Button("Afficher dans le Finder") { reveal(job.path.isEmpty ? job.dir : job.path) }
            Divider()
            Button("Retirer de la liste") { Task { await store.remove(job, deleteFile: false) } }
            Button("Supprimer avec le fichier partiel", role: .destructive) { Task { await store.remove(job, deleteFile: true) } }
        }
    }

    @ViewBuilder private var trailingStat: some View {
        switch job.status {
        case "active":
            HStack(spacing: 10) {
                if !job.isHLS {
                    Text("\(Int(job.progress * 100)) %").font(.system(size: 12, weight: .medium)).foregroundStyle(Theme.muted)
                }
                Text(fmtSpeed(job.speed)).font(.system(size: 13, weight: .bold, design: .rounded)).foregroundStyle(Theme.info)
            }
            .monospacedDigit()
        case "paused": store.isHeld(job) ? badge("En attente", Theme.info) : badge("En pause", Theme.warning)
        case "waiting": badge("En attente", Theme.info)
        case "error": badge("Échec", Theme.danger)
        default: EmptyView()
        }
    }

    private func badge(_ t: LocalizedStringKey, _ c: Color) -> some View {
        Text(t).font(.system(size: 11, weight: .semibold)).foregroundStyle(c)
            .padding(.horizontal, 8).padding(.vertical, 2)
            .background(c.opacity(0.14), in: Capsule())
    }

    private var tint: AnyShapeStyle {
        switch job.status {
        case "error": return AnyShapeStyle(Theme.danger)
        case "paused": return AnyShapeStyle(Theme.warning)
        case "waiting": return AnyShapeStyle(Theme.faint)
        default: return AnyShapeStyle(Theme.flow)
        }
    }

    @ViewBuilder private var actions: some View {
        HStack(spacing: 6) {
            switch job.status {
            case "active", "waiting":
                if !job.isHLS { RoundIconButton(icon: "pause.fill", help: "Suspendre") { await store.pause(job) } }
            case "paused":
                RoundIconButton(icon: "play.fill", help: "Reprendre", tint: Theme.info) { await store.resume(job) }
            case "error":
                RoundIconButton(icon: "arrow.clockwise", help: "Réessayer", tint: Theme.info) { await store.retry(job) }
            default: EmptyView()
            }
            if job.isTorrent && !job.isMetadata && job.total > 0 {
                RoundIconButton(icon: "list.bullet", help: "Fichiers") { showFiles = true }
            }
            RoundIconButton(icon: "xmark", help: "Annuler") {
                store.askRemove($confirmRemove) { del in Task { await store.remove(job, deleteFile: del) } }
            }
        }
        .sheet(isPresented: $showFiles) { TorrentFilesSheet(job: job) }
        .modifier(RemoveConfirm(isPresented: $confirmRemove, partial: true) { del in
            Task { await store.remove(job, deleteFile: del) }
        })
    }

    private var detail: String {
        let size = job.total > 0 ? String(localized: "\(fmtBytes(job.done)) sur \(fmtBytes(job.total))") : fmtBytes(job.done)
        switch job.status {
        case "error": return job.error ?? String(localized: "Erreur inconnue")
        case "paused": return store.isHeld(job) ? String(localized: "En attente des heures creuses") : size
        case "waiting": return String(localized: "Démarre dès qu'une place se libère")
        default:
            if job.isHLS { return String(localized: "Flux vidéo · \(fmtBytes(job.done)) reçus") }
            if job.isTorrent {
                if job.total == 0 { return String(localized: "Recherche des pairs et des infos du torrent…") }
                if job.done >= job.total {     // téléchargé, partage en cours (réglages torrent)
                    return String(localized: "En partage") + "  ·  ↑ \(fmtSpeed(job.upload))  ·  " + String(localized: "\(job.connections) pairs")
                }
                var p = [size]
                if let e = job.eta { p.append(String(localized: "reste \(fmtETA(e))")) }
                p.append(String(localized: "\(job.connections) pairs") + " · " + String(localized: "\(job.seeders) sources"))
                if job.upload > 0 { p.append("↑ \(fmtSpeed(job.upload))") }
                return p.joined(separator: "  ·  ")
            }
            var p = [size]
            if let e = job.eta { p.append(String(localized: "reste \(fmtETA(e))")) }
            p.append(String(localized: "\(job.connections) connexions"))
            return p.joined(separator: "  ·  ")
        }
    }
}

/// Choix des fichiers d'un torrent.
struct TorrentFilesSheet: View {
    @EnvironmentObject var store: Store
    @Environment(\.dismiss) private var dismiss
    let job: Job
    @State private var files: [Store.TorrentFile] = []
    @State private var loaded = false

    private var picked: [Store.TorrentFile] { files.filter(\.selected) }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("Fichiers du torrent").font(.system(size: 17, weight: .bold))
            Text(job.name).font(.system(size: 12)).foregroundStyle(Theme.muted).lineLimit(1).truncationMode(.middle)
            HStack {
                Button("Tout") { for i in files.indices { files[i].selected = true } }
                Button("Aucun") { for i in files.indices { files[i].selected = false } }
                Spacer()
                Text("\(picked.count)/\(files.count) · \(fmtBytes(picked.reduce(0) { $0 + $1.length }))")
                    .font(.system(size: 12)).foregroundStyle(Theme.muted).monospacedDigit()
            }
            .buttonStyle(.plain).foregroundStyle(Theme.accent).font(.system(size: 12, weight: .semibold))
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 2) {
                    ForEach($files) { $f in
                        Toggle(isOn: $f.selected) {
                            HStack {
                                Text(f.path).font(.system(size: 12)).lineLimit(1).truncationMode(.middle)
                                Spacer(minLength: 10)
                                Text(fmtBytes(f.length)).font(.system(size: 11)).foregroundStyle(Theme.muted).monospacedDigit()
                            }
                        }
                        .toggleStyle(.checkbox).padding(.vertical, 4)
                    }
                }
            }
            .frame(minHeight: 160, maxHeight: 360)
            .overlay { if !loaded { ProgressView() } }
            HStack {
                Spacer()
                Button("Annuler") { dismiss() }.buttonStyle(SecondaryButtonStyle())
                Button("Appliquer") {
                    Task { await store.selectFiles(job, Set(picked.map(\.id))); dismiss() }
                }
                .buttonStyle(PrimaryButtonStyle()).disabled(picked.isEmpty)
            }
        }
        .padding(22).frame(width: 520)
        .background(Backdrop()).foregroundStyle(Theme.text)
        .task { files = await store.torrentFiles(job); loaded = true }
    }
}

struct DoneRow: View {
    @EnvironmentObject var store: Store
    @EnvironmentObject var cloud: Cloud
    let item: Finished
    @State private var sendItems: [Finished] = []
    @State private var showSend = false
    @State private var confirmRemove = false
    @State private var showSum = false

    private var selected: Bool { store.selectedDone.contains(item.id) }

    var body: some View {
        RowShell(selected: selected) {
            HStack(spacing: 14) {
                IconTile(category: Category.of(item.name), size: 42)
                VStack(alignment: .leading, spacing: 4) {
                    Text(item.name).font(.system(size: 13, weight: .semibold)).lineLimit(1).truncationMode(.middle)
                    HStack(spacing: 6) {
                        if let s = remote {
                            Image(systemName: s.kind.icon).font(.system(size: 10)).foregroundStyle(Theme.info)
                            Text("\(s.displayName)  ·  \(fmtBytes(item.size))  ·  \(item.date.formatted(date: .abbreviated, time: .shortened))")
                        } else {
                            Image(systemName: "checkmark.circle.fill").font(.system(size: 10)).foregroundStyle(Theme.success)
                            Text("\(fmtBytes(item.size))  ·  \(item.date.formatted(date: .abbreviated, time: .shortened))")
                        }
                    }
                    .font(.system(size: 11)).foregroundStyle(Theme.muted)
                    if let h = item.sha256 {
                        Text("SHA-256  \(h)").font(.system(size: 10, design: .monospaced)).foregroundStyle(Theme.faint)
                            .lineLimit(1).truncationMode(.middle).textSelection(.enabled)
                    }
                }
                Spacer()
                if let s = remote {
                    RoundIconButton(icon: s.kind.shareable ? "link" : "doc.on.doc",
                                    help: s.kind.shareable ? "Copier le lien" : "Copier le chemin distant", tint: Theme.info) { copyRemote() }
                } else {
                    RoundIconButton(icon: "arrow.up.forward", help: "Ouvrir") { open() }
                    RoundIconButton(icon: "folder.fill", help: "Afficher dans le Finder") { reveal(item.path) }
                }
            }
        }
        .onTapGesture(count: 2) { open() }
        // ⌘-clic : sélection multiple (pour « Envoyer vers… » groupé)
        .simultaneousGesture(TapGesture().modifiers(.command).onEnded {
            if selected { store.selectedDone.remove(item.id) } else { store.selectedDone.insert(item.id) }
        })
        .sheet(isPresented: $showSend) { SendToSheet(items: sendItems).environmentObject(cloud) }
        .sheet(isPresented: $showSum) { SumSheet(item: item).environmentObject(store) }
        .contextMenu {
            Button(selected && store.selectedDone.count > 1
                   ? String(localized: "Envoyer \(store.selectedDone.count) fichiers vers…") : String(localized: "Envoyer vers…")) {
                sendItems = selected ? store.selectedItems : [item]
                showSend = true
            }
            Divider()
            if remote == nil { Button("SHA-256 et vérification…") { showSum = true } }
            if let h = item.sha256 { Button("Copier le SHA-256") { copy(h) } }
            Button("Copier le lien") { copy(item.url) }
            Divider()
            Button("Retirer de l'historique") { removeItem() }
        }
        .modifier(RemoveConfirm(isPresented: $confirmRemove, partial: false) { store.forget(item, trash: $0) })
    }

    /// Rien à demander si le fichier local n'existe plus (envoyé, déplacé, téléchargement direct).
    private func removeItem() {
        if remote != nil || !FileManager.default.fileExists(atPath: item.path) { store.forget(item) }
        else { store.askRemove($confirmRemove) { store.forget(item, trash: $0) } }
    }

    /// Téléchargé directement dans un stockage : l'entrée pointe vers le fichier distant.
    private var remote: CloudStorage? { item.storageID.flatMap { cloud.storage($0) } }
    private func copyRemote() {
        guard let id = item.storageID, let k = item.remoteKey else { return }
        // kDrive : id du fichier gardé à la fin de l'envoi (mode morceaux : sur l'entrée ; sinon : sur l'envoi)
        let fileId = item.remoteFileId ?? cloud.uploads.first { $0.source == item.id && $0.storageID == id }?.fileId
        if let l = cloud.link(storage: id, key: k, fileId: fileId) { copy(l) }
    }
    private func open() {
        if remote != nil { copyRemote() } else { NSWorkspace.shared.open(URL(fileURLWithPath: item.path)) }
    }
}

// MARK: - état vide, bannière, barre d'état

struct EmptyHero: View {
    @EnvironmentObject var store: Store
    var body: some View {
        VStack(spacing: 18) {
            ZStack {
                Circle().fill(Theme.accent.opacity(0.18)).frame(width: 170, height: 170).blur(radius: 40)
                ForEach(0..<3) { i in
                    Circle().strokeBorder(Theme.accent.opacity(0.18 - Double(i) * 0.05), lineWidth: 1)
                        .frame(width: 130 + CGFloat(i) * 46, height: 130 + CGFloat(i) * 46)
                }
                RoundedRectangle(cornerRadius: 26, style: .continuous).fill(Theme.flow)
                    .frame(width: 92, height: 92)
                    .overlay(Image(systemName: "chevron.down.2").font(.system(size: 36, weight: .heavy)).foregroundStyle(Theme.onAccent))
                    .shadow(color: Theme.glow(0.5), radius: 24, y: 8)
            }
            .frame(height: 230)
            Text("Ajoute ton premier lien").font(.system(size: 22, weight: .bold))
            Text("Colle un lien avec ⌘N, ou installe l'extension pour que ton navigateur t'envoie ses téléchargements tout seul.")
                .font(.system(size: 13)).foregroundStyle(Theme.muted)
                .multilineTextAlignment(.center).frame(maxWidth: 380)
            HStack(spacing: 10) {
                Button { store.showExtensionHelp = true } label: { Label("Installer l'extension", systemImage: "puzzlepiece.extension.fill") }
                    .buttonStyle(PrimaryButtonStyle())
                Button { store.showAdd = true } label: { Label("Ajouter un lien", systemImage: "plus") }
                    .buttonStyle(SecondaryButtonStyle())
            }
            .padding(.top, 4)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .padding(.bottom, 30)
    }
}

extension Store {
    /// Applique le choix mémorisé, sinon ouvre la confirmation.
    func askRemove(_ show: Binding<Bool>, _ perform: (Bool) -> Void) {
        switch settings.removeChoice {
        case "keep": perform(false)
        case "delete": perform(true)
        default: show.wrappedValue = true
        }
    }
}

/// « Supprimer aussi le fichier ? » : retirer / supprimer / annuler, avec « Ne plus demander ».
struct RemoveConfirm: ViewModifier {
    @EnvironmentObject var store: Store
    @Binding var isPresented: Bool
    let partial: Bool
    let perform: (Bool) -> Void
    @State private var dontAsk = false

    func body(content: Content) -> some View {
        content.confirmationDialog("Supprimer aussi le fichier ?", isPresented: $isPresented) {
            Button("Retirer de la liste") { choose(false) }
            Button("Supprimer le fichier", role: .destructive) { choose(true) }
            Button("Annuler", role: .cancel) {}
        } message: {
            Text(partial ? "Le fichier partiel et sa reprise (.aria2) seront supprimés." : "Le fichier part à la corbeille.")
        }
        .dialogSuppressionToggle("Ne plus demander", isSuppressed: $dontAsk)
    }

    private func choose(_ delete: Bool) {
        if dontAsk { store.settings.removeChoice = delete ? "delete" : "keep" }
        perform(delete)
    }
}

struct NoResults: View {
    let query: String
    var body: some View {
        VStack(spacing: 8) {
            Image(systemName: "magnifyingglass").font(.system(size: 30)).foregroundStyle(Theme.faint)
            Text("Aucun résultat pour « \(query) »").foregroundStyle(Theme.muted)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

struct FatalBanner: View {
    let message: String
    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: "exclamationmark.octagon.fill").foregroundStyle(Theme.danger)
            Text(message).font(.system(size: 13))
            Spacer()
            if Aria2.binary == nil {
                Button("Copier « brew install aria2 »") { copy("brew install aria2") }.buttonStyle(SecondaryButtonStyle())
            }
        }
        .padding(12)
        .background(Theme.danger.opacity(0.12), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 10, style: .continuous).strokeBorder(Theme.danger.opacity(0.3)))
    }
}

struct StatusBar: View {
    @EnvironmentObject var store: Store
    var body: some View {
        HStack(spacing: 12) {
            Circle().fill(store.activeCount > 0 ? Theme.success : Theme.faint).frame(width: 6, height: 6)
            Text("\(store.activeCount) en cours  ·  \(store.waitingCount) en attente  ·  \(fmtSpeed(store.totalSpeed))")
                .monospacedDigit()
            Text(store.settings.limitAt(minuteNow()).map { String(localized: "limite \(fmtBytes(Int64($0) * 1024))/s") }
                 ?? String(localized: "sans limite"))
                .padding(.horizontal, 8).padding(.vertical, 2)
                .background(Theme.surface, in: Capsule()).overlay(Capsule().strokeBorder(Theme.stroke))
            Spacer()
            Text("Rafale \(Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "")").foregroundStyle(Theme.faint)
        }
        .font(.system(size: 11)).foregroundStyle(Theme.muted)
        .padding(.horizontal, 16).frame(height: 30)
        .background(Theme.field)
        .overlay(alignment: .top) { Rectangle().fill(Theme.stroke).frame(height: 1) }
    }
}

// MARK: - feuilles

struct SheetChrome<Content: View>: View {
    let title: LocalizedStringKey
    @ViewBuilder let content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(title).font(.system(size: 17, weight: .bold))
            content
        }
        .padding(22)
        .background(Theme.sidebar)
        .foregroundStyle(Theme.text)
    }
}

struct FieldBox<Content: View>: View {
    @ViewBuilder let content: Content
    var body: some View {
        content
            .padding(10)
            .background(Theme.field, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 9, style: .continuous).strokeBorder(Theme.stroke))
    }
}

struct AddView: View {
    @EnvironmentObject var store: Store
    @Environment(\.dismiss) var dismiss
    @State private var text = ""
    @State private var dir = ""
    @State private var connections = 8
    @State private var sha = ""
    @State private var dest = ""
    @ObservedObject private var cloud = Cloud.shared

    @State private var expanded: [String]? = []      // nil = motif trop large
    private var urls: [String] { expanded ?? [] }

    var body: some View {
        SheetChrome(title: "Ajouter des liens") {
            Text("Un lien par ligne : http, https, magnet ou flux vidéo .m3u8. Motifs : img[001-200].jpg, [a-z].").font(.system(size: 12)).foregroundStyle(Theme.muted)
            FieldBox {
                TextEditor(text: $text).font(.system(size: 12, design: .monospaced))
                    .scrollContentBackground(.hidden).frame(minHeight: 110)
            }
            HStack {
                if !cloud.directTargets.isEmpty { DestinationPicker(selection: $dest).frame(width: 170) }
                if let s = cloud.storage(UUID(uuidString: dest) ?? UUID()) {
                    RemoteDestination(storage: s)
                } else {
                    Image(systemName: "folder.fill").foregroundStyle(Theme.accent)
                    Text(dir).lineLimit(1).truncationMode(.middle).foregroundStyle(Theme.muted)
                    Spacer()
                    Button("Changer…") { if let d = chooseFolder(dir) { dir = d } }.buttonStyle(SecondaryButtonStyle())
                }
            }
            .font(.system(size: 12))
            Stepper("Connexions par fichier : \(connections)", value: $connections, in: 1...16).font(.system(size: 12))
            if urls.count <= 1 {
                FieldBox {
                    TextField("SHA-256 attendu (facultatif)", text: $sha).textFieldStyle(.plain).font(.system(size: 12, design: .monospaced))
                }
            }
            HStack {
                (expanded == nil ? Text("Plus de \(bulkMax) liens : réduisez le motif") : urls.isEmpty ? Text("Aucun lien valide") : Text("\(urls.count) liens prêts"))
                    .font(.system(size: 12)).foregroundStyle(expanded == nil ? Theme.danger : urls.isEmpty ? Theme.faint : Theme.success)
                Spacer()
                Button("Annuler") { dismiss() }.buttonStyle(SecondaryButtonStyle()).keyboardShortcut(.cancelAction)
                Button("Plus tard") { start(paused: true) }.buttonStyle(SecondaryButtonStyle()).disabled(urls.isEmpty)
                Button { start(paused: false) } label: { Label("Télécharger", systemImage: "arrow.down") }
                    .buttonStyle(PrimaryButtonStyle()).keyboardShortcut(.defaultAction)
                    .disabled(urls.isEmpty).opacity(urls.isEmpty ? 0.5 : 1)
            }
            .padding(.top, 4)
        }
        .frame(width: 540)
        .onAppear(perform: prefill)
        .onChange(of: text) { expanded = expandLinks(text) }
    }

    private func start(paused: Bool) {
        let list = urls, d = dir, n = connections, h = sha, st = dest
        Task {
            await store.addMany(list.map { AddRequest(url: $0, dir: d, connections: n, sha256: list.count == 1 ? h : nil, paused: paused, storage: st) })
        }
        dismiss()
    }

    private func prefill() {
        do {
            dir = store.settings.defaultDir
            connections = store.settings.connections
            dest = cloud.directTargets.contains { $0.id.uuidString == store.settings.defaultStorage } ? store.settings.defaultStorage : ""
            if let s = NSPasteboard.general.string(forType: .string),
               s.hasPrefix("http://") || s.hasPrefix("https://") { text = s }
        }
    }
}

struct ExtensionHelp: View {
    @Environment(\.dismiss) var dismiss
    var body: some View {
        SheetChrome(title: "Installer l'extension") {
            HStack {
                Text("Edge : installe-la en un clic depuis le store officiel.")
                Spacer()
                Button { NSWorkspace.shared.open(NativeHost.edgeStoreURL) } label: { Label("Ouvrir Edge Add-ons", systemImage: "arrow.up.right.square") }
                    .buttonStyle(PrimaryButtonStyle())
            }
            .font(.system(size: 13))
            Divider()
            Text("Autres navigateurs (Chrome, Brave, Arc…) :").font(.system(size: 13, weight: .semibold))
            VStack(alignment: .leading, spacing: 12) {
                step(1, "Ouvre la page des extensions de ton navigateur (chrome://extensions)")
                step(2, "Active le « Mode développeur » en haut à droite")
                step(3, "« Charger l'extension non empaquetée » → choisis le dossier ci-dessous")
                step(4, "Clique l'icône Rafale : elle doit afficher « Connectée »")
            }
            .font(.system(size: 13))
            HStack {
                Button { copy("chrome://extensions") } label: { Label("Copier chrome://extensions", systemImage: "doc.on.doc") }
                    .buttonStyle(SecondaryButtonStyle())
                Spacer()
                Button("Fermer") { dismiss() }.buttonStyle(SecondaryButtonStyle()).keyboardShortcut(.cancelAction)
                Button { if let d = NativeHost.extensionDir { NSWorkspace.shared.activateFileViewerSelecting([d]) } } label: {
                    Label("Afficher le dossier", systemImage: "folder.fill")
                }
                .buttonStyle(PrimaryButtonStyle())
            }
            .padding(.top, 6)
        }
        .frame(width: 580)
    }

    private func step(_ n: Int, _ t: LocalizedStringKey) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            Text("\(n)").font(.system(size: 11, weight: .bold)).foregroundStyle(Theme.onAccent)
                .frame(width: 20, height: 20).background(Theme.flow, in: Circle())
            Text(t)
        }
    }
}
