import SwiftUI
import MapKit
import SQLite3

private let allCardsSelection = "__all_cards__"

// MARK: - Bottom Panel State

private enum MapBottomPanel: Equatable {
    case collapsed          // Only stats bar visible
    case routes             // Stats bar + route cards
    case records            // Stats bar + visible records
    case station(String)    // Stats bar + station detail (by point ID)
}

@MainActor
struct RideMapView: View {
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    @ObservedObject var store: CardWalletStore
    let initialCardID: String?
    let showsCardPicker: Bool

    @State private var selectedCardID: String
    @State private var region = MKCoordinateRegion(center: CLLocationCoordinate2D(latitude: 35.6812, longitude: 139.7671), span: MKCoordinateSpan(latitudeDelta: 8, longitudeDelta: 8))
    @State private var cameraState = RideMapCameraState()
    @State private var regionCommandRevision = 0
    @State private var screenData = RideMapScreenData.empty
    @State private var highlightedRouteID: RideMapRoute.ID?
    @State private var selectedPointID: String?
    @State private var bottomPanel: MapBottomPanel = .collapsed
    @State private var selectedTransaction: RideMapTransactionSelection?
    @State private var loadError: String?
    @State private var faceImages: [String: UIImage] = [:]
    @State private var loadedRequest: RideMapLoadKey?
    @State private var mappability: RideMapMappability?
    @State private var reloadGate = RideMapReloadGate<RideMapLoadResult>()

    init(store: CardWalletStore, initialCardID: String?, showsCardPicker: Bool) {
        self.store = store
        self.initialCardID = initialCardID
        self.showsCardPicker = showsCardPicker
        _selectedCardID = State(initialValue: initialCardID ?? allCardsSelection)
    }

    private var loadKey: RideMapLoadKey {
        RideMapLoadKey(cardID: selectedCardID, revision: store.mapDataRevision)
    }

