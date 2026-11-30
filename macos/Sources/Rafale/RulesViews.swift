import AppKit
import SwiftUI

// Écrans ajoutés avec Android 0.7 : presse-papiers, somme de contrôle, planificateur, fin de téléchargement, règles par site.

private func switchToggle(_ b: Binding<Bool>) -> some View {
    Toggle("", isOn: b).toggleStyle(.switch).tint(Theme.accent).labelsHidden()
}

private func limitLabel(_ kbs: Int) -> String {
    kbs == 0 ? String(localized: "Sans limite") : String(localized: "Limité à \(fmtBytes(Int64(kbs) * 1024))/s")
}

private func shortPath(_ p: String) -> String { p.replacingOccurrences(of: NSHomeDirectory(), with: "~") }

// MARK: - presse-papiers

/// Lien copié vu à l'activation de l'app : proposé une fois (Ignorer / Télécharger, avec la fenêtre « Lien capturé »).
struct ClipboardBanner: View {
    @EnvironmentObject var store: Store

    private var link: String? {
        guard let l = store.clipLink, !store.dismissedClips.contains(l),
              !store.jobs.contains(where: { $0.url == l }), !store.history.contains(where: { $0.url == l }) else { return nil }
        return l
    }

    var body: some View {
        VStack(spacing: 0) {       // pas Group : onReceive doit exister même sans bannière
            if let l = link {
                HStack(spacing: 10) {
                    Image(systemName: "doc.on.clipboard").foregroundStyle(Theme.accent)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Lien copié").font(.system(size: 13, weight: .semibold))
                        Text(l).font(.system(size: 11)).foregroundStyle(Theme.muted).lineLimit(1).truncationMode(.middle)
                    }
                    Spacer(minLength: 8)
                    Button("Ignorer") { dismiss(l) }.buttonStyle(SecondaryButtonStyle())
                    Button {
                        let magnet = l.hasPrefix("magnet:")
                        ConfirmPanel.show(AddRequest(url: l, filename: magnet ? Store.magnetName(l) : nil, kind: magnet ? "torrent" : nil, ask: true))
                        dismiss(l)
                    } label: { Label("Télécharger", systemImage: "arrow.down") }
                        .buttonStyle(PrimaryButtonStyle())
                }
                .padding(10)
                .background(Theme.accent.opacity(0.12), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: 10, style: .continuous).strokeBorder(Theme.accent.opacity(0.3)))
                .padding(.horizontal, 24).padding(.bottom, 12)
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            let t = NSPasteboard.general.string(forType: .string)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            store.clipLink = t.firstMatch(of: #/(https?://|magnet:)\S+/#).map { String($0.output.0) }
        }
    }

    private func dismiss(_ l: String) { store.dismissedClips.insert(l); store.clipLink = nil }
}

// MARK: - somme de contrôle

/// SHA-256 (calculé à la fin, sinon maintenant) avec copie, et vérification d'une somme collée. Calculs hors du fil principal.
struct SumSheet: View {
    @EnvironmentObject var store: Store
    @Environment(\.dismiss) private var dismiss
    let item: Finished
    @State private var sha: String?
    @State private var shaPct = 0
    @State private var missing = false
    @State private var input = ""
    @State private var verdict: Bool?
    @State private var checkPct: Int?

    var body: some View {
        let parsed = parseSum(input)
        SheetChrome(title: "Somme de contrôle") {
            Text(item.name).font(.system(size: 12)).foregroundStyle(Theme.muted).lineLimit(2).truncationMode(.middle)
            Text(verbatim: "SHA-256").font(.system(size: 13, weight: .semibold))
            if let sha {
                HStack {
                    Text(sha).font(.system(size: 11, design: .monospaced)).textSelection(.enabled)
                    Spacer(minLength: 8)
                    Button("Copier") { copy(sha) }.buttonStyle(SecondaryButtonStyle())
                }
            } else if missing {
                Text("Fichier local introuvable").font(.system(size: 12)).foregroundStyle(Theme.danger)
            } else {
                computing("SHA-256", shaPct)
            }
            Divider().overlay(Theme.stroke)
            Text("Vérifier une somme").font(.system(size: 13, weight: .semibold))
            FieldBox {
                TextField("Coller une somme MD5, SHA-1, SHA-256 ou SHA-512", text: $input).textFieldStyle(.plain)
                    .font(.system(size: 12, design: .monospaced))
            }
            if !input.trimmingCharacters(in: .whitespaces).isEmpty {
                if let algo = parsed?.algo {
                    switch verdict {
                    case true?: (Text(verbatim: "✓ ") + Text("\(algo) : correspond")).foregroundStyle(Theme.success).font(.system(size: 13, weight: .semibold))
                    case false?: (Text(verbatim: "✗ ") + Text("\(algo) : ne correspond pas")).foregroundStyle(Theme.danger).font(.system(size: 13, weight: .semibold))
                    case nil: computing(algo, checkPct ?? shaPct)
                    }
                } else {
                    Text("Somme non reconnue").font(.system(size: 12)).foregroundStyle(Theme.faint)
                }
            }
            HStack {
                Spacer()
                Button("Fermer") { dismiss() }.buttonStyle(SecondaryButtonStyle()).keyboardShortcut(.cancelAction)
            }
        }
        .frame(width: 520)
        .task { await computeSHA() }
        .task(id: "\(input)|\(sha ?? "")") { await verify() }
    }

