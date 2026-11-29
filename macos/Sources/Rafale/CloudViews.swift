import AppKit
import SwiftUI

// MARK: - section « Cloud » de la fenêtre principale

struct CloudView: View {
    @EnvironmentObject var cloud: Cloud
    var query = ""

    var body: some View {
        let list = cloud.filtered(query)
        if list.isEmpty && !query.isEmpty {
            NoResults(query: query)
        } else if cloud.uploads.isEmpty {
            VStack(spacing: 10) {
                Image(systemName: "icloud.and.arrow.up").font(.system(size: 34)).foregroundStyle(Theme.faint)
                Text(cloud.storages.isEmpty ? "Aucun stockage configuré" : "Aucun envoi pour l'instant")
                    .font(.system(size: 15, weight: .semibold))
                Text("Ajoute un stockage S3 ou WebDAV dans les réglages, puis envoie un fichier terminé avec un clic droit.")
                    .font(.system(size: 12)).foregroundStyle(Theme.muted).multilineTextAlignment(.center).frame(maxWidth: 360)
                SettingsLink { Label("Configurer un stockage", systemImage: "gearshape.fill") }
                    .buttonStyle(SecondaryButtonStyle()).padding(.top, 4)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            ScrollView {
                LazyVStack(spacing: 8) {
                    ForEach(list) { CloudRow(upload: $0) }
                }
                .padding(.horizontal, 24).padding(.bottom, 20)
            }
        }
    }
}

struct CloudRow: View {
    @EnvironmentObject var cloud: Cloud
    let upload: CloudUpload

    private var storage: CloudStorage? { cloud.storage(upload.storageID) }

    var body: some View {
        RowShell {
            HStack(spacing: 14) {
                IconTile(category: Category.of(upload.name), size: 42)
                VStack(alignment: .leading, spacing: 6) {
                    HStack(alignment: .firstTextBaseline) {
                        Text(upload.name).font(.system(size: 13, weight: .semibold)).lineLimit(1).truncationMode(.middle)
                        Spacer(minLength: 12)
                        stateBadge
                    }
                    if upload.state == .uploading {
                        FlowBar(value: upload.progress, indeterminate: storage?.kind.reportsProgress == false)
                    }
                    HStack(spacing: 6) {
                        Image(systemName: storage?.kind.icon ?? "icloud")
                            .font(.system(size: 10)).foregroundStyle(Theme.info)
                        Text(detail).lineLimit(1).truncationMode(.middle)
                    }
                    .font(.system(size: 11)).foregroundStyle(upload.state == .failed ? Theme.danger : Theme.muted)
                    .monospacedDigit()
                }
                actions
            }
        }
        .contextMenu {
            if upload.state == .done { Button(linkTitle) { copyLink() } }
            if upload.state == .failed { Button("Réessayer") { cloud.retry(upload) } }
            Divider()
            if upload.state != .uploading {
                Button("Supprimer du stockage", role: .destructive) { Task { await cloud.deleteRemote(upload) } }
            }
            Button("Retirer de la liste") { cloud.forget(upload) }
        }
    }

    private var detail: String {
        let where_ = storage?.displayName ?? String(localized: "Stockage supprimé")
        switch upload.state {
        case .uploading:
            return "\(where_)  ·  " + String(localized: "\(fmtBytes(upload.sent)) sur \(fmtBytes(upload.size))")
        case .done:
            return "\(where_)  ·  \(fmtBytes(upload.size))  ·  \(upload.date.formatted(date: .abbreviated, time: .shortened))"
        case .failed:
            return "\(where_)  ·  \(upload.error ?? String(localized: "Erreur inconnue"))"
        }
    }

    @ViewBuilder private var stateBadge: some View {
        switch upload.state {
        case .uploading where storage?.kind.reportsProgress == false:
            badge("Envoi…", Theme.info)
        case .uploading:
            Text("\(Int(upload.progress * 100)) %").font(.system(size: 12, weight: .semibold)).foregroundStyle(Theme.info).monospacedDigit()
        case .done: badge("Envoyé", Theme.success)
        case .failed: badge("Échec", Theme.danger)
        }
    }

