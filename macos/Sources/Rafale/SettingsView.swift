import AppKit
import SwiftUI

struct SettingsView: View {
    @EnvironmentObject var store: Store
    @State private var aria2Version = "…"

    // paliers de limite de vitesse (Ko/s)
    private let limits: [Int] = [256, 512, 1024, 2048, 5120, 10240, 25600, 51200, 102400]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                HStack(spacing: 10) {
                    RoundedRectangle(cornerRadius: 8, style: .continuous).fill(Theme.flow)
                        .overlay(Image(systemName: "gearshape.fill").font(.system(size: 13, weight: .bold)).foregroundStyle(Theme.onAccent))
                        .frame(width: 30, height: 30)
                    Text("Réglages").font(.system(size: 22, weight: .bold))
                }
                .padding(.bottom, 2)

                SettingsCard(title: "Apparence", icon: "paintpalette.fill", tint: Theme.accent) {
                    ThemePicker(choice: $store.settings.theme)
                }

                SettingsCard(title: "Téléchargements", icon: "arrow.down.circle.fill", tint: Theme.info) {
                    SettingRow("Dossier par défaut", "\(store.settings.defaultDir.replacingOccurrences(of: NSHomeDirectory(), with: "~"))") {
                        Button("Changer…") {
                            if let d = chooseFolder(store.settings.defaultDir) { store.settings.defaultDir = d }
                        }
                        .buttonStyle(SecondaryButtonStyle())
                    }
                    Divider().overlay(Theme.stroke)
                    SettingRow("Demander avant de télécharger",
                               "Désactivé : les liens capturés partent aussitôt, avec un simple avis pour annuler.") {
                        Toggle("", isOn: $store.settings.askBeforeDownload).toggleStyle(.switch).tint(Theme.accent).labelsHidden()
                    }
                    Divider().overlay(Theme.stroke)
                    SettingRow("Téléchargements simultanés", "Les suivants attendent leur tour.") {
                        NumberStepper(value: $store.settings.maxConcurrent, range: 1...20)
                    }
                    Divider().overlay(Theme.stroke)
                    SettingRow("Connexions par fichier",
                               "16 maximum (limite d'aria2). Certains serveurs refusent au-delà de 4 à 8 (erreur 429).") {
                        NumberStepper(value: $store.settings.connections, range: 1...16)
                    }
                    Divider().overlay(Theme.stroke)
                    SettingRow("Retirer un téléchargement", "Que faire du fichier quand on retire une ligne.") {
                        Picker("", selection: $store.settings.removeChoice) {
                            Text("Demander").tag("")
                            Text("Garder le fichier").tag("keep")
                            Text("Supprimer le fichier").tag("delete")
                        }
                        .labelsHidden().frame(width: 170)
                    }
                }

                SettingsCard(title: "Vitesse", icon: "gauge.with.dots.needle.67percent", tint: Theme.accent) {
                    SettingRow("Limiter la vitesse", "S'applique à tous les téléchargements en cours.") {
                        Toggle("", isOn: Binding(
                            get: { store.settings.speedLimitKBs != nil },
                            set: { store.settings.speedLimitKBs = $0 ? 2048 : nil }))
                            .toggleStyle(.switch).tint(Theme.accent).labelsHidden()
                    }
                    if let current = store.settings.speedLimitKBs {
                        VStack(alignment: .leading, spacing: 8) {
                            HStack {
                                Text("Limite").font(.system(size: 13))
                                Spacer()
                                Text("\(fmtBytes(Int64(current) * 1024))/s")
                                    .font(.system(size: 13, weight: .bold, design: .rounded)).foregroundStyle(Theme.info)
                                    .monospacedDigit()
                            }
                            Slider(value: Binding(
                                get: { Double(limits.firstIndex(where: { $0 >= current }) ?? limits.count - 1) },
                                set: { store.settings.speedLimitKBs = limits[Int($0.rounded())] }),
                                   in: 0...Double(limits.count - 1), step: 1)
                                .tint(Theme.accent)
                            HStack {
                                Text("256 Ko/s"); Spacer(); Text("100 Mo/s")
                            }
                            .font(.system(size: 10)).foregroundStyle(Theme.faint)
                        }
                        .padding(.top, 4)
                    }
                }

                SchedulerCard()

