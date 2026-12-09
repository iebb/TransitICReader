import SwiftUI
import UIKit

// Copy specific to the iOS Rail Passport; the shared Localizable table
// continues to drive Android and common controls such as Done and Try Again.
enum RailPassportCopy {
    static var title: Text { Text("Rail Passport", tableName: "RailPassport") }
}

@MainActor
struct RailPassportView: View {
    /// Ships in the iOS app from 2.9.0 on devices and the Simulator. The Mac
    /// Catalyst build keeps the 2.8 Cities screen until a Mac release is scoped.
    static var isAvailable: Bool {
        #if targetEnvironment(macCatalyst)
        false
        #else
        true
        #endif
    }

    @ObservedObject var store: RailPassportStore

    @Environment(\.dismiss) private var dismiss
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.locale) private var locale
    @AccessibilityFocusState private var focusedStamp: RailPassportStamp?
    @State private var path: [RailPassportStamp] = []
    @State private var lastOpenedStamp: RailPassportStamp?

    private var palette: PassportPalette {
        PassportPalette(isDark: colorScheme == .dark, increasedContrast: contrast == .increased)
    }

    private var visibleStamps: [RailPassportStamp] {
        if case .ready = store.snapshot.phase { return RailPassportStamp.allCases }
        return RailPassportStamp.allCases.filter { store.snapshot.earned.contains($0) }
    }

    var body: some View {
        NavigationStack(path: $path) {
            passportPage {
                VStack(alignment: .leading, spacing: 20) {
                    Text("Collect stamps from rides saved in CardBal.", tableName: "RailPassport")
                        .font(.body)
                        .foregroundStyle(palette.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                    passportNotice
                    if !visibleStamps.isEmpty {
                        collection
                    }
                }
            }
            .navigationTitle(RailPassportCopy.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { doneToolbar }
            .navigationDestination(for: RailPassportStamp.self) { stamp in
                passportPage {
                    PassportStampDetail(stamp: stamp, earned: store.snapshot.earned.contains(stamp),
                                        status: status(for: stamp), palette: palette)
                }
                .navigationTitle(stamp.title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { doneToolbar }
            }
            .onChange(of: path) { newPath in
                if let stamp = newPath.last { lastOpenedStamp = stamp }
            }
            .task(id: path.isEmpty) {
                guard path.isEmpty, let stamp = lastOpenedStamp else { return }
                await Task.yield()
                guard !Task.isCancelled else { return }
                focusedStamp = stamp
                lastOpenedStamp = nil
            }
        }
        .tint(palette.accent)
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
        .modifier(PassportSheetSizing(accessibilitySize: dynamicTypeSize.isAccessibilitySize))
    }

    private var doneToolbar: some ToolbarContent {
        ToolbarItem(placement: .confirmationAction) {
            Button("Done") { dismiss() }
                .accessibilityIdentifier("rail-passport-done")
        }
    }

    private func passportPage<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        ScrollView {
            content()
                .frame(maxWidth: 560, alignment: .leading)
                .padding(.horizontal, 20)
                .padding(.top, 20)
                .padding(.bottom, 24)
                .frame(maxWidth: .infinity, alignment: .top)
        }
        .background(palette.page.ignoresSafeArea())
        .toolbarBackground(palette.page, for: .navigationBar)
        .toolbarBackground(.visible, for: .navigationBar)
    }

    @ViewBuilder
    private var passportNotice: some View {
        switch store.snapshot.phase {
        case .checking:
            ProgressView {
                Text("Checking saved rides…", tableName: "RailPassport")
                    .foregroundStyle(palette.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            // One stop that reads only the label, not the indeterminate value.
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(Text("Checking saved rides…", tableName: "RailPassport"))
        case .ready:
            if store.snapshot.hasEligibleRide == false && store.snapshot.earned.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    Text("No stamps yet", tableName: "RailPassport")
                        .font(.headline)
                        .foregroundStyle(palette.primary)
                        .accessibilityAddTraits(.isHeader)
                    Text("Stamps count saved rides that CardBal can match to supported places. Some rides may not count.",
                         tableName: "RailPassport")
                        .font(.body)
                        .foregroundStyle(palette.secondary)
                }
                .fixedSize(horizontal: false, vertical: true)
                .modifier(PassportCardSurface(palette: palette))
            }
        case .failed:
            VStack(alignment: .leading, spacing: 8) {
                Text("Couldn’t check saved rides", tableName: "RailPassport")
                    .font(.headline)
                    .foregroundStyle(palette.primary)
                    .accessibilityAddTraits(.isHeader)
                Button { store.retry() } label: {
                    Text("Try Again")
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(minHeight: 44)
                }
                .buttonStyle(.bordered)
            }
            .fixedSize(horizontal: false, vertical: true)
            .modifier(PassportCardSurface(palette: palette))
        }
    }

    @ViewBuilder
    private var collection: some View {
        if dynamicTypeSize >= .xxLarge || visibleStamps.count == 1 {
            grid(columns: 1)
        } else {
            ViewThatFits(in: .horizontal) {
                ZStack(alignment: .topLeading) {
                    columnSizingProbe.frame(height: 0)
                    grid(columns: 2)
                }
                grid(columns: 1)
            }
        }
    }

    // Let exceptionally long stamp names enlarge the horizontal fit proposal.
    // Only the probe's intrinsic width matters; it is never displayed or read.
    private var columnSizingProbe: some View {
        HStack(spacing: 12) {
            ForEach(0..<2) { _ in
                VStack {
                    ForEach(visibleStamps) { stamp in
                        stamp.title
                            .font(.headline)
                            .fixedSize()
                            .padding(.horizontal, 14)
                    }
                }
                .frame(minWidth: 156)
            }
        }
        .fixedSize(horizontal: true, vertical: false)
        .hidden()
        .accessibilityHidden(true)
    }

    private func grid(columns: Int) -> some View {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 12, alignment: .topLeading), count: columns),
                  alignment: .leading, spacing: 12) {
            ForEach(visibleStamps) { stamp in
                let earned = store.snapshot.earned.contains(stamp)
                if let status = status(for: stamp) {
                    NavigationLink(value: stamp) {
                        VStack(alignment: .leading, spacing: 8) {
                            PassportStampInk(stamp: stamp, earned: earned, size: 64, palette: palette)
                            VStack(alignment: .leading, spacing: 4) {
                                stamp.title
                                    .font(.headline)
                                    .foregroundStyle(palette.primary)
                                PassportStatus(text: status, earned: earned, palette: palette)
                            }
                            .fixedSize(horizontal: false, vertical: true)
                        }
                        .frame(minHeight: 44, alignment: .leading)
                        .modifier(PassportCardSurface(palette: palette))
                        .contentShape(RoundedRectangle(cornerRadius: 18))
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(stamp.title)
                    .accessibilityValue(status)
                    .accessibilityFocused($focusedStamp, equals: stamp)
                    .accessibilityIdentifier("rail-passport-stamp-\(stamp.id)")
                }
            }
        }
    }

    private func status(for stamp: RailPassportStamp) -> Text? {
        if store.snapshot.earned.contains(stamp) {
            return Text("Earned", tableName: "RailPassport")
        }
        guard let count = store.snapshot.count(for: stamp) else { return nil }
        if stamp == .firstRide {
            return Text("Not yet earned", tableName: "RailPassport")
        }
        let current = count.formatted(.number.locale(locale))
        let goal = stamp.threshold.formatted(.number.locale(locale))
        // Each denominator is plural (3 or 10). The complete translated pattern
        // handles word order and units without inferring coverage from a count.
        if stamp == .threeCountries {
            return stamp.threshold == 1
                ? Text("\(current) of \(goal) country", tableName: "RailPassport")
                : Text("\(current) of \(goal) countries", tableName: "RailPassport")
        }
        return stamp.threshold == 1
            ? Text("\(current) of \(goal) city", tableName: "RailPassport")
            : Text("\(current) of \(goal) cities", tableName: "RailPassport")
    }
}