    private func computing(_ algo: String, _ pct: Int) -> some View {
        (Text("Calcul du \(algo)…") + Text(verbatim: " \(pct) %")).font(.system(size: 12)).foregroundStyle(Theme.muted)
    }

    /// Empreinte hors du fil principal, progression en % sur le fil principal.
    private func hash(_ algo: String, _ pct: @escaping @MainActor (Int) -> Void) async -> String? {
        let path = item.path, size = max(item.size, 1)
        return await Task.detached {
            var last = -1
            return try? digest(path, algo: algo) { read in
                let p = Int(min(100, read * 100 / size))
                if p != last { last = p; Task { @MainActor in pct(p) } }
            }
        }.value
    }

    private func computeSHA() async {
        if let h = item.sha256 { sha = h; return }
        let h = await hash("SHA-256") { shaPct = $0 }
        sha = h; missing = h == nil
        if let h { store.patch(item.id) { $0.sha256 = h } }
    }

    private func verify() async {
        verdict = nil
        guard let (algo, hex) = parseSum(input) else { return }
        if algo == "SHA-256" { if let sha { verdict = sha == hex }; return }
        checkPct = 0
        let got = await hash(algo) { checkPct = $0 }
        if Task.isCancelled { return }
        checkPct = nil
        verdict = got.map { $0 == hex }
        if got == nil { missing = true }
    }
}

// MARK: - réglages

/// Ligne de liste des réglages : titre, sous-titre, actions à droite ; clic = modifier.
private struct ListRow<Actions: View>: View {
    let title: String, subtitle: String
    let onTap: () -> Void
    @ViewBuilder let actions: Actions
    var body: some View {
        HStack(spacing: 8) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                Text(subtitle).font(.system(size: 11)).foregroundStyle(Theme.muted).lineLimit(2)
            }
            Spacer(minLength: 8)
            actions
        }
        .padding(.horizontal, 10).padding(.vertical, 6)
        .background(Theme.field, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 9, style: .continuous).strokeBorder(Theme.stroke))
        .contentShape(Rectangle())
        .onTapGesture(perform: onTap)
    }
}

/// Feuille d'édition (index de la ligne, -1 = nouvelle).
private func editing(_ i: Binding<Int?>) -> Binding<Bool> {
    Binding(get: { i.wrappedValue != nil }, set: { if !$0 { i.wrappedValue = nil } })
}

struct SchedulerCard: View {
    @EnvironmentObject var store: Store
    @State private var edit: Int?

    var body: some View {
        SettingsCard(title: "Planificateur", icon: "clock.fill", tint: Theme.info) {
            Text("Dans une plage, sa limite remplace la limite de vitesse ci-dessus").font(.system(size: 11)).foregroundStyle(Theme.muted)
            ForEach(Array(store.settings.slots.enumerated()), id: \.offset) { i, sl in
                ListRow(title: "\(hhmm(sl.start)) – \(hhmm(sl.end))", subtitle: limitLabel(sl.limitKBs), onTap: { edit = i }) {
                    RoundIconButton(icon: "trash", help: "Supprimer", tint: Theme.danger) { store.settings.slots.remove(at: i) }
                }
            }
            Button { edit = -1 } label: { Label("Ajouter une plage", systemImage: "clock.badge.plus") }.buttonStyle(SecondaryButtonStyle())
            if !store.settings.slots.isEmpty {
                SettingRow("Ne démarrer qu'en heures creuses", "Les nouveaux téléchargements attendent une plage horaire") {
                    switchToggle($store.settings.offPeakOnly)
                }
            }
        }
        .sheet(isPresented: editing($edit)) {
            if let i = edit {
                SlotEditor(slot: store.settings.slots.indices.contains(i) ? store.settings.slots[i] : nil) { sl in
                    if store.settings.slots.indices.contains(i) { store.settings.slots[i] = sl } else { store.settings.slots.append(sl) }
                    edit = nil
                } cancel: { edit = nil }
            }
        }
    }
}