    var body: some View {
        let request = loadKey
        Group {
            if !screenData.routes.isEmpty || !screenData.points.isEmpty {
                mapContent
            } else if loadedRequest != request {
                ProgressView(String(localized: "Loading map…"))
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if let loadError {
                RideMapPlaceholderView(
                    title: String(localized: "Map Unavailable"),
                    message: loadError
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                RideMapPlaceholderView(
                    title: String(localized: "No Mappable Trips"),
                    message: String(localized: "This card does not have enough station data to draw routes yet.")
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .navigationBarTitleDisplayMode(.inline)
        .task(id: request) {
            await reload(request)
        }
        .sheet(item: $selectedTransaction) { selection in
            TransactionDetailView(tx: selection.transaction, cardFamily: selection.cardFamily)
        }
        .onChange(of: selectedPointID) { pointID in
            if let pointID {
                withAnimation(.easeInOut(duration: 0.25)) {
                    bottomPanel = .station(pointID)
                }
            } else if case .station = bottomPanel {
                withAnimation(.easeInOut(duration: 0.25)) {
                    bottomPanel = .collapsed
                }
            }
        }
    }

    // MARK: - Map Content

    private var mapContent: some View {
        GeometryReader { viewport in
            let panelWidth = min(300, max(240, viewport.size.width - 320))
            let usesCompanion = horizontalSizeClass == .regular
                && !dynamicTypeSize.isAccessibilitySize
                && viewport.size.width - panelWidth >= 320
                && viewport.size.height >= 220

            // The screen's data, selection, panel and region remain owned by
            // RideMapView, not by either presentation of its controls.
            if usesCompanion {
                // Older SDKs cannot type-check the iOS 27.1 arrangement API.
                #if compiler(>=6.4)
                if #available(iOS 27.1, *) {
                    ArrangementView {
                        companionPanel
                            .splitArrangementLayoutSize(
                                minWidth: 240, idealWidth: 300, maxWidth: 340,
                                minHeight: 100, idealHeight: 200, maxHeight: 300
                            )
                    } secondary: {
                        rideMap
                            .splitArrangementLayoutSize(
                                minWidth: 320, idealWidth: viewport.size.width - panelWidth,
                                minHeight: 160, idealHeight: max(160, viewport.size.height - 200)
                            )
                            .layoutPriority(1)
                    }
                    .arrangementViewStyle(.split)
                } else {
                    companionStack(panelWidth: panelWidth)
                }
                #else
                companionStack(panelWidth: panelWidth)
                #endif
            } else {
                compactMap
            }
        }
    }

    /// Panel beside the map before iOS 27.1, or when built with an older SDK.
    private func companionStack(panelWidth: CGFloat) -> some View {
        HStack(spacing: 0) {
            companionPanel
                .frame(width: panelWidth)
            rideMap
                .layoutPriority(1)
        }
    }

    private var rideMap: some View {
        RideMapRepresentable(
            region: $region,
            cameraState: cameraState,
            regionCommandRevision: $regionCommandRevision,
            selectedPointID: $selectedPointID,
            points: screenData.points,
            routes: screenData.routes,
            highlightedRouteID: highlightedRouteID
        )
    }

    @ViewBuilder
    private var compactMap: some View {
        if #available(iOS 26.0, *) {
            rideMap
                .safeAreaBar(edge: .top, spacing: 0) { cardPickerBar }
                .safeAreaBar(edge: .bottom, spacing: 0) {
                    bottomPanelView.background(.ultraThinMaterial)
                }
        } else {
            rideMap
                .safeAreaInset(edge: .top, spacing: 0) { cardPickerBar }
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    bottomPanelView.background(.ultraThinMaterial)
                }
        }
    }

    private var companionPanel: some View {
        ScrollView {
            VStack(spacing: 0) {
                cardPickerBar
                bottomPanelView
            }
        }
        .background(.ultraThinMaterial)
    }

    // MARK: - Card Picker (In-View Cards)

    private static let cardChipHeight: CGFloat = 28
    private static let cardChipWidth: CGFloat = cardChipHeight * (27.0 / 17.0)

    /// Card IDs visible in the current map scope (matches the Cards stat count).
    private var inViewCardIDs: Set<String> {
        Set(scopedRoutes.map(\.cardID) + scopedPoints.flatMap { $0.hits.map(\.cardID) })
    }

    /// Cards currently visible on the map, ordered by the store's card order.
    private var inViewCards: [SavedCardRecord] {
        let ids = inViewCardIDs
        return store.cards.filter { ids.contains($0.id) }
    }

    private var cardPickerBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                if showsCardPicker {
                    cardPickerChip(
                        isAllCards: true,
                        card: nil,
                        isSelected: selectedCardID == allCardsSelection
                    ) {
                        selectedCardID = allCardsSelection
                    }
                }

                ForEach(inViewCards) { card in
                    cardPickerChip(
                        isAllCards: false,
                        card: card,
                        isSelected: showsCardPicker && selectedCardID == card.id
                    ) {
                        if showsCardPicker {
                            selectedCardID = card.id
                        }
                    }
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
        }
        .background(.ultraThinMaterial)
    }

    private static let chipCornerRadius: CGFloat = 4

    private func cardPickerChip(isAllCards: Bool, card: SavedCardRecord?, isSelected: Bool, action: @escaping () -> Void) -> some View {
        let chipShape = UnevenRoundedRectangle(
            topLeadingRadius: 0,
            bottomLeadingRadius: 0,
            bottomTrailingRadius: Self.chipCornerRadius,
            topTrailingRadius: Self.chipCornerRadius,
            style: .continuous
        )
        return Button(action: action) {
            HStack(spacing: 0) {
                if isAllCards {
                    Image(systemName: "rectangle.stack")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(.secondary)
                        .frame(width: Self.cardChipWidth, height: Self.cardChipHeight)
                        .background(Color(uiColor: .tertiarySystemFill), in: RoundedRectangle(cornerRadius: Self.chipCornerRadius, style: .continuous))
                } else if let card {
                    cardChipThumbnail(card: card)
                }
                Text(isAllCards ? String(localized: "All Cards") : (card?.localizedDisplayTitle ?? ""))
                    .font(.caption.weight(isSelected ? .semibold : .regular))
                    .lineLimit(1)
                    .foregroundStyle(isSelected ? Color.accentColor : .primary)
                    .padding(.horizontal, 8)
                    .frame(height: Self.cardChipHeight)
                    .background(
                        isSelected ? Color.accentColor.opacity(0.12) : Color(uiColor: .quaternarySystemFill),
                        in: chipShape
                    )
                    .overlay(
                        chipShape.strokeBorder(isSelected ? Color.accentColor.opacity(0.35) : .clear, lineWidth: 1)
                    )
            }
        }
        .buttonStyle(.plain)
    }

    @ViewBuilder
    private func cardChipThumbnail(card: SavedCardRecord) -> some View {
        if let name = card.faceImageFileName, let image = faceImages[name] {
            Image(uiImage: image)
                .resizable()
                .scaledToFill()
                .frame(width: Self.cardChipWidth, height: Self.cardChipHeight)
                .clipShape(RoundedRectangle(cornerRadius: Self.chipCornerRadius, style: .continuous))
        } else {
            ZStack {
                RoundedRectangle(cornerRadius: Self.chipCornerRadius, style: .continuous)
                    .fill(card.color.color)
                    .frame(width: Self.cardChipWidth, height: Self.cardChipHeight)
                MarkerPreviewBadge(card: card)
                    .scaleEffect(0.7)
            }
        }
    }

    // MARK: - Bottom Panel

    @ViewBuilder
    private var bottomPanelView: some View {
        VStack(spacing: 0) {
            // Expandable panel content
            panelContent
                .transition(.move(edge: .bottom).combined(with: .opacity))

            // Stats bar (always visible)
            statsBar
        }
    }

    @ViewBuilder
    private var panelContent: some View {
        switch bottomPanel {
        case .collapsed:
            EmptyView()
        case .routes:
            routesPanel
        case .records:
            recordsPanel
        case .station(let pointID):
            if let point = screenData.points.first(where: { $0.id == pointID }) {
                stationDetailPanel(point: point)
            }
        }
    }

    // MARK: - Stats Bar

    private var statsBar: some View {
        HStack(spacing: 0) {
            statCell(
                icon: "creditcard",
                value: "\(Set(scopedRoutes.map(\.cardID) + scopedPoints.flatMap { $0.hits.map(\.cardID) }).count)",
                label: "Cards",
                isActive: false,
                action: nil
            )
            thinDivider
            statCell(
                icon: "point.topleft.down.to.point.bottomright.curvepath",
                value: "\(scopedRoutes.count)",
                label: "Routes",
                isActive: bottomPanel == .routes,
                action: {
                    withAnimation(.easeInOut(duration: 0.25)) {
                        selectedPointID = nil
                        bottomPanel = bottomPanel == .routes ? .collapsed : .routes
                    }
                }
            )
            thinDivider
            statCell(
                icon: "mappin",
                value: "\(scopedPoints.count)",
                label: "Stations",
                isActive: false,
                action: nil
            )
            thinDivider
            statCell(
                icon: "list.bullet",
                value: "\(scopedPoints.reduce(0) { $0 + $1.hits.count })",
                label: "Records",
                isActive: bottomPanel == .records,
                action: {
                    withAnimation(.easeInOut(duration: 0.25)) {
                        selectedPointID = nil
                        bottomPanel = bottomPanel == .records ? .collapsed : .records
                    }
                }
            )
        }
        .padding(.top, 10)
        .padding(.bottom, 6)
    }

    private var thinDivider: some View {
        Rectangle()
            .fill(Color(uiColor: .separator).opacity(0.3))
            .frame(width: 0.5, height: 28)
    }

    @ViewBuilder
    private func statCell(icon: String, value: String, label: LocalizedStringKey, isActive: Bool, action: (() -> Void)?) -> some View {
        let content = VStack(spacing: 3) {
            HStack(spacing: 4) {
                Image(systemName: icon)
                    .font(.system(size: 10, weight: .medium))
                    .foregroundStyle(isActive ? Color.accentColor : .secondary)
                Text(Localizer.localize(value))
                    .font(.system(.subheadline, design: .rounded, weight: .semibold).monospacedDigit())
                    .foregroundStyle(isActive ? Color.accentColor : .primary)
            }
            Text(label)
                .font(.system(size: 10, weight: .medium))
                .foregroundStyle(isActive ? Color.accentColor : .secondary)
        }
        .frame(maxWidth: .infinity)

        if let action {
            Button(action: action) { content }
                .buttonStyle(.plain)
        } else {
            content
        }
    }

    // MARK: - Routes Panel

    private var routesPanel: some View {
        VStack(alignment: .leading, spacing: 0) {
            panelHeader(title: String(localized: "Routes"), subtitle: String(localized: "\(scopedRoutes.count) in view")) {
                withAnimation(.easeInOut(duration: 0.25)) { bottomPanel = .collapsed }
            }

            if scopedRoutes.isEmpty {
                Text("No visible routes in this area.")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .center)
                    .padding(.vertical, 20)
                    .padding(.horizontal)
            } else {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 10) {
                        ForEach(scopedRoutes) { route in
                            routeCard(route)
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.bottom, 6)
                }
            }
        }
    }

    private func routeCard(_ route: RideMapRoute) -> some View {
        let isHighlighted = highlightedRouteID == route.id
        return Button {
            withAnimation(.easeInOut(duration: 0.2)) {
                highlightedRouteID = route.id
            }
            regionCommandRevision &+= 1
            region = region(for: route.coordinates)
        } label: {
            VStack(alignment: .leading, spacing: 8) {
                // Route line indicator + card
                HStack(spacing: 8) {
                    RoundedRectangle(cornerRadius: 1.5, style: .continuous)
                        .fill(route.color)
                        .frame(width: 3, height: 28)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(route.cardTitle)
                            .font(.caption2.weight(.medium))
                            .foregroundStyle(.secondary)
                        if let date = route.transaction.date {
                            Text(CardDateFormatting.formatDisplayDateTime(date, brand: ICCardBrand.from(family: route.cardFamily), resolution: CardDateFormatting.resolution(forTimeText: route.transaction.time)))
                                .font(.caption2.monospacedDigit())
                                .foregroundStyle(.tertiary)
                        }
                    }
                }

                // Station names
                HStack(spacing: 6) {
                    Text(route.startName)
                        .font(.subheadline.weight(.medium))
                        .lineLimit(1)
                    Image(systemName: "arrow.right")
                        .font(.system(size: 9, weight: .semibold))
                        .foregroundStyle(.tertiary)
                    Text(route.endName)
                        .font(.subheadline.weight(.medium))
                        .lineLimit(1)
                }
                .foregroundStyle(.primary)
            }
            .frame(width: 220, alignment: .leading)
            .padding(12)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(isHighlighted ? Color.accentColor.opacity(0.1) : Color(uiColor: .secondarySystemBackground))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(isHighlighted ? Color.accentColor.opacity(0.3) : .clear, lineWidth: 1)
            )
        }
        .buttonStyle(.plain)
    }

    // MARK: - Records Panel

    private var recordsPanel: some View {
        VStack(alignment: .leading, spacing: 0) {
            let totalRecords = scopedPoints.reduce(0) { $0 + $1.hits.count }
            panelHeader(title: String(localized: "Records"), subtitle: String(localized: "\(totalRecords) in view")) {
                withAnimation(.easeInOut(duration: 0.25)) { bottomPanel = .collapsed }
            }

            ScrollView(.vertical, showsIndicators: false) {
                VStack(spacing: 8) {
                    if scopedPoints.isEmpty {
                        Text("No records in the current boundary.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, alignment: .center)
                            .padding(.vertical, 16)
                    } else {
                        ForEach(scopedPoints) { point in
                            recordPointGroup(point: point)
                        }
                    }
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 8)
            }
            .frame(maxHeight: 260)
        }
    }

    private func recordPointGroup(point: RideMapPoint) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Circle()
                    .fill(point.color)
                    .frame(width: 8, height: 8)
                Text(point.stationName)
                    .font(.subheadline.weight(.semibold))
                Spacer()
                Text("\(point.hits.count)")
                    .font(.caption.monospacedDigit().weight(.medium))
                    .foregroundStyle(.secondary)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 2)
                    .background(Color(uiColor: .tertiarySystemFill), in: Capsule())
            }

            ForEach(point.hits) { hit in
                Button {
                    selectedTransaction = .init(id: hit.id, transaction: hit.transaction, cardFamily: hit.cardFamily)
                } label: {
                    HStack(spacing: 10) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(hit.cardTitle)
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.primary)
                            if let date = hit.transaction.date {
                                Text(CardDateFormatting.formatDisplayDateTime(date, brand: ICCardBrand.from(family: hit.cardFamily), resolution: CardDateFormatting.resolution(forTimeText: hit.transaction.time)))
                                    .font(.caption2.monospacedDigit())
                                    .foregroundStyle(.secondary)
                            }
                        }
                        Spacer()
                        Text(Localizer.localize(hit.role == "start" ? "Entry" : "Exit"))
                            .font(.caption2.weight(.medium))
                            .foregroundStyle(hit.role == "start" ? .green : .orange)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(
                                (hit.role == "start" ? Color.green : Color.orange).opacity(0.12),
                                in: Capsule()
                            )
                    }
                    .padding(10)
                    .background(Color(uiColor: .secondarySystemBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                .buttonStyle(.plain)
            }
        }
        .padding(12)
        .background(Color(uiColor: .quaternarySystemFill), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    // MARK: - Station Detail Panel

    private func stationDetailPanel(point: RideMapPoint) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            panelHeader(title: point.stationName, subtitle: String(localized: "\(point.count) records")) {
                selectedPointID = nil
            }

            ScrollView(.vertical, showsIndicators: false) {
                VStack(spacing: 8) {
                    ForEach(point.hits) { hit in
                        Button {
                            selectedTransaction = .init(id: hit.id, transaction: hit.transaction, cardFamily: hit.cardFamily)
                        } label: {
                            HStack(spacing: 10) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(hit.cardTitle)
                                        .font(.subheadline.weight(.medium))
                                        .foregroundStyle(.primary)
                                    HStack(spacing: 6) {
                                        Text(Localizer.localize(hit.transaction.type))
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                        if let date = hit.transaction.date {
                                            Text(CardDateFormatting.formatDisplayDateTime(date, brand: ICCardBrand.from(family: hit.cardFamily), resolution: CardDateFormatting.resolution(forTimeText: hit.transaction.time)))
                                                .font(.caption.monospacedDigit())
                                                .foregroundStyle(.secondary)
                                        }
                                    }
                                }
                                Spacer()
                                Text(Localizer.localize(hit.role == "start" ? "Entry" : "Exit"))
                                    .font(.caption2.weight(.medium))
                                    .foregroundStyle(hit.role == "start" ? .green : .orange)
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(
                                        (hit.role == "start" ? Color.green : Color.orange).opacity(0.12),
                                        in: Capsule()
                                    )
                            }
                            .padding(10)
                            .background(Color(uiColor: .secondarySystemBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 8)
            }
            .frame(maxHeight: 220)
        }
    }

    // MARK: - Shared Panel Header

    private func panelHeader(title: String, subtitle: String, onClose: @escaping () -> Void) -> some View {
        HStack(alignment: .center) {
            VStack(alignment: .leading, spacing: 1) {
                Text(Localizer.localize(title))
                    .font(.subheadline.weight(.semibold))
                Text(Localizer.localize(subtitle))
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
            Spacer()
            Button(action: onClose) {
                Image(systemName: "xmark.circle.fill")
                    .font(.body)
                    .foregroundStyle(.tertiary)
            }
            .buttonStyle(.plain)
        }
        .padding(.horizontal, 16)
        .padding(.top, 12)
        .padding(.bottom, 8)
    }

    // MARK: - Data

    private var scopedPoints: [RideMapPoint] {
        if case .station(let pointID) = bottomPanel,
           let point = screenData.points.first(where: { $0.id == pointID }) {
            return [point]
        }
        return screenData.points.filter { isVisible($0.coordinate, in: region) }
    }

    private var scopedRoutes: [RideMapRoute] {
        if case .station(let pointID) = bottomPanel {
            return screenData.routes.filter { $0.startPointID == pointID || $0.endPointID == pointID }
        }
        return screenData.routes.filter { route in
            route.coordinates.contains { isVisible($0, in: region) }
        }
    }

    private func reload(_ request: RideMapLoadKey) async {
        guard request == loadKey else { return }
        await reloadGate.run(prepare: {
            guard request == loadKey else { return nil }
            let cards = store.cards
            let cached = mappability.flatMap { $0.revision == request.revision ? $0 : nil }
            let input = RideMapLoadInput(key: request, cards: cards, mappability: cached, faces: store.mapFaceSnapshot())
            return { input.build() }
        }, publish: { result in
            guard request == loadKey else { return }
            mappability = result.mappability
            faceImages = result.faceImages
            store.requestMissingMapFaces(result.missingRemoteTokens)
            screenData = result.data
            loadError = result.error
            highlightedRouteID = screenData.routes.first?.id
            selectedPointID = nil
            withAnimation(.easeInOut(duration: 0.2)) { bottomPanel = .collapsed }
            if !screenData.allCoordinates.isEmpty {
                regionCommandRevision &+= 1
                region = region(for: screenData.allCoordinates)
            }
            loadedRequest = request
        })
    }

    private func region(for coordinates: [CLLocationCoordinate2D]) -> MKCoordinateRegion {
        guard let first = coordinates.first else {
            return MKCoordinateRegion(center: CLLocationCoordinate2D(latitude: 35.6812, longitude: 139.7671), span: MKCoordinateSpan(latitudeDelta: 8, longitudeDelta: 8))
        }
        var minLat = first.latitude
        var maxLat = first.latitude
        var minLon = first.longitude
        var maxLon = first.longitude
        for coordinate in coordinates.dropFirst() {
            minLat = min(minLat, coordinate.latitude)
            maxLat = max(maxLat, coordinate.latitude)
            minLon = min(minLon, coordinate.longitude)
            maxLon = max(maxLon, coordinate.longitude)
        }
        return MKCoordinateRegion(
            center: CLLocationCoordinate2D(latitude: (minLat + maxLat) / 2, longitude: (minLon + maxLon) / 2),
            span: MKCoordinateSpan(latitudeDelta: max((maxLat - minLat) * 1.35, 0.08), longitudeDelta: max((maxLon - minLon) * 1.35, 0.08))
        )
    }

    private func isVisible(_ coordinate: CLLocationCoordinate2D, in region: MKCoordinateRegion) -> Bool {
        let latDelta = region.span.latitudeDelta / 2
        let lonDelta = region.span.longitudeDelta / 2
        return coordinate.latitude >= region.center.latitude - latDelta &&
            coordinate.latitude <= region.center.latitude + latDelta &&
            coordinate.longitude >= region.center.longitude - lonDelta &&
            coordinate.longitude <= region.center.longitude + lonDelta
    }
}

// MARK: - Reload

/// One worker per mounted map. A replacement cancels and drains the old worker
/// before snapshotting input; queued replacements do not start detached work.
@MainActor
private final class RideMapReloadGate<Output: Sendable> {
    private var generation = 0
    private var active: Task<Output?, Never>?

    func run(
        prepare: () -> (@Sendable () -> Output?)?,
        publish: (Output) -> Void
    ) async {
        guard !Task.isCancelled else { return }
        generation &+= 1
        let request = generation
        if let active {
            active.cancel()
            _ = await active.value
        }
        guard request == generation else { return }
        active = nil
        guard !Task.isCancelled, let build = prepare() else { return }

        let worker = Task.detached(priority: .userInitiated) {
            guard !Task.isCancelled else { return nil as Output? }
            return build()
        }
        active = worker
        let result = await withTaskCancellationHandler {
            await worker.value
        } onCancel: {
            worker.cancel()
        }
        guard request == generation else { return }
        active = nil
        guard !Task.isCancelled, let result else { return }
        publish(result)
    }
}

private struct RideMapLoadKey: Equatable, Sendable {
    let cardID: String
    let revision: Int

    func cardsForBuild(from cards: [SavedCardRecord], mappability: RideMapMappability?) -> [SavedCardRecord] {
        if cardID != allCardsSelection {
            return cards.filter { $0.id == cardID }
        }
        guard let ids = mappability?.cardIDs, !ids.isEmpty else { return cards }
        return cards.filter { ids.contains($0.id) }
    }
}

private struct RideMapMappability: Sendable {
    let revision: Int
    let cardIDs: Set<String>
}

private struct RideMapLoadInput: Sendable {
    let key: RideMapLoadKey
    let cards: [SavedCardRecord]
    let mappability: RideMapMappability?
    let faces: WalletMapFaceSnapshot

    func build() -> RideMapLoadResult? {
        let database = StationGraphDatabase.shared
        guard !Task.isCancelled else { return nil }
        guard database.isReady else {
            return RideMapLoadResult(
                data: .empty, mappability: nil, faceImages: [:], missingRemoteTokens: [],
                error: String(localized: "The bundled station database could not be loaded.")
            )
        }
        let builder = RideMapBuilder(database: database)
        let resolved: RideMapMappability
        if let mappability {
            resolved = mappability
        } else {
            var ids = Set<String>()
            for card in cards {
                guard !Task.isCancelled else { return nil }
                if builder.hasMappableTrips(card: card) {
                    ids.insert(card.id)
                }
            }
            resolved = RideMapMappability(revision: key.revision, cardIDs: ids)
        }
        let selectedCards = key.cardsForBuild(from: cards, mappability: resolved)
        var faceImages: [String: UIImage] = [:]
        var missingRemoteTokens = Set<String>()
        var faceColors: [String: Color?] = [:]
        // Resolve faces only for cards that actually contribute to the map,
        // including endpoint-only hits in the All Cards fallback.
        let data = builder.build(cards: selectedCards) { card in
            guard let name = card.faceImageFileName else { return card.markerColor.color }
            if let color = faceColors[name] { return color ?? card.markerColor.color }
            let (image, missingRemoteToken) = faces.load(named: name)
            faceImages[name] = image
            if let missingRemoteToken { missingRemoteTokens.insert(missingRemoteToken) }
            let color = image?.cgImage.flatMap { CardPhotoProcessor.dominantColor(of: $0) }
            faceColors.updateValue(color, forKey: name)
            return color ?? card.markerColor.color
        }
        guard let data else { return nil }
        return RideMapLoadResult(data: data, mappability: resolved, faceImages: faceImages,
                                 missingRemoteTokens: missingRemoteTokens, error: nil)
    }
}

private struct RideMapLoadResult: Sendable {
    let data: RideMapScreenData
    let mappability: RideMapMappability?
    let faceImages: [String: UIImage]
    let missingRemoteTokens: Set<String>
    let error: String?
}

// MARK: - Placeholder

private struct RideMapPlaceholderView: View {
    let title: String
    let message: String

    var body: some View {
        VStack(spacing: 12) {
            Image(systemName: "map")
                .font(.system(size: 36, weight: .regular))
                .foregroundStyle(.secondary)
            Text(Localizer.localize(title))
                .font(.headline)
            Text(Localizer.localize(message))
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
        }
        .padding(24)
    }
}

// MARK: - MKMapView Representable

private struct RideMapCameraSnapshot {
    let center: CLLocationCoordinate2D
    let altitude: CLLocationDistance
    let heading: CLLocationDirection
    let pitch: CGFloat
    let commandRevision: Int

    init(camera: MKMapCamera, commandRevision: Int) {
        center = camera.centerCoordinate
        altitude = camera.altitude
        heading = camera.heading
        pitch = camera.pitch
        self.commandRevision = commandRevision
    }

    var camera: MKMapCamera {
        let camera = MKMapCamera()
        camera.centerCoordinate = center
        camera.altitude = altitude
        camera.heading = heading
        camera.pitch = pitch
        return camera
    }
}

// A reference owned by RideMapView survives representable remounts without
// publishing every MapKit camera frame back into SwiftUI's update cycle.
private final class RideMapCameraState {
    var snapshot: RideMapCameraSnapshot?
}

private final class RideMapViewportView: MKMapView {
    var viewportDidLayout: (() -> Bool)?
    private var callbackScheduled = false

    override func layoutSubviews() {
        super.layoutSubviews()
        guard bounds.width > 0, bounds.height > 0,
              viewportDidLayout != nil, !callbackScheduled else { return }
        callbackScheduled = true
        // Restore only after the new pane has a usable viewport, outside layout.
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.callbackScheduled = false
            if self.viewportDidLayout?() == true { self.viewportDidLayout = nil }
        }
    }
}

