import SwiftUI

/// Sizes a card from its container, including sheets and resized windows.
/// Keeping previews bounded also leaves room for their surrounding information.
struct WalletCardLayout: Layout {
    static let aspectRatio: CGFloat = 27.0 / 17.0
    static let maximumWidth: CGFloat = 480

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = min(max(proposal.width ?? Self.maximumWidth, 1), Self.maximumWidth)
        return CGSize(width: width, height: width / Self.aspectRatio)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for subview in subviews {
            subview.place(at: bounds.origin, proposal: ProposedViewSize(bounds.size))
        }
    }
}

/// The wide pane and its card face subscribe independently to the same exact
/// key. The queue coalesces their decode and reuses an already ready result.
@MainActor
struct WalletCardHistoryCountScope<Content: View>: View {
    let card: SavedCardRecord
    let priority: Bool
    @ViewBuilder let content: (WalletCardHistoryCounts?) -> Content
    @ObservedObject private var queue = WalletCardHistoryQueue.shared
    @StateObject private var request = WalletCardHistoryRequest()
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        let input = WalletCardHistoryInput(card: card, environment: queue.environment)
        content(request.counts(for: input))
            .onAppear { queue.attach(request, input: input, priority: priority) }
            .onChange(of: input) { queue.change(request, input: $0, priority: priority) }
            .onChange(of: priority) { queue.change(request, input: input, priority: $0) }
            .onDisappear { queue.detach(request) }
            .onChange(of: scenePhase) { if $0 == .active { queue.refreshEnvironment() } }
    }
}

/// Keeps the latest result. Only opt-in views can retain an older result
/// while the same card refreshes; a different card never gets those rows.
struct SavedCardHistoryReader<Content: View>: View {
    let card: SavedCardRecord
    var isEnabled = true
    var retainsPrevious = false
    @ViewBuilder let content: (SavedCardHistorySnapshot?) -> Content
    @State private var loaded: SavedCardHistorySnapshot?
    @State private var requestID: UUID?

    var body: some View {
        let input = isEnabled ? SavedCardHistoryInput(card: card) : nil
        let shown = input.flatMap { requested in
            loaded.flatMap { $0.canDisplay(for: requested, retainingPrevious: retainsPrevious) ? $0 : nil }
        }
        content(shown)
            .task(id: input) { @MainActor in
                guard !Task.isCancelled, let input, loaded?.input != input else { return }
                let request = UUID()
                requestID = request
                guard let history = await input.load(), !Task.isCancelled, requestID == request else { return }
                loaded = SavedCardHistorySnapshot(input: input, history: history)
            }
    }
}

@MainActor
struct WalletCardView: View {
    private let cardCornerRadius: CGFloat = 22
    let card: SavedCardRecord
    @ObservedObject var store: CardWalletStore
    let isExpanded: Bool
    let cardHeight: CGFloat
    let visiblePartHeight: CGFloat
    let onVisibleTap: () -> Void
    let showDetails: () -> Void
    let showTransactions: () -> Void
    let showTransit: () -> Void
    /// The front card of the wide Cards stack. Only the title/balance element
    /// carries the selected trait, not each of the card's buttons.
    var isSelected: Bool = false
    var prioritizesHistory: Bool = false
    /// Only the fresh scan-result preview decodes its just-scanned card at once;
    /// saved cards (Cards, detail, Customize) use the shared off-main count worker.
    var immediateHistoryCounts: (() -> WalletCardHistoryCounts)? = nil
    @AppStorage("snDisplayMode") private var snDisplayMode = 0
    @State private var copied = false

    private var faceImage: UIImage? {
        guard card.finalIsUsingImage else { return nil }
        return store.loadFaceImage(fileName: card.faceImageFileName)
    }

    private var isPhotoFace: Bool { faceImage != nil && card.finalIsUsingImage }
    private var shouldShowTitle: Bool {
        !(isPhotoFace && card.finalHideTitle)
    }

    private var shouldShowSerialNumber: Bool {
        !card.finalHideSN
    }

    private var titleTextColor: Color { .white }
    private var balanceTextColor: Color { .white }

    var body: some View {
        if let immediateHistoryCounts {
            face { immediateHistoryCounts() }
        } else {
            WalletCardHistoryCountScope(card: card, priority: prioritizesHistory || isExpanded || isSelected) { counts in
                face { counts }
            }
        }
    }