private struct PassportStampDetail: View {
    let stamp: RailPassportStamp
    let earned: Bool
    let status: Text?
    let palette: PassportPalette

    @AccessibilityFocusState private var headingFocused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 24) {
            VStack(alignment: .leading, spacing: 8) {
                PassportStampInk(stamp: stamp, earned: earned, size: 108, palette: palette)
                stamp.title
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(palette.primary)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityFocused($headingFocused)
                    .accessibilityIdentifier("rail-passport-detail-title")
                if let status {
                    PassportStatus(text: status, earned: earned, palette: palette)
                }
            }
            // Earned: only the after-earning sentence, 24 pt below the status.
            // The before-earning rule belongs to stamps still to earn.
            if earned {
                stamp.earnedDescription
                    .font(.body)
                    .foregroundStyle(palette.secondary)
                    .accessibilityIdentifier("rail-passport-detail-earned")
            } else {
                VStack(alignment: .leading, spacing: 8) {
                    Text("What counts", tableName: "RailPassport")
                        .font(.headline)
                        .foregroundStyle(palette.primary)
                        .accessibilityAddTraits(.isHeader)
                    stamp.rule
                        .font(.body)
                        .foregroundStyle(palette.secondary)
                }
            }
        }
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: .infinity, alignment: .leading)
        .task {
            await Task.yield()
            guard !Task.isCancelled else { return }
            headingFocused = true
        }
    }
}

