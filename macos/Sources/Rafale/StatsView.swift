import Charts
import SwiftUI

/// Statistiques calculées depuis l'historique des téléchargements terminés.
struct StatsView: View {
    @EnvironmentObject var store: Store
    @State private var days = 30
    @State private var byVolume = true
    @State private var hover: Date?

    private struct Day: Identifiable { let day: Date; var bytes: Int64 = 0; var count = 0; var id: Date { day } }
    private struct Slice: Identifiable { let cat: Category; var bytes: Int64 = 0; var count = 0; var id: Category { cat } }

    private var cal: Calendar { Calendar.current }
    private var start: Date { cal.date(byAdding: .day, value: -(days - 1), to: cal.startOfDay(for: Date()))! }
    private var items: [Finished] { store.history.filter { $0.date >= start } }

    private var series: [Day] {
        var map: [Date: Day] = [:]
        for f in items {
            let d = cal.startOfDay(for: f.date)
            map[d, default: Day(day: d)].bytes += f.size
            map[d, default: Day(day: d)].count += 1
        }
        return (0..<days).map { i in
            let d = cal.date(byAdding: .day, value: i, to: start)!
            return map[d] ?? Day(day: d)
        }
    }

    private var slices: [Slice] {
        var map: [Category: Slice] = [:]
        for f in items {
            let c = Category.of(f.name)
            map[c, default: Slice(cat: c)].bytes += f.size
            map[c, default: Slice(cat: c)].count += 1
        }
        return map.values.sorted { $0.bytes > $1.bytes }
    }

    var body: some View {
        let items = self.items, series = self.series, slices = self.slices
        let total = items.reduce(Int64(0)) { $0 + $1.size }
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack(spacing: 10) {
                    Segmented(options: [(7, "7 jours"), (30, "30 jours"), (90, "90 jours")], value: $days)
                    Spacer()
                    Segmented(options: [(true, "Volume"), (false, "Nombre")], value: $byVolume)
                }

                HStack(spacing: 10) {
                    StatTile(title: "Volume", value: fmtBytes(total), icon: "arrow.down.circle.fill", tint: Theme.cyan)
                    StatTile(title: "Fichiers", value: "\(items.count)", icon: "doc.on.doc.fill", tint: Theme.violet)
                    StatTile(title: "Moyenne par jour", value: fmtBytes(total / Int64(days)), icon: "calendar", tint: Theme.amber)
                    if let big = items.max(by: { $0.size < $1.size }) {
                        StatTile(title: "Plus gros fichier", value: fmtBytes(big.size), icon: "crown.fill", tint: Theme.green, note: big.name)
                    } else {
                        StatTile(title: "Plus gros fichier", value: "–", icon: "crown.fill", tint: Theme.green)
                    }
                }

                Panel(title: byVolume ? "Volume par jour" : "Téléchargements par jour") {
                    chart(series)
                        .frame(height: 220)
                        .overlay { if items.isEmpty { emptyNote } }
                }

                Panel(title: "Par type de fichier") {
                    if slices.isEmpty {
                        emptyNote.frame(maxWidth: .infinity, minHeight: 120)
                    } else {
                        HStack(alignment: .center, spacing: 24) {
                            donut(slices, total: total, count: items.count).frame(width: 180, height: 180)
                            VStack(spacing: 8) {
                                ForEach(slices) { s in legendRow(s, total: total, count: items.count) }
                            }
                        }
                    }
                }
                Text("Calculé depuis l'historique (500 derniers téléchargements terminés).")
                    .font(.system(size: 11)).foregroundStyle(Theme.faint)
            }
            .padding(.horizontal, 24).padding(.bottom, 20)
        }
    }

    private var emptyNote: some View {
        Text("Aucun téléchargement sur cette période").font(.system(size: 12)).foregroundStyle(Theme.muted)
    }

    private func value(_ d: Day) -> Double { byVolume ? Double(d.bytes) : Double(d.count) }
    private func label(_ v: Double) -> String { v == 0 ? "0" : byVolume ? fmtBytes(Int64(v)) : "\(Int(v))" }

    private func chart(_ series: [Day]) -> some View {
        let hovered = hover.flatMap { h in series.first { cal.isDate($0.day, inSameDayAs: h) } }
        return Chart {
            ForEach(series) { d in
                BarMark(x: .value("Jour", d.day, unit: .day), y: .value("Valeur", value(d)))
                    .foregroundStyle(LinearGradient(colors: [Theme.cyan, Theme.violet], startPoint: .top, endPoint: .bottom))
                    .cornerRadius(days > 30 ? 1.5 : 4)
                    .opacity(hovered == nil || hovered?.day == d.day ? 1 : 0.45)
            }
            if let h = hovered {
                RuleMark(x: .value("Jour", h.day, unit: .day))
                    .foregroundStyle(Color.white.opacity(0.12))
                    .annotation(position: .top, overflowResolution: .init(x: .fit(to: .chart), y: .disabled)) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(h.day.formatted(.dateTime.weekday(.wide).day().month(.wide)))
                                .font(.system(size: 11, weight: .semibold))
                            Text("\(fmtBytes(h.bytes))  ·  " + String(localized: "\(h.count) fichiers"))
                                .font(.system(size: 11)).foregroundStyle(Theme.muted).monospacedDigit()
                        }
                        .padding(8)
                        .background(Theme.sidebar, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 8, style: .continuous).strokeBorder(Theme.stroke))
                    }
            }
        }
        .chartXSelection(value: $hover)
        .chartXAxis {
            AxisMarks(values: .stride(by: .day, count: days == 7 ? 1 : days == 30 ? 5 : 15)) { _ in
                AxisGridLine().foregroundStyle(Theme.stroke)
                AxisValueLabel(format: days == 7 ? .dateTime.weekday(.abbreviated) : .dateTime.day().month(.abbreviated))
                    .foregroundStyle(Theme.faint)
            }
        }
        .chartYAxis {
            AxisMarks(position: .leading, values: .automatic(desiredCount: 4)) { v in
                AxisGridLine().foregroundStyle(Theme.stroke)
                AxisValueLabel { if let x = v.as(Double.self) { Text(label(x)) } }.foregroundStyle(Theme.faint)
            }
        }
    }

    private func share(_ s: Slice, total: Int64, count: Int) -> Double {
        byVolume ? (total > 0 ? Double(s.bytes) / Double(total) : 0) : (count > 0 ? Double(s.count) / Double(count) : 0)
    }

    private func donut(_ slices: [Slice], total: Int64, count: Int) -> some View {
        Chart(slices) { s in
            SectorMark(angle: .value("Part", byVolume ? Double(s.bytes) : Double(s.count)),
                       innerRadius: .ratio(0.64), angularInset: 1.5)
                .foregroundStyle(s.cat.color)
                .cornerRadius(3)
        }
        .chartLegend(.hidden)
        .chartBackground { _ in
            VStack(spacing: 2) {
                Text(byVolume ? fmtBytes(total) : "\(count)").font(.system(size: 17, weight: .bold, design: .rounded)).monospacedDigit()
                Text(byVolume ? "au total" : "fichiers").font(.system(size: 11)).foregroundStyle(Theme.muted)
            }
        }
    }

    private func legendRow(_ s: Slice, total: Int64, count: Int) -> some View {
        let p = share(s, total: total, count: count)
        return HStack(spacing: 10) {
            IconTile(category: s.cat, size: 24)
            VStack(alignment: .leading, spacing: 4) {
                HStack {
                    Text(s.cat.title).font(.system(size: 12, weight: .medium))
                    Spacer()
                    Text("\(fmtBytes(s.bytes))  ·  " + String(localized: "\(s.count) fichiers"))
                        .font(.system(size: 11)).foregroundStyle(Theme.muted).monospacedDigit()
                    Text(p.formatted(.percent.precision(.fractionLength(0))))
                        .font(.system(size: 11, weight: .semibold)).monospacedDigit().frame(width: 38, alignment: .trailing)
                }
                GeometryReader { g in
                    Capsule().fill(Color.white.opacity(0.06))
                        .overlay(alignment: .leading) { Capsule().fill(s.cat.color).frame(width: max(4, g.size.width * p)) }
                }
                .frame(height: 4)
            }
        }
    }
}