private struct SlotEditor: View {
    let save: (Slot) -> Void, cancel: () -> Void
    @State private var start: Int
    @State private var end: Int
    @State private var limit: Int
    private let limits = [0, 512, 1024, 2048, 5120, 10240, 25600]

    init(slot: Slot?, save: @escaping (Slot) -> Void, cancel: @escaping () -> Void) {
        self.save = save; self.cancel = cancel
        _start = State(initialValue: slot?.start ?? 60); _end = State(initialValue: slot?.end ?? 420)
        _limit = State(initialValue: slot?.limitKBs ?? 0)
    }

    /// Heure par pas de 30 min, en boucle.
    private func time(_ v: Binding<Int>) -> some View {
        NumberStepper(value: Binding(get: { v.wrappedValue / 30 }, set: { v.wrappedValue = ($0 + 48) % 48 * 30 }),
                      range: -1...48, label: hhmm(v.wrappedValue))
    }

    var body: some View {
        SheetChrome(title: "Plage horaire") {
            SettingRow("Début") { time($start) }
            SettingRow("Fin") { time($end) }
            SettingRow("Limite dans la plage") {
                Picker("", selection: $limit) {
                    ForEach(limits, id: \.self) { l in Text(l == 0 ? String(localized: "Sans limite") : "\(fmtBytes(Int64(l) * 1024))/s").tag(l) }
                }
                .labelsHidden().frame(width: 150)
            }
            HStack {
                Spacer()
                Button("Annuler", action: cancel).buttonStyle(SecondaryButtonStyle()).keyboardShortcut(.cancelAction)
                Button("Enregistrer") { save(Slot(start: start, end: end, limitKBs: limit)) }
                    .buttonStyle(PrimaryButtonStyle()).keyboardShortcut(.defaultAction)
            }
        }
        .frame(width: 400)
    }
}

struct AfterDownloadCard: View {
    @EnvironmentObject var store: Store
    var body: some View {
        SettingsCard(title: "Fin de téléchargement", icon: "checkmark.seal.fill", tint: Theme.success) {
            SettingRow("SHA-256 à la fin", "Calculé après chaque téléchargement local (pas pour les envois directs vers un stockage)") {
                switchToggle($store.settings.hashOnDone)
            }
            Divider().overlay(Theme.stroke)
            SettingRow("Extraire les archives", "ZIP, 7z et RAR dans un dossier du même nom, à côté") {
                switchToggle($store.settings.autoExtract)
            }
            if store.settings.autoExtract {
                SettingRow("Supprimer l'archive après extraction réussie") { switchToggle($store.settings.extractDelete) }
            }
        }
    }
}

/// Filtres d'une règle : "", "torrent", puis les catégories (noms Android).
private let ruleFilters = ["", "torrent"] + Category.allCases.filter { $0 != .other }.map { $0.rawValue.uppercased() }

private func filterLabel(_ f: String) -> String {
    switch f {
    case "": return String(localized: "Tout")
    case "torrent": return String(localized: "Torrents")
    default: return Category(rawValue: f.lowercased())?.title ?? f
    }
}

struct SiteRulesCard: View {
    @EnvironmentObject var store: Store
    @ObservedObject private var cloud = Cloud.shared
    @State private var edit: Int?

    private func destLabel(_ r: SiteRule) -> String {
        if let s = r.dest.flatMap(UUID.init(uuidString:)).flatMap(cloud.storage) { return "☁ " + s.displayName + (r.folder.map { "/" + $0 } ?? "") }
        return r.dir.map(shortPath) ?? String(localized: "Destination par défaut")
    }

    var body: some View {
        SettingsCard(title: "Règles par site", icon: "globe", tint: Theme.accent) {
            Text("La première règle qui correspond au site (ou à la page d'origine) choisit la destination")
                .font(.system(size: 11)).foregroundStyle(Theme.muted)
            let rules = store.settings.siteRules
            ForEach(Array(rules.enumerated()), id: \.offset) { i, r in
                ListRow(title: r.domain, subtitle: [filterLabel(r.filter), destLabel(r),
                        r.auto ? String(localized: "sans demander") : String(localized: "avec confirmation")].joined(separator: " · "),
                        onTap: { edit = i }) {
                    if i > 0 { RoundIconButton(icon: "chevron.up", help: "Monter") { store.settings.siteRules.swapAt(i, i - 1) } }
                    if i < rules.count - 1 { RoundIconButton(icon: "chevron.down", help: "Descendre") { store.settings.siteRules.swapAt(i, i + 1) } }
                }
            }
            Button { edit = -1 } label: { Label("Ajouter une règle", systemImage: "plus") }.buttonStyle(SecondaryButtonStyle())
        }
        .sheet(isPresented: editing($edit)) {
            if let i = edit {
                let list = store.settings.siteRules, exists = list.indices.contains(i)
                RuleEditor(rule: exists ? list[i] : nil, save: { r in
                    if exists { store.settings.siteRules[i] = r } else { store.settings.siteRules.append(r) }
                    edit = nil
                }, delete: exists ? { store.settings.siteRules.remove(at: i); edit = nil } : nil, cancel: { edit = nil })
            }
        }
    }
}