    private func badge(_ t: LocalizedStringKey, _ c: Color) -> some View {
        Text(t).font(.system(size: 11, weight: .semibold)).foregroundStyle(c)
            .padding(.horizontal, 8).padding(.vertical, 2)
            .background(c.opacity(0.14), in: Capsule())
    }

    @ViewBuilder private var actions: some View {
        HStack(spacing: 6) {
            switch upload.state {
            case .done: RoundIconButton(icon: shareable ? "link" : "doc.on.doc", help: linkTitle, tint: Theme.info) { copyLink() }
            case .failed: RoundIconButton(icon: "arrow.clockwise", help: "Réessayer", tint: Theme.info) { cloud.retry(upload) }
            case .uploading: EmptyView()
            }
            RoundIconButton(icon: "xmark", help: "Retirer de la liste") { cloud.forget(upload) }
        }
    }

    private var shareable: Bool { storage?.kind.shareable ?? true }
    /// FTP/SFTP/SCP n'ont pas de lien partageable : on copie l'adresse du fichier.
    private var linkTitle: LocalizedStringKey { shareable ? "Copier le lien" : "Copier le chemin distant" }
    private func copyLink() { if let l = cloud.link(upload) { copy(l) } }
}

// MARK: - « Envoyer vers… »

struct SendToSheet: View {
    @EnvironmentObject var cloud: Cloud
    @Environment(\.dismiss) private var dismiss
    let items: [Finished]
    @State private var picked = Set<UUID>()

    var body: some View {
        SheetChrome(title: "Envoyer vers…") {
            Text(items.count == 1 ? items[0].name : String(localized: "\(items.count) fichiers · \(fmtBytes(items.reduce(0) { $0 + $1.size }))"))
                .font(.system(size: 12)).foregroundStyle(Theme.muted).lineLimit(1).truncationMode(.middle)
            if cloud.storages.isEmpty {
                Text("Aucun stockage configuré").font(.system(size: 13)).foregroundStyle(Theme.faint)
                    .frame(maxWidth: .infinity, minHeight: 60)
            } else {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(cloud.storages) { s in
                        Toggle(isOn: Binding(get: { picked.contains(s.id) },
                                             set: { if $0 { picked.insert(s.id) } else { picked.remove(s.id) } })) {
                            HStack(spacing: 8) {
                                StorageGlyph(kind: s.kind)
                                Text(s.displayName).font(.system(size: 13))
                                Text(s.kindTitle).font(.system(size: 11)).foregroundStyle(Theme.faint)
                            }
                        }
                        .toggleStyle(.checkbox).padding(.vertical, 3)
                    }
                }
            }
            HStack {
                if cloud.storages.isEmpty {
                    SettingsLink { Text("Configurer un stockage") }.buttonStyle(SecondaryButtonStyle())
                }
                Spacer()
                Button("Annuler") { dismiss() }.buttonStyle(SecondaryButtonStyle()).keyboardShortcut(.cancelAction)
                Button {
                    for s in cloud.storages where picked.contains(s.id) { items.forEach { cloud.upload($0, to: s) } }
                    dismiss()
                } label: { Label("Envoyer", systemImage: "icloud.and.arrow.up") }
                    .buttonStyle(PrimaryButtonStyle()).keyboardShortcut(.defaultAction)
                    .disabled(picked.isEmpty).opacity(picked.isEmpty ? 0.5 : 1)
            }
            .padding(.top, 4)
        }
        .frame(width: 420)
        .onAppear { if cloud.storages.count == 1 { picked = [cloud.storages[0].id] } }
    }
}

struct StorageGlyph: View {
    let kind: CloudStorage.Kind
    var body: some View {
        RoundedRectangle(cornerRadius: 6, style: .continuous).fill(Theme.info.opacity(0.14))
            .overlay(Image(systemName: kind.icon)
                .font(.system(size: 10, weight: .semibold)).foregroundStyle(Theme.info))
            .frame(width: 22, height: 22)
    }
}

// MARK: - réglages

struct CloudSettingsCard: View {
    @EnvironmentObject var cloud: Cloud
    @EnvironmentObject var store: Store
    @State private var editing: CloudStorage?