/// Carte de chiffre clé.
struct StatTile: View {
    let title: LocalizedStringKey, value: String, icon: String, tint: Color
    var note: String? = nil
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                Image(systemName: icon).font(.system(size: 11, weight: .semibold)).foregroundStyle(tint)
                Text(title).font(.system(size: 11, weight: .medium)).foregroundStyle(Theme.muted).lineLimit(1)
            }
            Text(value).font(.system(size: 22, weight: .bold, design: .rounded)).monospacedDigit().lineLimit(1)
                .minimumScaleFactor(0.7)
            Text(note ?? " ").font(.system(size: 10)).foregroundStyle(Theme.faint).lineLimit(1).truncationMode(.middle)
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 12, style: .continuous).fill(Theme.surface))
        .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).strokeBorder(Theme.stroke))
    }
}

struct Panel<Content: View>: View {
    let title: LocalizedStringKey
    @ViewBuilder let content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(title).font(.system(size: 13, weight: .semibold))
            content
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Theme.surface))
        .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Theme.stroke))
    }
}

/// Sélecteur segmenté aux couleurs de l'app.
struct Segmented<T: Hashable>: View {
    let options: [(T, LocalizedStringKey)]
    @Binding var value: T
    var body: some View {
        HStack(spacing: 2) {
            ForEach(options.indices, id: \.self) { i in
                let (v, t) = options[i]
                Button { withAnimation(.easeOut(duration: 0.15)) { value = v } } label: {
                    Text(t).font(.system(size: 12, weight: value == v ? .semibold : .regular))
                        .foregroundStyle(value == v ? Theme.text : Theme.muted)
                        .padding(.horizontal, 12).padding(.vertical, 5)
                        .background(value == v ? Theme.selected : .clear, in: Capsule())
                        .overlay(Capsule().strokeBorder(value == v ? Theme.violet.opacity(0.35) : .clear))
                        .contentShape(Capsule())
                }
                .buttonStyle(.plain)
            }
        }
        .padding(3)
        .background(Color.black.opacity(0.25), in: Capsule())
        .overlay(Capsule().strokeBorder(Theme.stroke))
    }
}