private struct RideMapRepresentable: UIViewRepresentable {
    @Binding var region: MKCoordinateRegion
    let cameraState: RideMapCameraState
    @Binding var regionCommandRevision: Int
    @Binding var selectedPointID: String?
    let points: [RideMapPoint]
    let routes: [RideMapRoute]
    let highlightedRouteID: RideMapRoute.ID?

    func makeCoordinator() -> Coordinator {
        Coordinator(
            region: $region, selectedPointID: $selectedPointID,
            cameraState: cameraState, regionCommandRevision: $regionCommandRevision
        )
    }

    func makeUIView(context: Context) -> MKMapView {
        let mapView = RideMapViewportView(frame: .zero)
        mapView.viewportDidLayout = { [weak mapView, weak coordinator = context.coordinator] in
            guard let mapView else { return true }
            return coordinator?.applyInitialViewport(to: mapView) ?? true
        }
        mapView.delegate = context.coordinator
        mapView.showsCompass = false
        mapView.pointOfInterestFilter = .excludingAll
        mapView.register(RideMapAnnotationView.self, forAnnotationViewWithReuseIdentifier: RideMapAnnotationView.reuseIdentifier)
        mapView.register(RideMapClusterAnnotationView.self, forAnnotationViewWithReuseIdentifier: RideMapClusterAnnotationView.reuseIdentifier)
        return mapView
    }