    var body: some View {
        SettingsCard(title: "Stockages cloud", icon: "icloud.fill", tint: Theme.info) {
            if cloud.storages.isEmpty {
                Text("Envoie tes téléchargements vers un bucket S3 (AWS, Cloudflare R2, Backblaze B2, MinIO…) ou un serveur WebDAV.")
                    .font(.system(size: 11)).foregroundStyle(Theme.muted).fixedSize(horizontal: false, vertical: true)
            }
            ForEach(cloud.storages) { s in
                HStack(spacing: 10) {
                    StorageGlyph(kind: s.kind)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(s.displayName).font(.system(size: 13))
                        Text(s.direct ? "\(s.kindTitle)  ·  " + String(localized: "téléchargement direct")
                             : s.autoUpload ? "\(s.kindTitle)  ·  " + String(localized: "envoi automatique") : s.kindTitle)
                            .font(.system(size: 11)).foregroundStyle(s.autoUpload || s.direct ? Theme.success : Theme.muted)
                    }
                    Spacer()
                    Button("Modifier") { editing = s }.buttonStyle(SecondaryButtonStyle())
                }
                Divider().overlay(Theme.stroke)
            }
            HStack(spacing: 6) {
                Text("Ajouter").font(.system(size: 12)).foregroundStyle(Theme.muted)
                ForEach(CloudStorage.Kind.allCases, id: \.self) { k in
                    Button(k.title) { editing = CloudStorage(kind: k) }
                        .buttonStyle(SecondaryButtonStyle())
                }
            }
            if !cloud.directTargets.isEmpty {
                Divider().overlay(Theme.stroke)
                SettingRow("Destination par défaut", "Pour les liens ajoutés sans choix de destination.") {
                    DestinationPicker(selection: $store.settings.defaultStorage).frame(width: 200)
                }
            }
        }
        .sheet(item: $editing) { StorageEditor(storage: $0).environmentObject(cloud) }
    }
}

struct StorageEditor: View {
    @EnvironmentObject var cloud: Cloud
    @Environment(\.dismiss) private var dismiss
    @State var storage: CloudStorage
    @State private var secret = ""
    @State private var testing = false
    @State private var result: (ok: Bool, text: String)?
    @State private var browsing = false

    private var isNew: Bool { cloud.storage(storage.id) == nil }
    private var valid: Bool {
        switch storage.kind {
        case .s3: return !storage.endpoint.isEmpty && !storage.bucket.isEmpty && !storage.accessKey.isEmpty && !secret.isEmpty
        case .webdav: return !storage.url.isEmpty
        case .kdrive: return !storage.driveId.isEmpty && storage.driveId.allSatisfy(\.isNumber) && !secret.isEmpty
        default: return !storage.host.isEmpty
        }
    }
    private enum Mode: Hashable { case manual, auto, direct }
    private var mode: Binding<Mode> {
        Binding(get: { storage.direct ? .direct : storage.autoUpload ? .auto : .manual },
                set: { storage.direct = $0 == .direct; storage.autoUpload = $0 == .auto })
    }
    private var title: String {
        switch storage.kind {
        case .s3: return String(localized: "Stockage S3 compatible")
        case .kdrive: return String(localized: "kDrive (API Infomaniak)")
        default: return String(localized: "Stockage \(storage.kind.title)")
        }
    }

