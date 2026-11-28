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
                        .overlay(Image(systemName: "gearshape.fill").font(.system(size: 13, weight: .bold)).foregroundStyle(.white))
                        .frame(width: 30, height: 30)
                    Text("Réglages").font(.system(size: 22, weight: .bold))
                }
                .padding(.bottom, 2)

                SettingsCard(title: "Téléchargements", icon: "arrow.down.circle.fill", tint: Theme.cyan) {
                    SettingRow("Dossier par défaut", "\(store.settings.defaultDir.replacingOccurrences(of: NSHomeDirectory(), with: "~"))") {
                        Button("Changer…") {
                            if let d = chooseFolder(store.settings.defaultDir) { store.settings.defaultDir = d }
                        }
                        .buttonStyle(SecondaryButtonStyle())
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

                SettingsCard(title: "Vitesse", icon: "gauge.with.dots.needle.67percent", tint: Theme.violet) {
                    SettingRow("Limiter la vitesse", "S'applique à tous les téléchargements en cours.") {
                        Toggle("", isOn: Binding(
                            get: { store.settings.speedLimitKBs != nil },
                            set: { store.settings.speedLimitKBs = $0 ? 2048 : nil }))
                            .toggleStyle(.switch).tint(Theme.violet).labelsHidden()
                    }
                    if let current = store.settings.speedLimitKBs {
                        VStack(alignment: .leading, spacing: 8) {
                            HStack {
                                Text("Limite").font(.system(size: 13))
                                Spacer()
                                Text("\(fmtBytes(Int64(current) * 1024))/s")
                                    .font(.system(size: 13, weight: .bold, design: .rounded)).foregroundStyle(Theme.cyan)
                                    .monospacedDigit()
                            }
                            Slider(value: Binding(
                                get: { Double(limits.firstIndex(where: { $0 >= current }) ?? limits.count - 1) },
                                set: { store.settings.speedLimitKBs = limits[Int($0.rounded())] }),
                                   in: 0...Double(limits.count - 1), step: 1)
                                .tint(Theme.violet)
                            HStack {
                                Text("256 Ko/s"); Spacer(); Text("100 Mo/s")
                            }
                            .font(.system(size: 10)).foregroundStyle(Theme.faint)
                        }
                        .padding(.top, 4)
                    }
                }

                SettingsCard(title: "Torrents", icon: "point.3.connected.trianglepath.dotted", tint: Theme.green) {
                    SettingRow("Partager après le téléchargement", "Renvoie des données aux autres pairs jusqu'à la limite choisie.") {
                        Toggle("", isOn: $store.settings.seedEnabled).toggleStyle(.switch).tint(Theme.violet).labelsHidden()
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
                        Toggle("", isOn: $store.settings.dht).toggleStyle(.switch).tint(Theme.violet).labelsHidden()
                    }
                    SettingRow("Découverte locale (LPD)") {
                        Toggle("", isOn: $store.settings.lpd).toggleStyle(.switch).tint(Theme.violet).labelsHidden()
                    }
                    SettingRow("Échange de pairs (PeX)") {
                        Toggle("", isOn: $store.settings.pex).toggleStyle(.switch).tint(Theme.violet).labelsHidden()
                    }
                    SettingRow("Chiffrement obligatoire", "Refuse les pairs non chiffrés.") {
                        Toggle("", isOn: $store.settings.forceEncryption).toggleStyle(.switch).tint(Theme.violet).labelsHidden()
                    }
                    Divider().overlay(Theme.stroke)
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Trackers supplémentaires").font(.system(size: 13))
                        Text("Un par ligne, ajoutés à chaque torrent.").font(.system(size: 11)).foregroundStyle(Theme.muted)
                        TextEditor(text: $store.settings.extraTrackers)
                            .font(.system(size: 11, design: .monospaced)).scrollContentBackground(.hidden)
                            .padding(6).frame(height: 70)
                            .background(RoundedRectangle(cornerRadius: 8).fill(Color.white.opacity(0.05)))
                    }
                }

                SettingsCard(title: "Rangement", icon: "folder.fill", tint: Theme.amber) {
                    SettingRow("Ranger par type", "Chaque fichier terminé part dans un sous-dossier de son dossier.") {
                        Toggle("", isOn: $store.settings.organize).toggleStyle(.switch).tint(Theme.violet).labelsHidden()
                    }
                    if store.settings.organize {
                        FlowChips(items: Category.allCases.filter { $0 != .other })
                            .padding(.top, 6)
                    }
                }

                CloudSettingsCard()

                SettingsCard(title: "Extension navigateur", icon: "puzzlepiece.extension.fill", tint: Theme.green) {
                    SettingRow("Connecteur", "Permet à Brave / Chrome / Edge / Arc d'envoyer leurs téléchargements à Rafale.") {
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
                    .buttonStyle(.plain).foregroundStyle(Theme.violet)
                }
                .font(.system(size: 11))
                .padding(.horizontal, 4)
            }
            .padding(24)
        }
        .frame(width: 560, height: 720)
        .background(Backdrop())
        .foregroundStyle(Theme.text)
        .preferredColorScheme(.dark)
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
        .background(Color.black.opacity(0.25), in: Capsule())
        .overlay(Capsule().strokeBorder(Theme.stroke))
    }

    private func stepButton(_ icon: String, enabled: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon).font(.system(size: 10, weight: .bold))
                .frame(width: 24, height: 24)
                .background(Circle().fill(Color.white.opacity(enabled ? 0.08 : 0.03)))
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
            .background(Color.black.opacity(0.25), in: Capsule())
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
                .background(Color.black.opacity(0.2), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            }
        }
    }
}