    static func dismantleUIView(_ mapView: MKMapView, coordinator: Coordinator) {
        coordinator.isActive = false
        mapView.delegate = nil
        (mapView as? RideMapViewportView)?.viewportDidLayout = nil
    }

    func updateUIView(_ mapView: MKMapView, context: Context) {
        let coordinator = context.coordinator
        coordinator.highlightedRouteID = highlightedRouteID
        coordinator.routeColors = Dictionary(uniqueKeysWithValues: routes.map { ($0.id, UIColor($0.color)) })
        coordinator.mapView = mapView

        // Diff-based annotation updates
        let existingAnnotations = Set(mapView.annotations.compactMap { ($0 as? RideMapAnnotation)?.id })
        let pointsByID = Dictionary(uniqueKeysWithValues: points.map { ($0.id, $0) })

        // The map now survives reloads. Refresh surviving stations instead of
        // relying on a new MKMapView to pick up their counts and colors.
        let toRemove = mapView.annotations.filter {
            guard let annotation = $0 as? RideMapAnnotation else { return false }
            guard let point = pointsByID[annotation.id] else { return true }
            if annotation.count != point.count || annotation.color != point.color {
                annotation.count = point.count
                annotation.color = point.color
                if let view = mapView.view(for: annotation) as? RideMapAnnotationView {
                    view.updateMarker(for: annotation)
                }
            }
            return false
        }
        let toAdd = points.filter { !existingAnnotations.contains($0.id) }.map(RideMapAnnotation.init)

        if !toRemove.isEmpty { mapView.removeAnnotations(toRemove) }
        if !toAdd.isEmpty { mapView.addAnnotations(toAdd) }

        // Diff-based overlay updates
        let existingOverlayIDs = Set(mapView.overlays.compactMap { ($0 as? MKPolyline)?.title })
        let newRouteIDs = Set(routes.map(\.id))

        let overlaysToRemove = mapView.overlays.filter {
            guard let p = $0 as? MKPolyline, let title = p.title else { return false }
            return !newRouteIDs.contains(title)
        }
        if !overlaysToRemove.isEmpty { mapView.removeOverlays(overlaysToRemove) }

        let routesToAdd = routes.filter { !existingOverlayIDs.contains($0.id) }
        let newOverlays = routesToAdd.compactMap { route -> MKPolyline? in
            guard route.coordinates.count >= 2 else { return nil }
            var coordinates = route.coordinates
            let polyline = MKPolyline(coordinates: &coordinates, count: coordinates.count)
            polyline.title = route.id
            return polyline
        }
        if !newOverlays.isEmpty { mapView.addOverlays(newOverlays) }

        // Update highlight rendering on existing polylines
        for overlay in mapView.overlays {
            guard let polyline = overlay as? MKPolyline else { continue }
            if let renderer = mapView.renderer(for: polyline) as? MKPolylineRenderer {
                let routeID = polyline.title ?? ""
                let style = Coordinator.routeStyle(routeID: routeID, highlightedRouteID: highlightedRouteID)
                renderer.strokeColor = coordinator.routeColors[routeID] ?? .systemBlue
                renderer.lineWidth = style.width
                renderer.alpha = style.alpha
                renderer.setNeedsDisplay()
            }
        }

        if coordinator.needsInitialViewport {
            mapView.setNeedsLayout()
        } else {
            coordinator.appliedCommandRevision = regionCommandRevision
            if !coordinator.region(region, approximatelyEqualTo: mapView.region) {
                mapView.setRegion(region, animated: true)
            } else {
                cameraState.snapshot = RideMapCameraSnapshot(
                    camera: mapView.camera, commandRevision: regionCommandRevision
                )
            }
        }
        if let selectedPointID,
           !mapView.selectedAnnotations.contains(where: { ($0 as? RideMapAnnotation)?.id == selectedPointID }),
           let annotation = mapView.annotations.first(where: { ($0 as? RideMapAnnotation)?.id == selectedPointID }) {
            mapView.selectAnnotation(annotation, animated: false)
        } else if selectedPointID == nil {
            for annotation in mapView.selectedAnnotations where annotation is RideMapAnnotation {
                mapView.deselectAnnotation(annotation, animated: false)
            }
        }
        coordinator.updateLabelVisibility(on: mapView)
    }

    final class Coordinator: NSObject, MKMapViewDelegate {
        @Binding var region: MKCoordinateRegion
        @Binding var selectedPointID: String?
        var highlightedRouteID: RideMapRoute.ID?
        var routeColors: [String: UIColor] = [:]
        weak var mapView: MKMapView?
        let cameraState: RideMapCameraState
        @Binding var regionCommandRevision: Int
        var appliedCommandRevision: Int?
        var needsInitialViewport = true
        var isActive = true
        private var isApplyingViewport = false

        init(
            region: Binding<MKCoordinateRegion>, selectedPointID: Binding<String?>,
            cameraState: RideMapCameraState, regionCommandRevision: Binding<Int>
        ) {
            _region = region
            _selectedPointID = selectedPointID
            self.cameraState = cameraState
            _regionCommandRevision = regionCommandRevision
        }

        func applyInitialViewport(to mapView: MKMapView) -> Bool {
            guard isActive, needsInitialViewport,
                  mapView.bounds.width > 0, mapView.bounds.height > 0 else { return false }
            appliedCommandRevision = regionCommandRevision
            needsInitialViewport = false
            isApplyingViewport = true
            if let snapshot = cameraState.snapshot,
               snapshot.commandRevision == regionCommandRevision {
                mapView.setCamera(snapshot.camera, animated: false)
            } else {
                // A route/card focus issued since capture takes precedence over
                // the old camera, including while the new pane awaited layout.
                mapView.setRegion(region, animated: false)
            }
            isApplyingViewport = false
            captureViewport(from: mapView)
            return true
        }

        private func captureViewport(from mapView: MKMapView) {
            guard isActive, !needsInitialViewport, !isApplyingViewport,
                  appliedCommandRevision == regionCommandRevision else { return }
            cameraState.snapshot = RideMapCameraSnapshot(
                camera: mapView.camera, commandRevision: regionCommandRevision
            )
            if !region(mapView.region, approximatelyEqualTo: region) {
                region = mapView.region
            }
        }

        /// Routes read clearly at city scale; a selected route stands out while the rest recede.
        static func routeStyle(routeID: String, highlightedRouteID: RideMapRoute.ID?) -> (width: CGFloat, alpha: CGFloat) {
            guard let highlightedRouteID else { return (3.5, 0.85) }
            return routeID == highlightedRouteID ? (6, 1.0) : (2.5, 0.3)
        }

        func mapView(_ mapView: MKMapView, rendererFor overlay: MKOverlay) -> MKOverlayRenderer {
            if let polyline = overlay as? MKPolyline {
                let renderer = MKPolylineRenderer(polyline: polyline)
                let routeID = polyline.title ?? ""
                renderer.strokeColor = routeColors[routeID] ?? .systemBlue
                let style = Self.routeStyle(routeID: routeID, highlightedRouteID: highlightedRouteID)
                renderer.lineWidth = style.width
                renderer.alpha = style.alpha
                renderer.lineCap = .round
                renderer.lineJoin = .round
                return renderer
            }
            return MKOverlayRenderer(overlay: overlay)
        }