                SettingsCard(title: "Torrents", icon: "point.3.connected.trianglepath.dotted", tint: Theme.success) {
                    SettingRow("Partager après le téléchargement", "Renvoie des données aux autres pairs jusqu'à la limite choisie.") {
                        Toggle("", isOn: $store.settings.seedEnabled).toggleStyle(.switch).tint(Theme.accent).labelsHidden()
                    }
                    if store.settings.seedEnabled {
                        SettingRow("Jusqu'au ratio", "0 = sans limite") {
                            DecimalStepper(value: $store.settings.seedRatio)
                        }
                        SettingRow("Ou pendant (minutes)", "0 = sans limite") {
                            NumberField(value: $store.settings.seedMinutes, range: 0...10_080)
                        }
                    }
                    Divider().overlay(Theme.stroke)
                    SettingRow("Limite d'envoi", "Ko/s, 0 = illimité") {
                        NumberField(value: Binding(get: { store.settings.uploadLimitKBs ?? 0 },
                                                     set: { store.settings.uploadLimitKBs = $0 > 0 ? $0 : nil }),
                                      range: 0...102_400)
                    }
                    SettingRow("Pairs max par torrent") {
                        NumberField(value: $store.settings.maxPeers, range: 1...500)
                    }
                    Divider().overlay(Theme.stroke)
                    SettingRow("Port d'écoute", "Pris en compte au prochain lancement de Rafale.") {
                        NumberField(value: $store.settings.listenPort, range: 1024...65535)
                    }
                    SettingRow("DHT", "Trouver des pairs sans tracker.") {
                        Toggle("", isOn: $store.settings.dht).toggleStyle(.switch).tint(Theme.accent).labelsHidden()
                    }
                    SettingRow("Découverte locale (LPD)") {
                        Toggle("", isOn: $store.settings.lpd).toggleStyle(.switch).tint(Theme.accent).labelsHidden()
                    }
                    SettingRow("Échange de pairs (PeX)") {
                        Toggle("", isOn: $store.settings.pex).toggleStyle(.switch).tint(Theme.accent).labelsHidden()
                    }
                    SettingRow("Chiffrement obligatoire", "Refuse les pairs non chiffrés.") {
                        Toggle("", isOn: $store.settings.forceEncryption).toggleStyle(.switch).tint(Theme.accent).labelsHidden()
                    }
                    Divider().overlay(Theme.stroke)
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Trackers supplémentaires").font(.system(size: 13))
                        Text("Un par ligne, ajoutés à chaque torrent.").font(.system(size: 11)).foregroundStyle(Theme.muted)
                        TextEditor(text: $store.settings.extraTrackers)
                            .font(.system(size: 11, design: .monospaced)).scrollContentBackground(.hidden)
                            .padding(6).frame(height: 70)
                            .background(RoundedRectangle(cornerRadius: 8).fill(Theme.veil(0.05)))
                    }
                }

                SettingsCard(title: "Rangement", icon: "folder.fill", tint: Theme.warning) {
                    SettingRow("Ranger par type", "Chaque fichier terminé part dans un sous-dossier de son dossier.") {
                        Toggle("", isOn: $store.settings.organize).toggleStyle(.switch).tint(Theme.accent).labelsHidden()
                    }
                    if store.settings.organize {
                        FlowChips(items: Category.allCases.filter { $0 != .other })
                            .padding(.top, 6)
                    }
                }

                AfterDownloadCard()

                CloudSettingsCard()

                SiteRulesCard()

                SettingsCard(title: "Extension navigateur", icon: "puzzlepiece.extension.fill", tint: Theme.success) {
                    SettingRow("Connecteur", "Permet à ton navigateur (Chrome, Edge, Brave, Arc, Vivaldi, Opera…) d'envoyer ses téléchargements à Rafale.") {
                        Button("Réinstaller") { NativeHost.install() }.buttonStyle(SecondaryButtonStyle())
                    }
                    Divider().overlay(Theme.stroke)
                    SettingRow("Dossier de l'extension", "À charger via « Charger l'extension non empaquetée ».") {
                        Button("Afficher") {
                            if let d = NativeHost.extensionDir { NSWorkspace.shared.activateFileViewerSelecting([d]) }
                        }
                        .buttonStyle(SecondaryButtonStyle())
                    }
                }

                HStack {
                    Text("Rafale 1.0").foregroundStyle(Theme.muted)
                    Text("·").foregroundStyle(Theme.faint)
                    Text(aria2Version).foregroundStyle(Theme.faint)
                    Spacer()
                    Button("Ouvrir le dossier de données") {
                        NSWorkspace.shared.open(store.support)
                    }
                    .buttonStyle(.plain).foregroundStyle(Theme.accent)
                }
                .font(.system(size: 11))
                .padding(.horizontal, 4)
            }
            .padding(24)
        }
        .frame(width: 560, height: 720)
        .background(Backdrop())
        .foregroundStyle(Theme.text)
        .task { aria2Version = await Self.aria2Version() }
    }

    private static func aria2Version() async -> String {
        guard let bin = Aria2.binary else { return String(localized: "aria2 absent") }
        let p = Process(), out = Pipe()
        p.executableURL = URL(fileURLWithPath: bin)
        p.arguments = ["--version"]
        p.standardOutput = out
        guard (try? p.run()) != nil else { return "aria2" }
        p.waitUntilExit()
        let first = String(data: out.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8)?
            .split(separator: "\n").first.map(String.init) ?? "aria2"
        return first.replacingOccurrences(of: " version", with: "")
    }
}