    var body: some View {
        SheetChrome(title: LocalizedStringKey(title)) {
            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                    field("Nom", "Mon stockage", $storage.name)
                    if storage.kind == .s3 {
                        field("Endpoint", "https://s3.eu-west-3.amazonaws.com", $storage.endpoint)
                        // String : évite que Text transforme les URL en liens Markdown
                        Text(String(localized: "R2 : https://<compte>.r2.cloudflarestorage.com (région « auto »)  ·  B2 : https://s3.<région>.backblazeb2.com"))
                            .font(.system(size: 10)).foregroundStyle(Theme.faint)
                        HStack(spacing: 10) {
                            field("Région", "us-east-1", $storage.region)
                            field("Bucket", "mon-bucket", $storage.bucket)
                        }
                        field("Préfixe", "rafale/ (facultatif)", $storage.folder, browse: true)
                        field("Access key", "AKIA…", $storage.accessKey)
                        secretField("Clé secrète")
                        HStack {
                            Text("Style d'URL").font(.system(size: 12)).foregroundStyle(Theme.muted)
                            Spacer()
                            Picker("", selection: $storage.pathStyle) {
                                Text("Chemin (endpoint/bucket)").tag(true)
                                Text("Virtual-host (bucket.endpoint)").tag(false)
                            }
                            .labelsHidden().frame(width: 230)
                        }
                    } else if storage.kind == .webdav {
                        field("URL", "https://cloud.exemple.fr/remote.php/dav/files/moi", $storage.url)
                        field("Utilisateur", "", $storage.user)
                        secretField("Mot de passe")
                        field("Dossier", "Rafale (facultatif)", $storage.folder, browse: true)
                    } else if storage.kind == .kdrive {
                        field("ID du drive", "1234567", $storage.driveId)
                        Text(String(localized: "Le nombre dans l'adresse de kDrive : ksuite.infomaniak.com/kdrive/app/drive/ID"))
                            .font(.system(size: 10)).foregroundStyle(Theme.faint)
                        secretField("Jeton d'API")
                        Text("Manager Infomaniak → Développeur → Jetons API : créez un jeton avec la portée « kDrive ».")
                            .font(.system(size: 10)).foregroundStyle(Theme.faint).fixedSize(horizontal: false, vertical: true)
                        field("Dossier", "Rafale (facultatif)", $storage.folder, browse: true)
                    } else {
                        HStack(spacing: 10) {
                            field("Hôte", "nas.local", $storage.host)
                            VStack(alignment: .leading, spacing: 4) {
                                Text("Port").font(.system(size: 11, weight: .medium)).foregroundStyle(Theme.muted)
                                NumberField(value: $storage.port, range: 0...65535)
                            }
                        }
                        Text(storage.kind == .ftp ? "Port 0 = 21" : "Port 0 = 22").font(.system(size: 10)).foregroundStyle(Theme.faint)
                        field("Utilisateur", "", $storage.user)
                        if storage.kind.isSSH {
                            VStack(alignment: .leading, spacing: 4) {
                                Text("Clé privée (facultatif)").font(.system(size: 11, weight: .medium)).foregroundStyle(Theme.muted)
                                HStack {
                                    FieldBox { TextField("~/.ssh/id_ed25519", text: $storage.keyPath).textFieldStyle(.plain).font(.system(size: 12)) }
                                    Button("Choisir…") { if let k = chooseFile() { storage.keyPath = k } }.buttonStyle(SecondaryButtonStyle())
                                }
                            }
                            secretField(storage.keyPath.isEmpty ? "Mot de passe" : "Phrase de passe de la clé")
                            Text("Empreinte du serveur mémorisée à la première connexion ; un changement est refusé.")
                                .font(.system(size: 10)).foregroundStyle(Theme.faint)
                        } else {
                            secretField("Mot de passe")
                            SettingRow("FTPS (TLS explicite obligatoire)") {
                                Toggle("", isOn: $storage.ftps).toggleStyle(.switch).tint(Theme.accent).labelsHidden()
                            }
                            if storage.ftps {
                                SettingRow("Accepter un certificat auto-signé", "À réserver à ton propre serveur (NAS).") {
                                    Toggle("", isOn: $storage.insecureTLS).toggleStyle(.switch).tint(Theme.danger).labelsHidden()
                                }
                            }
                        }
                        field("Dossier", "Rafale ou /chemin/absolu (facultatif)", $storage.folder, browse: true)
                    }
                    Text("Le secret est rangé dans le Trousseau macOS.").font(.system(size: 10)).foregroundStyle(Theme.faint)

                    Divider().overlay(Theme.stroke).padding(.vertical, 4)
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Utilisation").font(.system(size: 11, weight: .medium)).foregroundStyle(Theme.muted)
                        Picker("", selection: mode) {
                            Text("Envoi manuel seulement (clic droit)").tag(Mode.manual)
                            Text("Envoyer automatiquement après le téléchargement").tag(Mode.auto)
                            Text("Télécharger directement dans le stockage").tag(Mode.direct)
                        }
                        .pickerStyle(.radioGroup).labelsHidden()
                        if storage.direct {
                            Text("Le stockage apparaît comme destination dans la fenêtre d'ajout et la fenêtre de capture. Le fichier passe par un dossier tampon local, puis est supprimé une fois envoyé.")
                                .font(.system(size: 11)).foregroundStyle(Theme.muted).fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    if storage.autoUpload {
                        Text("Catégories (aucune cochée = toutes)").font(.system(size: 11)).foregroundStyle(Theme.muted)
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 120), spacing: 6)], alignment: .leading, spacing: 6) {
                            ForEach(Category.allCases) { c in categoryChip(c) }
                        }
                        SettingRow("Supprimer le fichier local après envoi", "Seulement une fois l'envoi réussi.") {
                            Toggle("", isOn: $storage.deleteLocal).toggleStyle(.switch).tint(Theme.danger).labelsHidden()
                        }
                    }
                }
                .padding(.trailing, 6)
            }
            .frame(maxHeight: 460)

            if let r = result {
                HStack(spacing: 6) {
                    Image(systemName: r.ok ? "checkmark.circle.fill" : "exclamationmark.triangle.fill")
                    Text(r.text).lineLimit(3).fixedSize(horizontal: false, vertical: true)
                }
                .font(.system(size: 12)).foregroundStyle(r.ok ? Theme.success : Theme.danger)
            }
            HStack {
                if !isNew {
                    Button("Supprimer", role: .destructive) { cloud.remove(storage); dismiss() }
                        .buttonStyle(SecondaryButtonStyle())
                }
                Button {
                    testing = true; result = nil
                    Task {
                        let r = await Cloud.test(storage, secret: secret)
                        if r.error == nil && storage.kind == .webdav { storage.chunkMethod = r.chunkMethod }
                        let chunks = Cloud.chunkLabel(storage).map { String(localized: "Envoi par morceaux : \($0)") }
                            ?? String(localized: "Envoi par morceaux : non pris en charge, copie complète")
                        result = r.error.map { (false, $0) } ?? (true, String(localized: "Connexion réussie : écriture et suppression OK") + "\n" + chunks)
                        testing = false
                    }
                } label: {
                    HStack(spacing: 6) {
                        if testing { ProgressView().controlSize(.small) }
                        Text("Tester la connexion")
                    }
                }
                .buttonStyle(SecondaryButtonStyle()).disabled(!valid || testing)
                Spacer()
                Button("Annuler") { dismiss() }.buttonStyle(SecondaryButtonStyle()).keyboardShortcut(.cancelAction)
                Button("Enregistrer") { cloud.save(storage, secret: secret); dismiss() }
                    .buttonStyle(PrimaryButtonStyle()).keyboardShortcut(.defaultAction)
                    .disabled(!valid).opacity(valid ? 1 : 0.5)
            }
        }
        .frame(width: 520)
        .onAppear { secret = storage.secret }
    }

    private func field(_ label: LocalizedStringKey, _ prompt: LocalizedStringKey, _ text: Binding<String>, browse: Bool = false) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(label).font(.system(size: 11, weight: .medium)).foregroundStyle(Theme.muted)
            HStack {
                FieldBox { TextField(prompt, text: text).textFieldStyle(.plain).font(.system(size: 12)) }
                if browse {
                    Button("Parcourir") { browsing = true }.buttonStyle(SecondaryButtonStyle()).disabled(!valid)
                        .popover(isPresented: $browsing) {
                            FolderBrowser(storage: storage, start: storage.folder, secret: secret) { storage.folder = $0; browsing = false }
                        }
                }
            }
        }
    }

    private func secretField(_ label: LocalizedStringKey) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(label).font(.system(size: 11, weight: .medium)).foregroundStyle(Theme.muted)
            FieldBox { SecureField("", text: $secret).textFieldStyle(.plain).font(.system(size: 12)) }
        }
    }

    private func categoryChip(_ c: Category) -> some View {
        let on = storage.autoCategories.contains(c.rawValue)
        return Button {
            if on { storage.autoCategories.removeAll { $0 == c.rawValue } } else { storage.autoCategories.append(c.rawValue) }
        } label: {
            HStack(spacing: 6) {
                IconTile(category: c, size: 20)
                Text(c.title).font(.system(size: 12))
                Spacer(minLength: 0)
                if on { Image(systemName: "checkmark").font(.system(size: 10, weight: .bold)).foregroundStyle(Theme.accent) }
            }
            .padding(5)
            .background(on ? Theme.selected : Theme.field, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(on ? Theme.accent.opacity(0.4) : .clear))
        }
        .buttonStyle(.plain)
    }
}