        func mapView(_ mapView: MKMapView, viewFor annotation: MKAnnotation) -> MKAnnotationView? {
            if let cluster = annotation as? MKClusterAnnotation {
                let view = (mapView.dequeueReusableAnnotationView(withIdentifier: RideMapClusterAnnotationView.reuseIdentifier) as? RideMapClusterAnnotationView)
                    ?? RideMapClusterAnnotationView(annotation: cluster, reuseIdentifier: RideMapClusterAnnotationView.reuseIdentifier)
                view.annotation = cluster
                view.glyphText = "\(cluster.memberAnnotations.count)"
                view.markerTintColor = .secondaryLabel
                view.titleVisibility = .hidden
                view.subtitleVisibility = .hidden
                view.clusteringIdentifier = nil
                return view
            }

            guard let annotation = annotation as? RideMapAnnotation else { return nil }
            let view = (mapView.dequeueReusableAnnotationView(withIdentifier: RideMapAnnotationView.reuseIdentifier) as? RideMapAnnotationView)
                ?? RideMapAnnotationView(annotation: annotation, reuseIdentifier: RideMapAnnotationView.reuseIdentifier)
            view.annotation = annotation
            view.updateMarker(for: annotation)
            view.titleVisibility = .adaptive
            view.subtitleVisibility = .hidden
            view.clusteringIdentifier = RideMapAnnotationView.clusterIdentifier
            view.canShowCallout = false
            return view
        }

        func mapView(_ mapView: MKMapView, didSelect view: MKAnnotationView) {
            if let annotation = view.annotation as? RideMapAnnotation {
                selectedPointID = annotation.id
            } else if let cluster = view.annotation as? MKClusterAnnotation {
                let coordinates = cluster.memberAnnotations.compactMap { ($0 as? RideMapAnnotation)?.coordinate }
                if let region = region(for: coordinates) {
                    mapView.setRegion(region, animated: true)
                }
            }
        }

        func mapView(_ mapView: MKMapView, didDeselect view: MKAnnotationView) {
            _ = view
        }

        func mapViewDidChangeVisibleRegion(_ mapView: MKMapView) {
            captureViewport(from: mapView)
            updateLabelVisibility(on: mapView)
        }

        func updateLabelVisibility(on mapView: MKMapView) {
            let shouldShowLabels = mapView.region.span.latitudeDelta < 0.55
            for annotation in mapView.annotations {
                guard let view = mapView.view(for: annotation) as? MKMarkerAnnotationView else { continue }
                if annotation is MKClusterAnnotation {
                    view.titleVisibility = .hidden
                } else {
                    view.titleVisibility = shouldShowLabels ? .adaptive : .hidden
                }
            }
        }

        func region(_ lhs: MKCoordinateRegion, approximatelyEqualTo rhs: MKCoordinateRegion) -> Bool {
            let epsilon = 0.0001
            return abs(lhs.center.latitude - rhs.center.latitude) < epsilon &&
            abs(lhs.center.longitude - rhs.center.longitude) < epsilon &&
            abs(lhs.span.latitudeDelta - rhs.span.latitudeDelta) < epsilon &&
            abs(lhs.span.longitudeDelta - rhs.span.longitudeDelta) < epsilon
        }

        private func region(for coordinates: [CLLocationCoordinate2D]) -> MKCoordinateRegion? {
            guard let first = coordinates.first else { return nil }
            var minLat = first.latitude
            var maxLat = first.latitude
            var minLon = first.longitude
            var maxLon = first.longitude
            for coordinate in coordinates.dropFirst() {
                minLat = min(minLat, coordinate.latitude)
                maxLat = max(maxLat, coordinate.latitude)
                minLon = min(minLon, coordinate.longitude)
                maxLon = max(maxLon, coordinate.longitude)
            }
            return MKCoordinateRegion(
                center: CLLocationCoordinate2D(latitude: (minLat + maxLat) / 2, longitude: (minLon + maxLon) / 2),
                span: MKCoordinateSpan(latitudeDelta: max((maxLat - minLat) * 1.25, 0.02), longitudeDelta: max((maxLon - minLon) * 1.25, 0.02))
            )
        }
    }
}

// MARK: - Annotation Views

private final class RideMapAnnotationView: MKMarkerAnnotationView {
    static let reuseIdentifier = "RideMapPoint"
    static let clusterIdentifier = "RideMapCluster"

    func updateMarker(for annotation: RideMapAnnotation) {
        glyphText = annotation.count > 1 ? "\(annotation.count)" : nil
        markerTintColor = UIColor(annotation.color)
    }
}

private final class RideMapClusterAnnotationView: MKMarkerAnnotationView {
    static let reuseIdentifier = "RideMapCluster"
}

private final class RideMapAnnotation: NSObject, MKAnnotation {
    let id: String
    let coordinate: CLLocationCoordinate2D
    let title: String?
    var count: Int
    var color: Color

    init(point: RideMapPoint) {
        id = point.id
        coordinate = point.coordinate
        title = point.stationName
        count = point.count
        color = point.color
    }
}

// MARK: - Data Models

private struct RideMapScreenData: Sendable {
    let points: [RideMapPoint]
    let routes: [RideMapRoute]

    static let empty = RideMapScreenData(points: [], routes: [])

    var allCoordinates: [CLLocationCoordinate2D] {
        points.map(\.coordinate) + routes.flatMap(\.coordinates)
    }
}

private struct RideMapPoint: Identifiable, Sendable {
    let id: String
    let stationName: String
    let coordinate: CLLocationCoordinate2D
    let count: Int
    let color: Color
    let hits: [RideMapPointHit]
}

private struct RideMapPointHit: Identifiable, Sendable {
    let id: String
    let cardID: String
    let cardTitle: String
    let cardFamily: String
    let role: String
    let transaction: TransitTransaction
}

private struct RideMapTransactionSelection: Identifiable {
    let id: String
    let transaction: TransitTransaction
    let cardFamily: String
}

private struct RideMapRoute: Identifiable, Sendable {
    let id: String
    let cardID: String
    let cardTitle: String
    let cardFamily: String
    let color: Color
    let startPointID: String
    let endPointID: String
    let startName: String
    let endName: String
    let coordinates: [CLLocationCoordinate2D]
    let transaction: TransitTransaction
}

private struct StationGraphStation: Codable {
    let hexCode: String
    let stationCode: String
    let stationName: String
    let latitude: Double
    let longitude: Double
    let isPseudo: Bool

    var coordinate: CLLocationCoordinate2D {
        CLLocationCoordinate2D(latitude: latitude, longitude: longitude)
    }
}

private struct StationGraphEdge: Codable {
    let toStationCode: String
    let distanceKm: Double
    let geohashPath: String?
    let reversed: Bool
}

private struct RideRouteCandidate {
    let transaction: TransitTransaction
    let startCode: String
    let endCode: String
    let startName: String?
    let endName: String?
    let startEventRaw: Int?
    let endEventRaw: Int?
    let addsEndpointHits: Bool
}

private struct RidePointCandidate {
    let transaction: TransitTransaction
    let lookupCode: String
    let stationName: String?
    let eventRaw: Int?
    let role: String
}

private struct KoreanMapEvent {
    let transaction: TransitTransaction
    let raw: String
    let locationCode: String
    let eventRaw: Int
    let tripCounter: Int
    let timestamp: Date?
}

private final class StationGraphDatabase {
    static let shared = StationGraphDatabase()
    private static let cacheVersion = 4

    private(set) var isReady = false
    private let pathCacheLock = NSLock()
    private var stationsByLookupCode: [String: StationGraphStation] = [:]
    private var stationsByStationCode: [String: StationGraphStation] = [:]
    private var adjacency: [String: [StationGraphEdge]] = [:]
    private var pathCache: [String: [String]] = [:]
    private var catalogSignature = ""

    private init() {
        catalogSignature = bundledCatalogSignature()
        if !loadCachedGraph() {
            buildFromBundledDatabases()
            saveCachedGraph()
        }
        // Korean aliases are intentionally loaded after the persisted base graph so
        // catalog updates take effect immediately without relying on a cache-version bump.
        loadKoreanCatalog()
        loadUlaanbaatarCatalog()
        loadSingaporeCatalog()
        loadClipperCatalog()
        isReady = !stationsByLookupCode.isEmpty
    }

    private func loadClipperCatalog() {
        for station in ClipperTransitCatalog.shared.stations where station.hasLocation {
            let graph = StationGraphStation(hexCode: station.lookupCode, stationCode: station.lookupCode,
                                            stationName: station.name, latitude: station.latitude,
                                            longitude: station.longitude, isPseudo: false)
            stationsByLookupCode[station.lookupCode] = graph
            stationsByStationCode[station.lookupCode] = graph
        }
    }

    private func loadSingaporeCatalog() {
        for (code, station) in SingaporeTransitCatalog.shared.lookupStations {
            let graph = StationGraphStation(hexCode: "SG:\(code)", stationCode: "SG:\(station.id)",
                                            stationName: station.displayName, latitude: station.latitude,
                                            longitude: station.longitude, isPseudo: false)
            stationsByLookupCode["SG:\(code)"] = graph
            stationsByStationCode[graph.stationCode] = graph
        }
    }

    func station(forLookupCode rawCode: String?, eventRaw: Int? = nil) -> StationGraphStation? {
        guard let rawCode else { return nil }
        let code = normalizeLookupCode(rawCode)
        if let eventRaw, let eventStation = stationsByLookupCode["\(code):\(eventRaw)"] {
            return eventStation
        }
        return stationsByLookupCode[code]
    }