private struct PassportStatus: View {
    let text: Text
    let earned: Bool
    let palette: PassportPalette

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 6) {
            if earned {
                Image(systemName: "checkmark.circle.fill")
                    .foregroundStyle(palette.accent)
                    .accessibilityHidden(true)
            }
            text.foregroundStyle(palette.secondary)
        }
        .font(.subheadline)
    }
}

private struct PassportStampInk: View {
    let stamp: RailPassportStamp
    let earned: Bool
    let size: CGFloat
    let palette: PassportPalette

    var body: some View {
        Image(stamp.assetName)
            .renderingMode(.template)
            .resizable()
            .aspectRatio(1, contentMode: .fit)
            .frame(maxWidth: size, maxHeight: size, alignment: .leading)
            .foregroundStyle(palette.ink.opacity(earned || palette.increasedContrast ? 1 : 0.62))
            .accessibilityHidden(true)
    }
}

/// iPad: at accessibility text sizes the Passport is a page-size sheet, so
/// several stamps fit before scrolling; standard sizes keep the form sheet.
/// The content column stays capped at 560 pt either way. iPhone sheets are
/// full width at every size, and iOS 16–17 keep the system sheet.
private struct PassportSheetSizing: ViewModifier {
    let accessibilitySize: Bool

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            if accessibilitySize {
                content.presentationSizing(.page)
            } else {
                content.presentationSizing(.form)
            }
        } else {
            content
        }
    }
}

private struct PassportCardSurface: ViewModifier {
    let palette: PassportPalette

    func body(content: Content) -> some View {
        content
            .padding(14)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(palette.card, in: RoundedRectangle(cornerRadius: 18))
            .overlay {
                RoundedRectangle(cornerRadius: 18).strokeBorder(palette.outline, lineWidth: 1)
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
            }
    }
}

private struct PassportPalette {
    let isDark: Bool
    let increasedContrast: Bool

    var page: Color { color(0xFAF7EE, 0x111620) }
    var card: Color { color(0xFFFDF7, 0x1B2532) }
    var primary: Color { color(0x132739, 0xF4F1E7) }
    var secondary: Color { increasedContrast ? primary : color(0x516171, 0xB6C4D0) }
    var accent: Color { color(0x005AC1, 0x6CC7DA) }
    var ink: Color { color(0x173F62, 0xABC9EA) }
    var outline: Color { increasedContrast ? secondary : color(0x838075, 0x65778A) }

    private func color(_ light: UInt32, _ dark: UInt32) -> Color {
        let rgb = isDark ? dark : light
        return Color(red: Double((rgb >> 16) & 255) / 255,
                     green: Double((rgb >> 8) & 255) / 255,
                     blue: Double(rgb & 255) / 255)
    }
}

private extension RailPassportStamp {
    var title: Text {
        switch self {
        case .firstRide: return Text("First Ride", tableName: "RailPassport")
        case .cityHopper: return Text("City Hopper", tableName: "RailPassport")
        case .cityCollector: return Text("City Collector", tableName: "RailPassport")
        case .threeCountries: return Text("Three Countries", tableName: "RailPassport")
        }
    }

    var rule: Text {
        switch self {
        case .firstRide: return Text("Save a ride that CardBal can match to a supported place.", tableName: "RailPassport")
        case .cityHopper: return Text("Record rides in 3 different cities.", tableName: "RailPassport")
        case .cityCollector: return Text("Record rides in 10 different cities.", tableName: "RailPassport")
        case .threeCountries: return Text("Record rides in 3 different countries.", tableName: "RailPassport")
        }
    }

    var earnedDescription: Text {
        switch self {
        case .firstRide: return Text("Your first matched ride was recorded in CardBal.", tableName: "RailPassport")
        case .cityHopper: return Text("You recorded rides in 3 different cities.", tableName: "RailPassport")
        case .cityCollector: return Text("You recorded rides in 10 different cities.", tableName: "RailPassport")
        case .threeCountries: return Text("You recorded rides in 3 different countries.", tableName: "RailPassport")
        }
    }

    var assetName: String {
        switch self {
        case .firstRide: return "rail-passport-first-ride"
        case .cityHopper: return "rail-passport-city-hopper"
        case .cityCollector: return "rail-passport-city-collector"
        case .threeCountries: return "rail-passport-three-countries"
        }
    }
}