// MARK: - destination (dossier local ou stockage direct)

/// Choix de destination : "" = dossier local, sinon id d'un stockage en mode « téléchargement direct ».
struct DestinationPicker: View {
    @ObservedObject var cloud = Cloud.shared
    @Binding var selection: String
    var body: some View {
        Picker("", selection: $selection) {
            Label("Dossier local", systemImage: "folder.fill").tag("")
            ForEach(cloud.directTargets) { s in
                Label("\(s.displayName) (\(s.kindTitle))", systemImage: s.kind.icon).tag(s.id.uuidString)
            }
        }
        .labelsHidden()
    }
}

// MARK: - navigateur de dossiers distants

/// Parcourt les dossiers d'un stockage (même non enregistré : `secret`) ; `pick` reçoit le chemin choisi.
struct FolderBrowser: View {
    let storage: CloudStorage
    let secret: String?
    let pick: (String) -> Void
    @State private var path: String
    @State private var dirs: [String]?
    @State private var error: String?

    init(storage: CloudStorage, start: String, secret: String? = nil, pick: @escaping (String) -> Void) {
        self.storage = storage; self.secret = secret; self.pick = pick
        _path = State(initialValue: CloudStorage.cleanFolder(start))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Choisir un dossier").font(.system(size: 14, weight: .bold))
            HStack(spacing: 8) {
                StorageGlyph(kind: storage.kind)
                Text("\(storage.displayName) / \(path.isEmpty ? String(localized: "Racine") : path)")
                    .font(.system(size: 12)).foregroundStyle(Theme.muted).lineLimit(2).truncationMode(.middle)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    if !path.isEmpty && path != "/" { row("arrow.up", String(localized: "Dossier parent")) { path = parentFolder(path) } }
                    if let error {
                        Text(error).font(.system(size: 12)).foregroundStyle(Theme.danger).padding(.vertical, 10)
                    } else if let d = dirs {
                        if d.isEmpty { Text("Aucun sous-dossier").font(.system(size: 12)).foregroundStyle(Theme.faint).padding(.vertical, 10) }
                        ForEach(d, id: \.self) { n in row("folder.fill", n) { path = childFolder(path, n) } }
                    } else {
                        ProgressView().controlSize(.small).frame(maxWidth: .infinity).padding(20)
                    }
                }
            }
            .frame(height: 260)
            HStack {
                Spacer()
                Button("Choisir ce dossier") { pick(path) }.buttonStyle(PrimaryButtonStyle())
            }
        }
        .padding(14).frame(width: 340)
        .task(id: path) {
            dirs = nil; error = nil
            do { dirs = try await Cloud.dirs(storage, path, secret: secret) } catch { self.error = error.localizedDescription }
        }
    }

    private func row(_ icon: String, _ text: String, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 10) {
                Image(systemName: icon).font(.system(size: 12)).foregroundStyle(Theme.accent).frame(width: 16)
                Text(text).font(.system(size: 13)).lineLimit(1).truncationMode(.middle)
                Spacer(minLength: 0)
                Image(systemName: "chevron.right").font(.system(size: 10)).foregroundStyle(Theme.faint)
            }
            .padding(.horizontal, 6).padding(.vertical, 7).contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

/// Ligne « → stockage/dossier » affichée quand la destination est distante.
struct RemoteDestination: View {
    let storage: CloudStorage
    var body: some View {
        HStack(spacing: 8) {
            StorageGlyph(kind: storage.kind)
            VStack(alignment: .leading, spacing: 1) {
                Text("Téléchargé puis envoyé vers \(storage.displayName)").font(.system(size: 12, weight: .medium))
                Text("\(storage.kindTitle) · \(storage.key(for: "…"))").font(.system(size: 10)).foregroundStyle(Theme.muted)
                    .lineLimit(1).truncationMode(.middle)
            }
            Spacer(minLength: 0)
        }
    }
}