struct SettingsCard<Content: View>: View {
    let title: LocalizedStringKey, icon: String, tint: Color
    @ViewBuilder let content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Image(systemName: icon).font(.system(size: 12, weight: .semibold)).foregroundStyle(tint)
                Text(title).font(.system(size: 13, weight: .semibold))
            }
            VStack(alignment: .leading, spacing: 12) { content }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Theme.surface))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Theme.stroke))
    }
}

struct SettingRow<Control: View>: View {
    let title: LocalizedStringKey, subtitle: LocalizedStringKey?
    @ViewBuilder let control: Control
    init(_ title: LocalizedStringKey, _ subtitle: LocalizedStringKey? = nil, @ViewBuilder control: () -> Control) {
        self.title = title; self.subtitle = subtitle; self.control = control()
    }
    var body: some View {
        HStack(alignment: .center, spacing: 16) {
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(.system(size: 13))
                if let subtitle {
                    Text(subtitle).font(.system(size: 11)).foregroundStyle(Theme.muted)
                        .lineLimit(2).truncationMode(.middle).fixedSize(horizontal: false, vertical: true)
                }
            }
            Spacer(minLength: 8)
            control
        }
    }
}

/// Compteur « − n + » compact.
struct NumberStepper: View {
    @Binding var value: Int
    let range: ClosedRange<Int>
    var label: String? = nil
    var body: some View {
        HStack(spacing: 0) {
            stepButton("minus", enabled: value > range.lowerBound) { value -= 1 }
            Text(label ?? "\(value)").font(.system(size: 13, weight: .bold, design: .rounded)).monospacedDigit()
                .frame(width: 34)
                .contentTransition(.numericText())
                .animation(.easeOut(duration: 0.15), value: value)
            stepButton("plus", enabled: value < range.upperBound) { value += 1 }
        }
        .padding(3)
        .background(Theme.field, in: Capsule())
        .overlay(Capsule().strokeBorder(Theme.stroke))
    }

    private func stepButton(_ icon: String, enabled: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon).font(.system(size: 10, weight: .bold))
                .frame(width: 24, height: 24)
                .background(Circle().fill(Theme.veil(enabled ? 0.08 : 0.03)))
                .foregroundStyle(enabled ? Theme.text : Theme.faint)
        }
        .buttonStyle(.plain).disabled(!enabled)
    }
}

/// Champ numérique pour les grandes valeurs (port, Ko/s, minutes), borné à la saisie.
struct NumberField: View {
    @Binding var value: Int
    let range: ClosedRange<Int>
    var body: some View {
        TextField("", value: Binding(get: { value }, set: { value = min(max($0, range.lowerBound), range.upperBound) }),
                  format: .number.grouping(.never))
            .textFieldStyle(.plain).multilineTextAlignment(.center)
            .font(.system(size: 13, weight: .bold, design: .rounded)).monospacedDigit()
            .frame(width: 80).padding(.vertical, 6)
            .background(Theme.field, in: Capsule())
            .overlay(Capsule().strokeBorder(Theme.stroke))
    }
}

/// Ratio par pas de 0,5.
struct DecimalStepper: View {
    @Binding var value: Double
    var body: some View {
        NumberStepper(value: Binding(get: { Int((value * 2).rounded()) }, set: { value = Double($0) / 2 }),
                      range: 0...40, label: value == 0 ? "∞" : value.formatted(.number.precision(.fractionLength(1))))
    }
}