private struct RuleEditor: View {
    let rule: SiteRule?
    let save: (SiteRule) -> Void, delete: (() -> Void)?, cancel: () -> Void
    @ObservedObject private var cloud = Cloud.shared
    @State private var domain = ""
    @State private var filter = ""
    @State private var dest = ""          // "" = destination par défaut, "dir" = dossier local, sinon id d'un stockage
    @State private var dir = ""
    @State private var folder = ""
    @State private var auto = false
    @State private var browsing = false

    private var target: CloudStorage? { UUID(uuidString: dest).flatMap(cloud.storage) }

    var body: some View {
        SheetChrome(title: "Règle") {
            FieldBox {
                TextField("Domaine (sous-domaines compris)", text: $domain, prompt: Text(verbatim: "c411.org")).textFieldStyle(.plain)
            }
            SettingRow("Type") {
                Picker("", selection: $filter) { ForEach(ruleFilters, id: \.self) { Text(filterLabel($0)).tag($0) } }
                    .labelsHidden().frame(width: 170)
            }
            SettingRow("Destination") {
                Picker("", selection: $dest) {
                    Text("Destination par défaut").tag("")
                    Label("Dossier local", systemImage: "folder.fill").tag("dir")
                    ForEach(cloud.storages) { s in Label("\(s.displayName) (\(s.kindTitle))", systemImage: s.kind.icon).tag(s.id.uuidString) }
                }
                .labelsHidden().frame(width: 220)
            }
            if dest == "dir" {
                HStack {
                    Image(systemName: "folder.fill").foregroundStyle(Theme.accent)
                    Text(shortPath(dir)).lineLimit(1).truncationMode(.middle).foregroundStyle(Theme.muted)
                    Spacer()
                    Button("Changer…") { if let d = chooseFolder(dir) { dir = d } }.buttonStyle(SecondaryButtonStyle())
                }
                .font(.system(size: 12))
            }
            if let s = target {
                HStack {
                    FieldBox {
                        TextField("Dossier dans le stockage", text: $folder).textFieldStyle(.plain).font(.system(size: 12))
                    }
                    Button { browsing = true } label: { Image(systemName: "folder.badge.gearshape") }
                        .buttonStyle(SecondaryButtonStyle()).help("Parcourir")
                        .popover(isPresented: $browsing) { FolderBrowser(storage: s, start: folder) { folder = $0; browsing = false } }
                }
            }
            SettingRow("Démarrer sans demander", "Sinon la fenêtre « Lien capturé » s'ouvre avec cette destination") { switchToggle($auto) }
            HStack {
                if let delete { Button("Supprimer", role: .destructive, action: delete).buttonStyle(SecondaryButtonStyle()) }
                Spacer()
                Button("Annuler", action: cancel).buttonStyle(SecondaryButtonStyle()).keyboardShortcut(.cancelAction)
                Button("Enregistrer") {
                    let f = target.flatMap { s -> String? in
                        let c = CloudStorage.cleanFolder(folder); return c != CloudStorage.cleanFolder(s.folder) ? c : nil
                    }
                    save(SiteRule(domain: cleanDomain(domain), filter: filter, dest: target?.id.uuidString,
                                  dir: dest == "dir" ? dir : nil, folder: f, auto: auto))
                }
                .buttonStyle(PrimaryButtonStyle()).keyboardShortcut(.defaultAction).disabled(cleanDomain(domain).isEmpty)
            }
        }
        .frame(width: 480)
        .onAppear {
            domain = rule?.domain ?? ""; filter = rule?.filter ?? ""; auto = rule?.auto ?? false
            dir = rule?.dir ?? Store.shared.settings.defaultDir
            dest = rule?.dest.flatMap { cloud.storage(UUID(uuidString: $0) ?? UUID()) != nil ? $0 : nil } ?? (rule?.dir != nil ? "dir" : "")
            folder = rule?.folder ?? target?.folder ?? ""
        }
        .onChange(of: dest) { folder = (dest == rule?.dest ? rule?.folder : nil) ?? target?.folder ?? "" }
    }
}