    func shortestPath(from sourceCode: String, to targetCode: String) -> [StationGraphStation] {
        pathCodes(from: sourceCode, to: targetCode).compactMap { stationsByStationCode[$0] }
    }

    func routeCoordinates(from sourceCode: String, to targetCode: String) -> [CLLocationCoordinate2D] {
        let codes = pathCodes(from: sourceCode, to: targetCode)
        if codes.count == 1 { return stationsByStationCode[codes[0]].map { [$0.coordinate] } ?? [] }
        var output: [CLLocationCoordinate2D] = []
        for (from, to) in zip(codes, codes.dropFirst()) {
            let edge = adjacency[from, default: []].filter { $0.toStationCode == to }.min { $0.distanceKm < $1.distanceKm }
            var coordinates: [CLLocationCoordinate2D]
            if let edge, let packed = edge.geohashPath, let vertices = GeohashPath.decodePath(packed) {
                coordinates = vertices.map { CLLocationCoordinate2D(latitude: $0.latitude, longitude: $0.longitude) }
                if edge.reversed { coordinates.reverse() }
            } else {
                coordinates = [from, to].compactMap { stationsByStationCode[$0]?.coordinate }
            }
            for coordinate in coordinates {
                if let last = output.last, abs(last.latitude - coordinate.latitude) < 0.0000001,
                   abs(last.longitude - coordinate.longitude) < 0.0000001 { continue }
                output.append(coordinate)
            }
        }
        return output
    }

    private func pathCodes(from sourceCode: String, to targetCode: String) -> [String] {
        guard sourceCode != "0", targetCode != "0" else { return [] }
        let stationsByStationCode = self.stationsByStationCode
        let adjacency = self.adjacency

        guard stationsByStationCode[sourceCode] != nil, stationsByStationCode[targetCode] != nil else { return [] }
        if sourceCode == targetCode { return [sourceCode] }

        let cacheKey = sourceCode < targetCode ? "\(sourceCode)|\(targetCode)" : "\(targetCode)|\(sourceCode)"
        pathCacheLock.lock()
        let cachedPath = pathCache[cacheKey]
        pathCacheLock.unlock()
        if let cached = cachedPath {
            let ordered = sourceCode < targetCode ? cached : cached.reversed()
            return Array(ordered)
        }

        var distances: [String: Double] = [sourceCode: 0]
        var previous: [String: String] = [:]
        var frontier: [(stationCode: String, distance: Double)] = [(sourceCode, 0)]
        var visited = Set<String>()

        while !frontier.isEmpty {
            frontier.sort { $0.distance < $1.distance }
            let current = frontier.removeFirst()
            if visited.contains(current.stationCode) {
                continue
            }
            if current.stationCode == targetCode {
                break
            }
            visited.insert(current.stationCode)
            for edge in adjacency[current.stationCode, default: []] {
                let nextDistance = current.distance + edge.distanceKm
                if nextDistance < distances[edge.toStationCode, default: .greatestFiniteMagnitude] {
                    distances[edge.toStationCode] = nextDistance
                    previous[edge.toStationCode] = current.stationCode
                    frontier.append((edge.toStationCode, nextDistance))
                }
            }
        }

        guard previous[targetCode] != nil else {
            return []
        }

        var stationCodes = [targetCode]
        var cursor = targetCode
        while let prev = previous[cursor] {
            stationCodes.append(prev)
            cursor = prev
            if prev == sourceCode {
                break
            }
        }
        stationCodes.reverse()
        pathCacheLock.lock()
        pathCache[cacheKey] = sourceCode < targetCode ? stationCodes : stationCodes.reversed()
        pathCacheLock.unlock()
        return stationCodes
    }

    private struct CachedGraphPayload: Codable {
        let version: Int
        let catalogSignature: String
        let stationsByLookupCode: [String: StationGraphStation]
        let stationsByStationCode: [String: StationGraphStation]
        let adjacency: [String: [StationGraphEdge]]
    }

    private func buildFromBundledDatabases() {
        stationsByLookupCode.removeAll(keepingCapacity: true)
        stationsByStationCode.removeAll(keepingCapacity: true)
        adjacency.removeAll(keepingCapacity: true)
        pathCache.removeAll(keepingCapacity: true)
        loadJPDatabase()
        loadTUnionDatabase()
        // An inferred physical route can have parallel line records. Prefer a
        // detailed alignment only among near-equal alternatives, using the same
        // selected edge for both path cost and drawing.
        for (code, edges) in adjacency {
            let groups = Dictionary(grouping: edges, by: \.toStationCode)
            adjacency[code] = groups.keys.sorted().compactMap { destination in
                let choices = groups[destination] ?? []
                guard let shortest = choices.min(by: { $0.distanceKm < $1.distanceKm }) else { return nil }
                return choices.filter { $0.geohashPath != nil && $0.distanceKm <= shortest.distanceKm * 1.05 }
                    .min(by: { $0.distanceKm < $1.distanceKm }) ?? shortest
            }
        }
    }

    private func loadJPDatabase() {
        guard let db = openBundledDatabase() else { return }
        defer { sqlite3_close(db) }

        var statement: OpaquePointer?
        let query = """
            SELECT i.code,
                   CASE WHEN s.is_pseudo = 1 THEN '0' ELSE s.source_station_id END,
                   COALESCE(NULLIF(i.lookup_name, ''), s.name),
                   s.latitude, s.longitude, s.is_pseudo
            FROM station_identifiers AS i
            JOIN stations AS s ON s.id = i.station_id
            WHERE i.namespace = 'jp.felica.hex'
              AND i.event_kind = 'any'
              AND s.country_code = 'JP'
              AND s.latitude IS NOT NULL
              AND s.longitude IS NOT NULL;
            """
        if sqlite3_prepare_v2(db, query, -1, &statement, nil) == SQLITE_OK {
            while sqlite3_step(statement) == SQLITE_ROW {
                guard
                    let codeText = sqlite3_column_text(statement, 0),
                    let stationCodeText = sqlite3_column_text(statement, 1),
                    let stationNameText = sqlite3_column_text(statement, 2)
                else {
                    continue
                }
                let station = StationGraphStation(
                    hexCode: String(cString: codeText),
                    stationCode: String(cString: stationCodeText),
                    stationName: String(cString: stationNameText),
                    latitude: sqlite3_column_double(statement, 3),
                    longitude: sqlite3_column_double(statement, 4),
                    isPseudo: sqlite3_column_int(statement, 5) != 0
                )
                stationsByLookupCode[normalizeLookupCode(station.hexCode)] = station
                if station.stationCode != "0" && !station.isPseudo {
                    stationsByStationCode[station.stationCode] = station
                }
            }
        }
        sqlite3_finalize(statement)
        loadEdges(db: db, countryCode: "JP")
    }

    private func loadTUnionDatabase() {
        guard let db = openBundledDatabase() else { return }
        defer { sqlite3_close(db) }

        var statement: OpaquePointer?
        let query = """
            SELECT i.code, i.code, COALESCE(NULLIF(i.lookup_name, ''), s.name),
                   s.latitude, s.longitude
            FROM station_identifiers AS i
            JOIN stations AS s ON s.id = i.station_id
            WHERE i.namespace = 'cn.tunion.station_key'
              AND i.event_kind = 'any'
              AND s.country_code = 'CN'
              AND s.latitude IS NOT NULL
              AND s.longitude IS NOT NULL;
            """
        if sqlite3_prepare_v2(db, query, -1, &statement, nil) == SQLITE_OK {
            while sqlite3_step(statement) == SQLITE_ROW {
                guard
                    let codeText = sqlite3_column_text(statement, 0),
                    let stationCodeText = sqlite3_column_text(statement, 1),
                    let stationNameText = sqlite3_column_text(statement, 2)
                else {
                    continue
                }
                let station = StationGraphStation(
                    hexCode: String(cString: codeText),
                    stationCode: String(cString: stationCodeText),
                    stationName: String(cString: stationNameText),
                    latitude: sqlite3_column_double(statement, 3),
                    longitude: sqlite3_column_double(statement, 4),
                    isPseudo: false
                )
                stationsByLookupCode[normalizeLookupCode(station.hexCode)] = station
                stationsByStationCode[station.stationCode] = station
            }
        }
        sqlite3_finalize(statement)
        loadEdges(db: db, countryCode: "CN")
    }

    private func loadKoreanCatalog() {
        guard let catalog = KoreanStationAliasCatalog.bundled else { return }
        for alias in catalog.locations {
            guard let latitude = alias.latitude, let longitude = alias.longitude else { continue }
            let stationCode = "kr:\(alias.mapStationID)"
            let station = StationGraphStation(
                hexCode: alias.locationCode,
                stationCode: stationCode,
                stationName: alias.localizedDisplayName,
                latitude: latitude,
                longitude: longitude,
                isPseudo: false
            )
            let lookupCode = normalizeLookupCode(alias.locationCode)
            if let allowedEventRawValues = alias.allowedEventRawValues {
                for eventRaw in allowedEventRawValues {
                    stationsByLookupCode["\(lookupCode):\(eventRaw)"] = station
                }
            } else {
                stationsByLookupCode[lookupCode] = station
            }
            stationsByStationCode[stationCode] = station
        }
    }