/// Aperçu des sous-dossiers créés par le rangement.
struct FlowChips: View {
    let items: [Category]
    var body: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 140), spacing: 8)], alignment: .leading, spacing: 8) {
            ForEach(items) { c in
                HStack(spacing: 8) {
                    IconTile(category: c, size: 22)
                    Text(c.title).font(.system(size: 12))
                    Spacer(minLength: 0)
                }
                .padding(6)
                .background(Theme.field, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            }
        }
    }
}

/// Grille de vignettes de thèmes, « Automatique » en premier. Flèches pour changer, VoiceOver : un bouton par thème.
struct ThemePicker: View {
    @Binding var choice: String
    @FocusState private var focused: Bool
    private let ids = ["auto"] + Themes.all.map(\.id)
    private let cols = 4

    var body: some View {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10), count: cols), spacing: 10) {
            ForEach(ids, id: \.self) { id in
                ThemeTile(id: id, selected: choice == id, focused: focused && choice == id) { choice = id }
            }
        }
        .focusable().focused($focused).focusEffectDisabled()
        .onKeyPress(.leftArrow) { move(-1) }
        .onKeyPress(.rightArrow) { move(1) }
        .onKeyPress(.upArrow) { move(-cols) }
        .onKeyPress(.downArrow) { move(cols) }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text("Thème"))
    }

    private func move(_ d: Int) -> KeyPress.Result {
        let i = ids.firstIndex(of: choice) ?? 0
        choice = ids[min(max(i + d, 0), ids.count - 1)]
        return .handled
    }
}

struct ThemeTile: View {
    let id: String, selected: Bool, focused: Bool
    let action: () -> Void

    private var palette: Palette? { Themes.all.first { $0.id == id } }
    private var title: String { palette?.name ?? String(localized: "Automatique") }

    var body: some View {
        Button(action: action) {
            VStack(spacing: 6) {
                Group {
                    if let palette { ThemePreview(p: palette) } else {
                        // Automatique : moitié nuit, moitié clair
                        HStack(spacing: 0) {
                            ThemePreview(p: Themes.all.first { $0.id == "nuit" } ?? Themes.all[0])
                            ThemePreview(p: Themes.all.first { $0.id == "clair" } ?? Themes.all[0])
                        }
                    }
                }
                .frame(height: 54)
                .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: 9, style: .continuous)
                    .strokeBorder(selected ? Theme.accent : Theme.stroke, lineWidth: selected ? 2 : 1))
                .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .strokeBorder(focused ? Theme.accent.opacity(0.5) : .clear, lineWidth: 2).padding(-4))
                .overlay(alignment: .topTrailing) {
                    if selected {
                        Image(systemName: "checkmark.circle.fill").font(.system(size: 13, weight: .bold))
                            .symbolRenderingMode(.palette).foregroundStyle(Theme.onAccent, Theme.accent)
                            .padding(4)
                    }
                }
                Text(title).font(.system(size: 11, weight: selected ? .semibold : .regular))
                    .foregroundStyle(selected ? Theme.text : Theme.muted).lineLimit(1).minimumScaleFactor(0.8)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(title))
        .accessibilityHint(id == "auto" ? Text("Suit le mode clair ou sombre du système") : Text(""))
        .accessibilityAddTraits(selected ? [.isButton, .isSelected] : .isButton)
    }
}

/// Mini-aperçu : fond + carte de surface + barre en dégradé.
struct ThemePreview: View {
    let p: Palette
    var body: some View {
        ZStack(alignment: .topLeading) {
            p.bg
            RadialGradient(colors: [p.glow, p.glow.opacity(0)], center: .topLeading, startRadius: 0, endRadius: 70)
            VStack(alignment: .leading, spacing: 5) {
                Capsule().fill(p.text.opacity(0.8)).frame(width: 26, height: 4)
                Capsule().fill(p.text.opacity(0.12)).frame(height: 5)
                    .overlay(alignment: .leading) { Capsule().fill(p.flow).frame(width: 30, height: 5) }
            }
            .padding(7)
            .background(p.surface, in: RoundedRectangle(cornerRadius: 6, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 6, style: .continuous).strokeBorder(p.stroke))
            .padding(8)
        }
    }
}