    private func face(resolveCounts: @escaping () -> WalletCardHistoryCounts?) -> some View {
        GeometryReader { proxy in
            let width = proxy.size.width
            let dynamicRadius = width / 27.0
            
            ZStack(alignment: .topLeading) {
                RoundedRectangle(cornerRadius: dynamicRadius, style: .continuous)
                    .fill(card.colorFace())

                if let faceImage, card.finalIsUsingImage {
                    Image(uiImage: faceImage)
                        .resizable()
                        .scaledToFill()
                        .frame(width: width, height: proxy.size.height)
                        .clipShape(RoundedRectangle(cornerRadius: dynamicRadius, style: .continuous))
                }

                if let faceImage, isPhotoFace && card.finalFrostedHeader {
                    frostedHeader(faceImage, size: proxy.size, cornerRadius: dynamicRadius)
                } else if isPhotoFace && card.imageFaceEnhancer == .mask {
                    LinearGradient(
                        stops: [
                            .init(color: .black.opacity(0.58), location: 0),
                            .init(color: .black.opacity(0.34), location: 0.2),
                            .init(color: .black.opacity(0.1), location: 0.38),
                            .init(color: .clear, location: 0.56),
                            .init(color: .clear, location: 0.72),
                            .init(color: .black.opacity(0.22), location: 1)
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                    .clipShape(RoundedRectangle(cornerRadius: dynamicRadius, style: .continuous))
                    .allowsHitTesting(false)
                }

                RoundedRectangle(cornerRadius: dynamicRadius, style: .continuous)
                    .strokeBorder(Color.white.opacity(0.16), lineWidth: 1)

                VStack(alignment: .leading, spacing: 0) {
                    // Two compact rows so a stacked card's visible strip shows
                    // name, balance, number and scan date without clipping.
                    VStack(alignment: .leading, spacing: 3) {
                        HStack(alignment: .firstTextBaseline, spacing: 8) {
                            if card.markerSystemName != nil || card.markerText != nil {
                                markerBadge
                                    .alignmentGuide(.firstTextBaseline) { $0[VerticalAlignment.center] + 6 }
                            }
                            borderedCardText(
                                shouldShowTitle ? card.localizedDisplayTitle : "",
                                font: .title3.weight(.semibold),
                                foregroundColor: titleTextColor,
                                lineLimit: 1,
                                minimumScaleFactor: 0.8
                            )
                            Spacer(minLength: 8)
                            borderedCardText(
                                Localizer.localize(card.visibleBalance),
                                font: card.hasNoStoredBalance
                                    ? .system(size: 20, weight: .semibold, design: .rounded)
                                    : .system(size: 26, weight: .bold, design: .rounded),
                                foregroundColor: balanceTextColor.opacity(card.hasNoStoredBalance ? 0.82 : 1),
                                lineLimit: 1,
                                minimumScaleFactor: 0.7
                            )
                            .monospacedDigit()
                            // The selected card's identity element also reads the CNY balance below.
                            .accessibilityLabel(Text(Localizer.localize(card.visibleBalance)
                                + (isSelected ? yuanBalance.map { ", " + Localizer.localize("CNY Balance") + " " + $0 } ?? "" : "")))
                            .layoutPriority(1)
                        }
                        .modifier(SelectedCardIdentity(isSelected: isSelected))

                        HStack(alignment: .firstTextBaseline, spacing: 8) {
                            if shouldShowSerialNumber {
                                let snText = card.privacyFormattedSerialNumber(mode: snDisplayMode)
                                if !snText.isEmpty {
                                    Button {
                                        UIPasteboard.general.string = card.identifierValue
                                        UIImpactFeedbackGenerator(style: .light).impactOccurred()
                                        withAnimation(.spring(response: 0.3, dampingFraction: 0.6)) { copied = true }
                                        DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { withAnimation { copied = false } }
                                    } label: {
                                        HStack(spacing: 4) {
                                            borderedCardText(
                                                snText,
                                                font: .caption.weight(.medium).monospacedDigit(),
                                                foregroundColor: titleTextColor.opacity(0.82),
                                                lineLimit: 1,
                                                minimumScaleFactor: 0.75
                                            )
                                            if copied {
                                                Image(systemName: "checkmark")
                                                    .font(.system(size: 10, weight: .bold))
                                                    .foregroundStyle(.white)
                                                    .transition(.scale.combined(with: .opacity))
                                            }
                                        }
                                    }
                                    .buttonStyle(.plain)
                                    .accessibilityLabel(Text("Copy card number"))
                                }
                            }
                            Spacer(minLength: 8)
                            if let yuanBalance {
                                // An Octopus – China T-Union card's second balance, under the HKD one.
                                borderedCardText(
                                    yuanBalance,
                                    font: .system(size: 15, weight: .semibold, design: .rounded),
                                    foregroundColor: titleTextColor.opacity(0.9),
                                    lineLimit: 1,
                                    minimumScaleFactor: 0.75
                                )
                                .monospacedDigit()
                                .accessibilityLabel(Text(Localizer.localize("CNY Balance") + ", " + yuanBalance))
                                .accessibilityHidden(isSelected)
                            } else {
                                scanDateText
                            }
                        }

                        if yuanBalance != nil {
                            HStack(spacing: 0) {
                                Spacer(minLength: 8)
                                scanDateText
                            }
                        }
                    }

                    Spacer()

                    let counts = resolveCounts()
                    HStack(alignment: .bottom) {
                        HStack(spacing: 8) {
                            if let transactionCount = counts?.transactions, transactionCount > 0 {
                                historyButton(
                                    systemImage: "list.bullet",
                                    count: transactionCount,
                                    label: transactionCount == 1 ? String(localized: "1 Transaction") : String(localized: "\(transactionCount) Transactions"),
                                    action: showTransactions
                                )
                            }
                            if let transitCount = counts?.transit, transitCount > 0 {
                                historyButton(
                                    systemImage: "tram.fill",
                                    count: transitCount,
                                    label: transitCount == 1 ? String(localized: "1 Ride") : String(localized: "\(transitCount) Rides"),
                                    action: showTransit
                                )
                            }
                        }

                        Spacer()

                        Button(action: showDetails) {
                            Image(systemName: "chevron.right")
                                .font(.headline.weight(.semibold))
                                .foregroundStyle(titleTextColor)
                                .frame(width: 40, height: 40)
                                .background((isPhotoFace ? Color.black.opacity(0.28) : Color.white.opacity(0.14)), in: Circle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("Show Details")
                    }
                }
                .padding(.top, 12)
                .padding(.horizontal, 18)
                .padding(.bottom, 16)

                if visiblePartHeight > 0 && !isExpanded {
                    Rectangle()
                        .fill(Color.clear)
                        .frame(height: visiblePartHeight)
                        .contentShape(Rectangle())
                        .onTapGesture(perform: onVisibleTap)
                }
            }
            .contentShape(Rectangle())
            .onTapGesture {
                if isExpanded {
                    // Tap on expanded card background should trigger onVisibleTap?
                    // Optional: onVisibleTap()
                } else {
                    onVisibleTap()
                }
            }
        }
        .frame(height: cardHeight)

    }

    private func historyButton(systemImage: String, count: Int, label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 5) {
                Image(systemName: systemImage)
                Text(isExpanded ? label : "\(count)")
                    .monospacedDigit()
            }
            .font(.system(size: isExpanded ? 12 : 10, weight: .semibold, design: .rounded))
            .padding(.horizontal, isExpanded ? 11 : 8).padding(.vertical, isExpanded ? 8 : 6)
            .foregroundStyle(.white)
            .background(.black.opacity(isPhotoFace ? 0.34 : 0.22), in: Capsule())
            .overlay(Capsule().strokeBorder(.white.opacity(0.14), lineWidth: 0.5))
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Localizer.localize(label))
    }

    /// Blurs and darkens the top strip of a card design so the name, number and
    /// balance never sit on top of the artwork's own logos. The strip matches the
    /// part of a card that stays visible when cards are stacked.
    private func frostedHeader(_ image: UIImage, size: CGSize, cornerRadius: CGFloat) -> some View {
        let height = max(size.height, 1)
        func at(_ points: CGFloat) -> CGFloat { min(max(points / height, 0), 1) }
        let shape = RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
        return ZStack {
            Image(uiImage: image)
                .resizable()
                .scaledToFill()
                .frame(width: size.width, height: size.height)
                .blur(radius: 14, opaque: true)
                .mask(
                    LinearGradient(
                        stops: [
                            .init(color: .black, location: 0),
                            .init(color: .black, location: at(50)),
                            .init(color: .clear, location: at(80))
                        ],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                )
            LinearGradient(
                stops: [
                    .init(color: .black.opacity(0.46), location: 0),
                    .init(color: .black.opacity(0.34), location: at(52)),
                    .init(color: .clear, location: at(82)),
                    .init(color: .clear, location: max(at(82), at(height - 60))),
                    .init(color: .black.opacity(0.22), location: 1)
                ],
                startPoint: .top,
                endPoint: .bottom
            )
        }
        .frame(width: size.width, height: size.height)
        .clipShape(shape)
        .allowsHitTesting(false)
    }

    @ViewBuilder
    private var markerBadge: some View {
        ZStack {
            markerBackground(color: card.markerColor.color, size: 28)
            
            Group {
                if let markerSystemName = card.markerSystemName {
                    Image(systemName: markerSystemName)
                        .font(.system(size: 14, weight: .bold))
                } else if let markerText = card.markerText {
                    Text(markerText)
                        .font(.system(size: 12, weight: .bold, design: .rounded))
                }
            }
            .foregroundStyle(card.markerOuterColor.color)
        }
        .frame(width: 28, height: 28)
    }

    @ViewBuilder
    private func markerBackground(color: Color, size: CGFloat) -> some View {
        if card.markerShape == .circle { Circle().fill(color).frame(width: size, height: size) }
        else { RoundedRectangle(cornerRadius: size * 0.26, style: .continuous).fill(color).frame(width: size, height: size) }
    }

    /// Set only for an Octopus – China T-Union card whose yuan balance was read with its HKD balance.
    private var yuanBalance: String? {
        DualCurrencyBalance(applications: card.applications)?.yuanBalance
    }

    @ViewBuilder
    private var scanDateText: some View {
        let dateText = KSX6924DateFormatting.formatRawDateForDisplay(card.scannedAt, includeTime: false)
        if !dateText.isEmpty && dateText != "Unknown" {
            borderedCardText(
                dateText,
                font: .caption2.weight(.semibold).monospacedDigit(),
                foregroundColor: titleTextColor.opacity(0.72),
                lineLimit: 1
            )
            .accessibilityLabel(Text("Scanned \(dateText)"))
        }
    }

    @ViewBuilder
    private func borderedCardText(_ text: String, font: Font, foregroundColor: Color, lineLimit: Int? = nil, minimumScaleFactor: CGFloat? = nil) -> some View {
        Text(text).font(font).foregroundStyle(foregroundColor).lineLimit(lineLimit).minimumScaleFactor(minimumScaleFactor ?? 1)
            .shadow(
                color: isPhotoFace && card.imageFaceEnhancer == .border ? .black.opacity(0.8) : .clear,
                radius: isPhotoFace && card.imageFaceEnhancer == .border ? 4 : 0,
                x: 0,
                y: 1.5
            )
    }
}

/// Makes a selected card's title and balance one accessibility element with the
/// selected trait. Unselected cards keep their existing separate elements.
private struct SelectedCardIdentity: ViewModifier {
    let isSelected: Bool

    @ViewBuilder
    func body(content: Content) -> some View {
        if isSelected {
            content
                .accessibilityElement(children: .combine)
                .accessibilityAddTraits(.isSelected)
        } else {
            content
        }
    }
}

extension SavedCardRecord {
    /// The gradient a card shows when it has no photo face.
    func colorFace(design: SavedCardDesign? = nil) -> LinearGradient {
        switch design ?? self.design {
        case .classic:
            return LinearGradient(colors: [color.color, color.darkerColor, .black], startPoint: .topLeading, endPoint: .bottomTrailing)
        case .sunrise:
            return LinearGradient(stops: [.init(color: color.color, location: 0), .init(color: color.color.opacity(0.92), location: 0.28), .init(color: .orange.opacity(0.9), location: 0.72), .init(color: color.darkerColor, location: 1)], startPoint: .topLeading, endPoint: .bottomTrailing)
        }
    }
}

extension SavedCardRecord {
    var localizedDisplayTitle: String {
        if let customTitle, !customTitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return displayTitle
        }
        return Localizer.localize(displayTitle)
    }
}