    private func loadUlaanbaatarCatalog() {
        guard let db = openBundledDatabase() else { return }
        defer { sqlite3_close(db) }

        let useMongolian = Locale.preferredLanguages.first?.lowercased().hasPrefix("mn") == true
        var statement: OpaquePointer?
        let query = """
            SELECT i.code, COALESCE(NULLIF(s.native_name, ''), s.name), s.name,
                   s.latitude, s.longitude
            FROM station_identifiers AS i
            JOIN stations AS s ON s.id = i.station_id
            WHERE i.namespace = 'mn.ubsmartbus.station_id'
              AND i.event_kind = 'any'
              AND s.country_code = 'MN'
              AND s.latitude IS NOT NULL
              AND s.longitude IS NOT NULL;
            """
        if sqlite3_prepare_v2(db, query, -1, &statement, nil) == SQLITE_OK {
            while sqlite3_step(statement) == SQLITE_ROW {
                guard
                    let stationIDText = sqlite3_column_text(statement, 0),
                    let mongolianNameText = sqlite3_column_text(statement, 1),
                    let englishNameText = sqlite3_column_text(statement, 2)
                else {
                    continue
                }
                let stationID = String(cString: stationIDText)
                let lookupCode = "MN:\(stationID)"
                let station = StationGraphStation(
                    hexCode: lookupCode,
                    stationCode: lookupCode,
                    stationName: String(cString: useMongolian ? mongolianNameText : englishNameText),
                    latitude: sqlite3_column_double(statement, 3),
                    longitude: sqlite3_column_double(statement, 4),
                    isPseudo: false
                )
                stationsByLookupCode[lookupCode] = station
                stationsByStationCode[lookupCode] = station
            }
        }
        sqlite3_finalize(statement)
    }

    private func loadCachedGraph() -> Bool {
        guard let url = cachedGraphURL(),
              let data = try? Data(contentsOf: url) else {
            return false
        }
        guard let payload = try? PropertyListDecoder().decode(CachedGraphPayload.self, from: data),
              payload.version == Self.cacheVersion, payload.catalogSignature == catalogSignature else {
            return false
        }
        stationsByLookupCode = payload.stationsByLookupCode
        stationsByStationCode = payload.stationsByStationCode
        adjacency = payload.adjacency
        return !stationsByLookupCode.isEmpty
    }

    private func saveCachedGraph() {
        guard let url = cachedGraphURL() else { return }
        let payload = CachedGraphPayload(
            version: Self.cacheVersion,
            catalogSignature: catalogSignature,
            stationsByLookupCode: stationsByLookupCode,
            stationsByStationCode: stationsByStationCode,
            adjacency: adjacency
        )
        guard let data = try? PropertyListEncoder().encode(payload) else { return }
        try? data.write(to: url, options: [.atomic])
    }

    private func cachedGraphURL() -> URL? {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
        guard let base else { return nil }
        let dir = base.appendingPathComponent("CardBal", isDirectory: true)
        let cacheDir = dir.appendingPathComponent("MapCache", isDirectory: true)
        try? FileManager.default.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        return cacheDir.appendingPathComponent("station-graph-v\(Self.cacheVersion).plist")
    }

    private func loadEdges(db: OpaquePointer?, countryCode: String) {
        var statement: OpaquePointer?
        let query = """
            SELECT e.from_station_code, e.to_station_code, e.distance_km, p.geohash_path
            FROM station_graph_edges e
            LEFT JOIN station_edge_paths p
              ON p.country_code = e.country_code AND p.line_code = e.line_code
             AND p.from_station_code = e.from_station_code AND p.to_station_code = e.to_station_code
            WHERE e.country_code = ?;
            """
        guard sqlite3_prepare_v2(db, query, -1, &statement, nil) == SQLITE_OK else {
            sqlite3_finalize(statement)
            return
        }
        defer { sqlite3_finalize(statement) }
        let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
        let bindResult = countryCode.withCString {
            sqlite3_bind_text(statement, 1, $0, -1, transient)
        }
        guard bindResult == SQLITE_OK else { return }
        while sqlite3_step(statement) == SQLITE_ROW {
            guard
                let fromText = sqlite3_column_text(statement, 0),
                let toText = sqlite3_column_text(statement, 1)
            else {
                continue
            }
            let fromStation = String(cString: fromText)
            let toStation = String(cString: toText)
            let distance = sqlite3_column_double(statement, 2)
            let packed = sqlite3_column_text(statement, 3).map { String(cString: $0) }
            adjacency[fromStation, default: []].append(StationGraphEdge(toStationCode: toStation, distanceKm: distance, geohashPath: packed, reversed: false))
            adjacency[toStation, default: []].append(StationGraphEdge(toStationCode: fromStation, distanceKm: distance, geohashPath: packed, reversed: true))
        }
    }

    private func bundledCatalogSignature() -> String {
        guard let db = openBundledDatabase() else { return "" }
        defer { sqlite3_close(db) }
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, "SELECT sha256 FROM sources WHERE id = 'sources.card-stations'", -1, &statement, nil) == SQLITE_OK else { return "" }
        defer { sqlite3_finalize(statement) }
        guard sqlite3_step(statement) == SQLITE_ROW, let text = sqlite3_column_text(statement, 0) else { return "" }
        return String(cString: text)
    }

    private func openBundledDatabase() -> OpaquePointer? {
        guard let url = Bundle.main.url(forResource: "cardbal_transit", withExtension: "sqlite") else {
            return nil
        }
        let escapedPath = url.path.replacingOccurrences(of: "?", with: "%3F")
        let sqliteURI = "file:\(escapedPath)?mode=ro&immutable=1"
        var db: OpaquePointer?
        guard sqlite3_open_v2(sqliteURI, &db, SQLITE_OPEN_READONLY | SQLITE_OPEN_URI, nil) == SQLITE_OK else {
            return nil
        }
        return db
    }

    private func normalizeLookupCode(_ value: String) -> String {
        value.replacingOccurrences(of: "0x", with: "").replacingOccurrences(of: "0X", with: "").uppercased()
    }
}

// MARK: - Route Builder

private struct RideMapBuilder {
    let database: StationGraphDatabase

    /// Quick check if a card has any mappable trips at all (without building full route data).
    func hasMappableTrips(card: SavedCardRecord) -> Bool {
        if pointCandidates(for: card).contains(where: { candidate in
            database.station(forLookupCode: candidate.lookupCode, eventRaw: candidate.eventRaw) != nil
        }) {
            return true
        }
        let candidates = routeCandidates(for: card)
        return candidates.contains { candidate in
            database.station(forLookupCode: candidate.startCode, eventRaw: candidate.startEventRaw) != nil &&
            database.station(forLookupCode: candidate.endCode, eventRaw: candidate.endEventRaw) != nil
        }
    }

    func build(cards: [SavedCardRecord], colorForCard: (SavedCardRecord) -> Color) -> RideMapScreenData? {
        var pointCounts: [String: (station: StationGraphStation, count: Int, color: Color, hits: [RideMapPointHit])] = [:]
        var routes: [RideMapRoute] = []

        for card in cards {
            guard !Task.isCancelled else { return nil }
            var cachedColor: Color?
            func color() -> Color {
                if let cachedColor { return cachedColor }
                let color = colorForCard(card)
                cachedColor = color
                return color
            }
            for candidate in pointCandidates(for: card) {
                guard !Task.isCancelled else { return nil }
                guard let station = database.station(
                    forLookupCode: candidate.lookupCode,
                    eventRaw: candidate.eventRaw
                ) else {
                    continue
                }
                let color = color()
                let key = station.stationCode == "0" ? station.hexCode : station.stationCode
                var entry = pointCounts[key] ?? (station, 0, color, [])
                entry.count += 1
                entry.color = color
                entry.hits.append(
                    RideMapPointHit(
                        id: "\(card.id)|\(candidate.transaction.id.uuidString)|\(candidate.role)|\(key)",
                        cardID: card.id,
                        cardTitle: card.localizedDisplayTitle,
                        cardFamily: card.cardFamily,
                        role: candidate.role,
                        transaction: candidate.transaction
                    )
                )
                pointCounts[key] = entry
            }
            for candidate in routeCandidates(for: card) {
                guard !Task.isCancelled else { return nil }
                let startStation = database.station(
                    forLookupCode: candidate.startCode,
                    eventRaw: candidate.startEventRaw
                )
                let endStation = database.station(
                    forLookupCode: candidate.endCode,
                    eventRaw: candidate.endEventRaw
                )

                if candidate.addsEndpointHits, let startStation {
                    let color = color()
                    let key = startStation.stationCode == "0" ? startStation.hexCode : startStation.stationCode
                    var entry = pointCounts[key] ?? (startStation, 0, color, [])
                    entry.count += 1
                    entry.color = color
                    entry.hits.append(
                        RideMapPointHit(
                            id: "\(card.id)|\(candidate.transaction.id.uuidString)|start|\(key)",
                            cardID: card.id,
                            cardTitle: card.localizedDisplayTitle,
                            cardFamily: card.cardFamily,
                            role: "start",
                            transaction: candidate.transaction
                        )
                    )
                    pointCounts[key] = entry
                }
                if candidate.addsEndpointHits, let endStation {
                    let color = color()
                    let key = endStation.stationCode == "0" ? endStation.hexCode : endStation.stationCode
                    var entry = pointCounts[key] ?? (endStation, 0, color, [])
                    entry.count += 1
                    entry.color = color
                    entry.hits.append(
                        RideMapPointHit(
                            id: "\(card.id)|\(candidate.transaction.id.uuidString)|end|\(key)",
                            cardID: card.id,
                            cardTitle: card.localizedDisplayTitle,
                            cardFamily: card.cardFamily,
                            role: "end",
                            transaction: candidate.transaction
                        )
                    )
                    pointCounts[key] = entry
                }

                guard let startStation, let endStation else {
                    continue
                }

                let pathCoordinates = database.routeCoordinates(from: startStation.stationCode, to: endStation.stationCode)
                let coordinates = pathCoordinates.isEmpty ? [startStation.coordinate, endStation.coordinate] : pathCoordinates
                routes.append(
                    RideMapRoute(
                        id: "\(card.id)|\(candidate.transaction.id.uuidString)|\(candidate.startCode)|\(candidate.endCode)",
                        cardID: card.id,
                        cardTitle: card.localizedDisplayTitle,
                        cardFamily: card.cardFamily,
                        color: color(),
                        startPointID: startStation.stationCode == "0" ? startStation.hexCode : startStation.stationCode,
                        endPointID: endStation.stationCode == "0" ? endStation.hexCode : endStation.stationCode,
                        startName: candidate.startName ?? startStation.stationName,
                        endName: candidate.endName ?? endStation.stationName,
                        coordinates: coordinates,
                        transaction: candidate.transaction
                    )
                )
            }
        }

        guard !Task.isCancelled else { return nil }
        let points = pointCounts.map {
            RideMapPoint(
                id: $0.key,
                stationName: $0.value.station.stationName,
                coordinate: $0.value.station.coordinate,
                count: $0.value.count,
                color: $0.value.color,
                hits: $0.value.hits.sorted { lhs, rhs in
                    switch (lhs.transaction.date, rhs.transaction.date) {
                    case let (left?, right?) where left != right:
                        return left > right
                    case (_?, nil):
                        return true
                    case (nil, _?):
                        return false
                    default:
                        return lhs.id > rhs.id
                    }
                }
            )
        }
        .sorted { $0.count > $1.count }

        let sortedRoutes = routes.sorted { lhs, rhs in
            switch (lhs.transaction.date, rhs.transaction.date) {
            case let (leftDate?, rightDate?) where leftDate != rightDate:
                return leftDate > rightDate
            case (_?, nil):
                return true
            case (nil, _?):
                return false
            default:
                return lhs.id > rhs.id
            }
        }

        return RideMapScreenData(points: points, routes: sortedRoutes)
    }

    private func routeCandidates(for card: SavedCardRecord) -> [RideRouteCandidate] {
        // Decode each protocol with its own family; combined Octopus cards
        // still contain Chinese entry/exit events that can form routes.
        if let apps = card.applications, apps.contains(where: { $0.isTUnion || $0.isCityUnion }) {
            return tUnionRouteCandidates(for: card)
        }
        let brand = ICCardBrand.from(family: card.cardFamily)
        if brand.isKorean {
            return koreanRouteCandidates(for: card)
        }
        if brand == .tUnion {
            return tUnionRouteCandidates(for: card)
        }

        let source = card.transitHistory.isEmpty ? card.transactions : card.transitHistory + card.transactions
        var seen = Set<String>()
        var result: [RideRouteCandidate] = []
        for transaction in sortTransactionsByRecency(source) {
            let hasRoute = transaction.entryStationCode != nil && transaction.exitStationCode != nil
            if !hasRoute {
                continue
            }
            let key = [
                card.id,
                transaction.rawData ?? "",
                transaction.entryStationCode ?? "",
                transaction.exitStationCode ?? "",
                transaction.type,
                transaction.date?.ISO8601Format() ?? "",
                transaction.recordNumber.map(String.init) ?? "",
            ].joined(separator: "|")
            if seen.insert(key).inserted {
                result.append(
                    RideRouteCandidate(
                        transaction: transaction,
                        startCode: transaction.entryStationCode ?? "",
                        endCode: transaction.exitStationCode ?? "",
                        startName: transaction.entryStation,
                        endName: transaction.exitStation,
                        startEventRaw: nil,
                        endEventRaw: nil,
                        addsEndpointHits: true
                    )
                )
            }
        }
        return result
    }

    private func tUnionRouteCandidates(for card: SavedCardRecord) -> [RideRouteCandidate] {
        let chronological = card.transitHistory.sorted { lhs, rhs in
            switch (lhs.date, rhs.date) {
            case let (left?, right?) where left != right:
                return left < right
            case (_?, nil):
                return false
            case (nil, _?):
                return true
            default:
                return (lhs.recordNumber ?? 0) < (rhs.recordNumber ?? 0)
            }
        }

        var openEntry: TransitTransaction?
        var candidates: [RideRouteCandidate] = []

        for transaction in chronological {
            switch transaction.category {
            case .trainOn, .busOn:
                openEntry = transaction
            case .trainOff, .busOff:
                guard
                    let entry = openEntry,
                    let startCode = entry.entryStationCode,
                    let endCode = transaction.exitStationCode
                else {
                    continue
                }
                candidates.append(
                    RideRouteCandidate(
                        transaction: transaction,
                        startCode: startCode,
                        endCode: endCode,
                        startName: entry.entryStation,
                        endName: transaction.exitStation,
                        startEventRaw: nil,
                        endEventRaw: nil,
                        addsEndpointHits: true
                    )
                )
                openEntry = nil
            default:
                continue
            }
        }

        return candidates.reversed()
    }

    private func pointCandidates(for card: SavedCardRecord) -> [RidePointCandidate] {
        if ICCardBrand.from(family: card.cardFamily) == .clipper {
            var seen = Set<String>()
            return (card.transitHistory + card.transactions).compactMap { transaction in
                guard seen.insert(transaction.stableID).inserted,
                      (transaction.entryStationCode == nil) != (transaction.exitStationCode == nil),
                      let code = transaction.entryStationCode ?? transaction.exitStationCode else { return nil }
                return RidePointCandidate(transaction: transaction, lookupCode: code,
                    stationName: transaction.entryStation ?? transaction.exitStation, eventRaw: nil,
                    role: transaction.entryStationCode == nil ? "end" : "start")
            }
        }
        guard ICCardBrand.from(family: card.cardFamily).isKorean else { return [] }
        return koreanMapEvents(for: card).map { event in
            RidePointCandidate(
                transaction: event.transaction,
                lookupCode: event.locationCode,
                stationName: event.eventRaw == 0
                    ? event.transaction.entryStation
                    : event.transaction.exitStation,
                eventRaw: event.eventRaw,
                role: event.eventRaw == 0 ? "start" : "end"
            )
        }
    }

    private func koreanRouteCandidates(for card: SavedCardRecord) -> [RideRouteCandidate] {
        let events = koreanMapEvents(for: card)
            .filter { $0.timestamp != nil }
            .sorted { lhs, rhs in
                if lhs.timestamp != rhs.timestamp {
                    return lhs.timestamp! < rhs.timestamp!
                }
                return lhs.raw < rhs.raw
            }
        var usedAlightings = Set<Int>()
        var candidates: [RideRouteCandidate] = []

        for (index, boarding) in events.enumerated() where boarding.eventRaw == 0 {
            guard let boardedAt = boarding.timestamp else { continue }
            for candidateIndex in events.indices where candidateIndex > index {
                guard !usedAlightings.contains(candidateIndex) else { continue }
                let alighting = events[candidateIndex]
                guard alighting.eventRaw == 1, let alightedAt = alighting.timestamp else { continue }
                let interval = alightedAt.timeIntervalSince(boardedAt)
                if interval < 0 { continue }
                if interval > 8 * 60 * 60 { break }
                guard alighting.tripCounter == boarding.tripCounter else { continue }
                usedAlightings.insert(candidateIndex)
                candidates.append(
                    RideRouteCandidate(
                        transaction: alighting.transaction,
                        startCode: boarding.locationCode,
                        endCode: alighting.locationCode,
                        startName: boarding.transaction.entryStation,
                        endName: alighting.transaction.exitStation,
                        startEventRaw: boarding.eventRaw,
                        endEventRaw: alighting.eventRaw,
                        addsEndpointHits: false
                    )
                )
                break
            }
        }
        return candidates.reversed()
    }

    private func koreanMapEvents(for card: SavedCardRecord) -> [KoreanMapEvent] {
        let transactions = card.transitHistory + card.transactions
        var seenRaw = Set<String>()
        var events: [KoreanMapEvent] = []
        for transaction in transactions {
            guard let rawData = transaction.rawData else { continue }
            let raw = rawData.uppercased().filter(\.isHexDigit)
            guard seenRaw.insert(raw).inserted else { continue }
            let data = Data(hexString: raw)
            guard data.count >= KoreanTransitTimestampDecoder.recordLength else { continue }
            let record = data.count == KoreanTransitTimestampDecoder.recordLength
                ? data
                : data.subdata(in: 0..<KoreanTransitTimestampDecoder.recordLength)
            let eventRaw = Int(record[2])
            guard eventRaw == 0 || eventRaw == 1 else { continue }
            events.append(
                KoreanMapEvent(
                    transaction: transaction,
                    raw: record.hexString.uppercased(),
                    locationCode: record.subdata(in: 5..<11).hexString.uppercased(),
                    eventRaw: eventRaw,
                    tripCounter: Int(record[4]),
                    timestamp: KoreanTransitTimestampDecoder.decode(record)?.date
                )
            )
        }
        return events
    }
}
