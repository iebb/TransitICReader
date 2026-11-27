import SwiftUI
import Vision
import CoreImage
import CoreImage.CIFilterBuiltins

/// Result of card photo processing — carries both the auto-corrected and original images.
struct CardPhotoResult {
    let original: UIImage
    let autoCropped: UIImage?   // nil when no card rectangle was detected
    let didDetectCard: Bool
}

/// Automatically detects a card rectangle in a photo and applies perspective correction + quality enhancement.
enum CardPhotoProcessor {
    private static let ciContext = CIContext(options: [.useSoftwareRenderer: false])
    private static let cardAspectRatio: CGFloat = 27.0 / 17.0  // standard card W:H

    /// Process a captured photo and return both versions for the user to choose.
    static func process(_ image: UIImage) async -> CardPhotoResult {
        // Flat card artwork already fills its frame; inner graphics are not card edges.
        if isCardShaped(width: image.size.width, height: image.size.height) {
            return CardPhotoResult(original: image, autoCropped: nil, didDetectCard: false)
        }
        guard let cgImage = image.cgImage else {
            return CardPhotoResult(original: image, autoCropped: nil, didDetectCard: false)
        }

        // 1. Detect the card rectangle
        let corners = await detectRectangle(in: cgImage)

        guard let corners = corners else {
            return CardPhotoResult(original: image, autoCropped: nil, didDetectCard: false)
        }

        var ciImage = CIImage(cgImage: cgImage)
        let imageSize = ciImage.extent

        // 2. Map normalized Vision coordinates → pixel coordinates
        let tl = CGPoint(x: corners.topLeft.x * imageSize.width, y: corners.topLeft.y * imageSize.height)
        let tr = CGPoint(x: corners.topRight.x * imageSize.width, y: corners.topRight.y * imageSize.height)
        let bl = CGPoint(x: corners.bottomLeft.x * imageSize.width, y: corners.bottomLeft.y * imageSize.height)
        let br = CGPoint(x: corners.bottomRight.x * imageSize.width, y: corners.bottomRight.y * imageSize.height)

        // 3. Perspective correction from the 4 detected corners
        let correction = CIFilter.perspectiveCorrection()
        correction.inputImage = ciImage
        correction.topLeft = tl
        correction.topRight = tr
        correction.bottomLeft = bl
        correction.bottomRight = br
        if let corrected = correction.outputImage {
            ciImage = corrected
        }

        // 4. Detect orientation — if the corrected image is taller than wide, rotate 90° for landscape card
        let correctedExtent = ciImage.extent
        let detectedRatio = correctedExtent.width / correctedExtent.height
        if detectedRatio < 1.0 {
            // Portrait-oriented card detected → rotate to landscape
            ciImage = ciImage.oriented(.right)
        }

        // 5. Crop to exact 27:17 card aspect ratio
        ciImage = cropToCardAspect(ciImage)

        // 6. Enhance: sharpen + auto-adjust
        ciImage = enhance(ciImage)

        // 7. Render
        guard let outputCG = ciContext.createCGImage(ciImage, from: ciImage.extent) else {
            return CardPhotoResult(original: image, autoCropped: nil, didDetectCard: false)
        }
        let autoImage = UIImage(cgImage: outputCG)
        return CardPhotoResult(original: image, autoCropped: autoImage, didDetectCard: true)
    }

    static func isCardShaped(width: CGFloat, height: CGFloat) -> Bool {
        guard width > 0, height > 0 else { return false }
        return abs(width / height / cardAspectRatio - 1) < 0.03
    }

    private static func detectRectangle(in cgImage: CGImage) async -> VNRectangleObservation? {
        await withCheckedContinuation { continuation in
            let request = VNDetectRectanglesRequest { request, error in
                let observation = (request.results as? [VNRectangleObservation])?
                    .sorted(by: { $0.confidence > $1.confidence })
                    .first(where: { $0.confidence > 0.5 })
                continuation.resume(returning: observation)
            }
            request.minimumConfidence = 0.3
            request.maximumObservations = 5
            request.minimumAspectRatio = 0.5
            request.maximumAspectRatio = 0.8
            request.minimumSize = 0.15

            let handler = VNImageRequestHandler(cgImage: cgImage, options: [:])
            do {
                try handler.perform([request])
            } catch {
                continuation.resume(returning: nil)
            }
        }
    }

    /// Center-crop a CIImage to the standard card aspect ratio (27:17).
    private static func cropToCardAspect(_ image: CIImage) -> CIImage {
        let extent = image.extent
        let currentRatio = extent.width / extent.height
        let targetRatio = cardAspectRatio
        let cropRect: CGRect
        if currentRatio > targetRatio {
            // Too wide — crop width
            let newWidth = extent.height * targetRatio
            let xOffset = (extent.width - newWidth) / 2 + extent.origin.x
            cropRect = CGRect(x: xOffset, y: extent.origin.y, width: newWidth, height: extent.height)
        } else {
            // Too tall — crop height
            let newHeight = extent.width / targetRatio
            let yOffset = (extent.height - newHeight) / 2 + extent.origin.y
            cropRect = CGRect(x: extent.origin.x, y: yOffset, width: extent.width, height: newHeight)
        }
        return image.cropped(to: cropRect)
    }

    private static func enhance(_ image: CIImage) -> CIImage {
        var result = image

        // Shadow reduction: lift shadows without blowing highlights
        let toneCurve = CIFilter.toneCurve()
        toneCurve.inputImage = result
        toneCurve.point0 = CGPoint(x: 0.0, y: 0.04)  // Lift pure black
        toneCurve.point1 = CGPoint(x: 0.15, y: 0.22)  // Brighten shadows
        toneCurve.point2 = CGPoint(x: 0.5, y: 0.52)   // Slight midtone lift
        toneCurve.point3 = CGPoint(x: 0.85, y: 0.84)  // Keep highlights stable
        toneCurve.point4 = CGPoint(x: 1.0, y: 1.0)
        if let lifted = toneCurve.outputImage {
            result = lifted
        }

        // Edge-aware sharpening via unsharp mask
        let sharpen = CIFilter.unsharpMask()
        sharpen.inputImage = result
        sharpen.radius = 1.5
        sharpen.intensity = 0.6
        if let sharpened = sharpen.outputImage {
            result = sharpened
        }

        // Slight local contrast boost via color controls
        let colorControls = CIFilter.colorControls()
        colorControls.inputImage = result
        colorControls.contrast = 1.05
        colorControls.saturation = 1.05
        colorControls.brightness = 0.0
        if let adjusted = colorControls.outputImage {
            result = adjusted
        }

        return result
    }

    /// Extracts the most vivid "signature" color from the image — ignoring whites, silvers, grays, and blacks.
    static func dominantColor(of image: UIImage) -> Color? {
        guard let cgImage = image.cgImage else { return nil }
        let ciImage = CIImage(cgImage: cgImage)
        let ctx = CIContext()
        let sampleSize = 32
        var bitmap = [UInt8](repeating: 0, count: sampleSize * sampleSize * 4)
        ctx.render(ciImage, toBitmap: &bitmap, rowBytes: sampleSize * 4, bounds: CGRect(x: 0, y: 0, width: sampleSize, height: sampleSize), format: .RGBA8, colorSpace: nil)

        // Bucket colors by top 4 bits of each channel
        var buckets: [[Int]: (count: Int, rSum: Int, gSum: Int, bSum: Int)] = [:]
        for i in stride(from: 0, to: bitmap.count, by: 4) {
            let r = Int(bitmap[i])
            let g = Int(bitmap[i+1])
            let b = Int(bitmap[i+2])
            let key = [r >> 4, g >> 4, b >> 4]
            let existing = buckets[key] ?? (0, 0, 0, 0)
            buckets[key] = (existing.count + 1, existing.rSum + r, existing.gSum + g, existing.bSum + b)
        }

        // Score each bucket: saturation × count — pick the most vivid signature color
        var bestScore = 0.0
        var bestColor: (r: Double, g: Double, b: Double)?

        for bucket in buckets.values {
            guard bucket.count > 0 else { continue }
            let r = Double(bucket.rSum) / Double(bucket.count) / 255.0
            let g = Double(bucket.gSum) / Double(bucket.count) / 255.0
            let b = Double(bucket.bSum) / Double(bucket.count) / 255.0
            let lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
            let maxC = max(r, g, b)
            let minC = min(r, g, b)
            let sat = maxC > 0 ? (maxC - minC) / maxC : 0

            // Reject white → silver (bright and desaturated)
            if lum > 0.65 && sat < 0.20 { continue }
            // Reject dark grey → black (dim and desaturated)
            if lum < 0.20 && sat < 0.25 { continue }
            // Reject mid grays
            if sat < 0.15 { continue }

            let score = sat * Double(bucket.count)
            if score > bestScore {
                bestScore = score
                bestColor = (r, g, b)
            }
        }

        guard let c = bestColor else { return nil }
        return Color(red: c.r, green: c.g, blue: c.b)
    }
}

struct CardFaceLibraryView: View {
    @ObservedObject var store: CardWalletStore

    var body: some View {
        List {
            let assets = store.faceAssets()
            if assets.isEmpty {
                VStack(spacing: 20) {
                    Image(systemName: "photo.on.rectangle")
                        .font(.system(size: 64))
                        .foregroundStyle(.secondary)
                    Text("No Face Assets")
                        .font(.title2.bold())
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .listRowBackground(Color.clear)
            } else {
                ForEach(assets) { asset in
                    HStack {
                        if let img = store.loadFaceImage(fileName: asset.fileName) {
                            Image(uiImage: img)
                                .resizable()
                                .scaledToFit()
                                .frame(width: 80, height: 50)
                                .cornerRadius(8)
                        }
                        VStack(alignment: .leading) {
                            Text(asset.fileName)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            if store.isFaceAssetUsed(asset.fileName) {
                                Text("In Use")
                                    .font(.caption2)
                                    .padding(4)
                                    .background(Color.green.opacity(0.1))
                                    .cornerRadius(4)
                            }
                        }
                        Spacer()
                        if !store.isFaceAssetUsed(asset.fileName) {
                            Button(role: .destructive) { store.deleteFaceAsset(asset.fileName) } label: {
                                Image(systemName: "trash")
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("Face Library")
    }
}

struct EditableFaceImage: Identifiable {
    var id: ObjectIdentifier { ObjectIdentifier(image) }
    let image: UIImage

    init(image: UIImage) {
        self.image = image
    }
}

struct FaceImageEditorSheet: View {
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    let image: UIImage
    let autoCroppedImage: UIImage?   // nil = no card was detected
    let onCancel: () -> Void
    let onSave: (UIImage) -> Void

    @State private var isAutoMode: Bool = true
    @State private var offset: CGSize = .zero
    @State private var dragOffset: CGSize = .zero
    @State private var scale: CGFloat = 1.0
    @State private var lastScale: CGFloat = 1.0
    @State private var brightness: Double = 0.0
    @State private var contrast: Double = 1.0
    @State private var rotation: Double = 0.0
    @State private var vPerspective: Double = 0.0
    @State private var hPerspective: Double = 0.0
    @State private var activeTab: Int = 0 // 0: Crop, 1: Adjust, 2: Perspective
    @State private var hasAppliedAutoZoom = false
    @State private var toolsContentHeight: CGFloat = 0

    private let cardAspectRatio: CGFloat = 27.0 / 17.0
    private let cardWidth: CGFloat = 320
    private var cardHeight: CGFloat { cardWidth / cardAspectRatio }

    /// The image currently being edited — auto-cropped or original.
    private var activeImage: UIImage {
        (isAutoMode ? autoCroppedImage : nil) ?? image
    }

    /// Whether the user can toggle between auto/manual.
    private var canToggleAuto: Bool { autoCroppedImage != nil }

    var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()

                GeometryReader { proxy in
                    // Use the space offered to this sheet, including when bars move to a side.
                    let isWide = horizontalSizeClass == .regular && proxy.size.width >= 600
                    let layout = isWide
                        ? AnyLayout(HStackLayout(spacing: 0))
                        : AnyLayout(VStackLayout(spacing: 0))
                    let toolsHeight = min(toolsContentHeight, proxy.size.height * 0.5)

                    layout {
                        fittedPreview
                            .frame(maxWidth: .infinity, maxHeight: .infinity)

                        ScrollView {
                            editorControls
                                .background {
                                    GeometryReader { tools in
                                        Color.clear.preference(key: ToolsHeightKey.self, value: tools.size.height)
                                    }
                                }
                        }
                        .frame(minWidth: isWide ? 240 : nil,
                               idealWidth: isWide ? 280 : nil,
                               maxWidth: isWide ? 320 : .infinity)
                        .frame(height: isWide ? nil : toolsHeight)
                        .frame(maxHeight: isWide ? .infinity : nil)
                        .background(Color(uiColor: .systemBackground).colorScheme(.dark))
                    }
                    .frame(width: proxy.size.width, height: proxy.size.height)
                    .onPreferenceChange(ToolsHeightKey.self) { toolsContentHeight = $0 }
                }
            }
            .navigationTitle("Edit card face")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(action: onCancel) {
                        Label("Cancel", systemImage: "xmark")
                    }
                }
                ToolbarItem(placement: .navigationBarLeading) {
                    Button {
                        withAnimation {
                            rotation = (rotation + 90).truncatingRemainder(dividingBy: 360)
                        }
                    } label: {
                        Label("Rotate", systemImage: "rotate.right")
                            .foregroundStyle(.white)
                    }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(action: saveCroppedImage) {
                        Label("Save", systemImage: "checkmark")
                    }
                    .tint(.white)
                }
            }
            .toolbarBackground(.visible, for: .navigationBar)
            .toolbarColorScheme(.dark, for: .navigationBar)
            .onAppear {
                if !hasAppliedAutoZoom { applyAutoZoomIfNeeded() }
            }
            .onChange(of: isAutoMode) { _ in applyAutoZoomIfNeeded() }
        }
    }

    // MARK: - Adaptive Preview and Tools

    private struct ToolsHeightKey: PreferenceKey {
        static var defaultValue: CGFloat = 0
        static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
            value = max(value, nextValue())
        }
    }

    private var fittedPreview: some View {
        GeometryReader { proxy in
            // Editing and export stay in canonical coordinates; only presentation is fitted.
            let displayScale = max(0, min(1, (proxy.size.width - 32) / cardWidth,
                                           (proxy.size.height - 32) / cardHeight))
            let displayedWidth = cardWidth * displayScale
            let displayedHeight = cardHeight * displayScale

            ZStack {
                Color.clear.frame(width: cardWidth, height: cardHeight)
                    .overlay(renderableView)
                    .scaleEffect(displayScale)

                Color.black.opacity(0.5)
                    .mask(
                        Rectangle()
                            .overlay(
                                RoundedRectangle(cornerRadius: 20 * displayScale)
                                    .frame(width: displayedWidth, height: displayedHeight)
                                    .blendMode(.destinationOut)
                            )
                    )
                    .compositingGroup()

                RoundedRectangle(cornerRadius: 20 * displayScale)
                    .stroke(Color.white, lineWidth: 2)
                    .frame(width: displayedWidth, height: displayedHeight)
            }
            .frame(width: proxy.size.width, height: proxy.size.height)
            .clipped()
            .contentShape(Rectangle())
            .gesture(
                DragGesture()
                    .onChanged { value in
                        dragOffset = canonicalTranslation(value.translation, displayScale: displayScale)
                    }
                    .onEnded { value in
                        let delta = canonicalTranslation(value.translation, displayScale: displayScale)
                        offset = CGSize(width: offset.width + delta.width,
                                        height: offset.height + delta.height)
                        dragOffset = .zero
                    }
            )
            .simultaneousGesture(
                MagnificationGesture()
                    .onChanged { value in scale = lastScale * value }
                    .onEnded { _ in lastScale = scale }
            )
        }
    }

    private func canonicalTranslation(_ translation: CGSize, displayScale: CGFloat) -> CGSize {
        CGSize(width: translation.width / max(displayScale, 0.001),
               height: translation.height / max(displayScale, 0.001))
    }

    private var editorControls: some View {
        VStack(spacing: 12) {
            if canToggleAuto {
                autoManualToggle
            }

            if !isAutoMode || !canToggleAuto {
                Picker("Mode", selection: $activeTab) {
                    Image(systemName: "crop").tag(0)
                    Image(systemName: "slider.horizontal.3").tag(1)
                    Image(systemName: "skew").tag(2)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal)

                Group {
                    if activeTab == 0 {
                        cropControls
                    } else if activeTab == 1 {
                        adjustControls
                    } else {
                        perspectiveControls
                    }
                }
                .padding(.horizontal)
            } else {
                adjustControls
                    .padding(.horizontal)
            }

            Divider().background(Color.white.opacity(0.2))

            HStack {
                Spacer()
                Button(action: reset) {
                    Text("Reset").frame(minHeight: 44)
                }
                .foregroundStyle(.gray)
            }
            .padding(.horizontal)
            .padding(.bottom, 8)
        }
    }

    // MARK: - Auto / Manual Toggle

    @ViewBuilder
    private var autoManualToggle: some View {
        HStack(spacing: 12) {
            Button {
                withAnimation(.easeInOut(duration: 0.25)) { isAutoMode = true; resetTransforms() }
            } label: {
                HStack(spacing: 4) {
                    Image(systemName: "wand.and.stars")
                    Text("Auto")
                }
                .font(.subheadline.bold())
                .foregroundStyle(isAutoMode ? .white : .gray)
                .padding(.horizontal, 14).padding(.vertical, 7)
                .frame(minHeight: 44)
                .background(isAutoMode ? Color.accentColor : Color.white.opacity(0.1), in: Capsule())
            }

            Button {
                withAnimation(.easeInOut(duration: 0.25)) { isAutoMode = false; resetTransforms() }
            } label: {
                HStack(spacing: 4) {
                    Image(systemName: "hand.draw")
                    Text("Manual")
                }
                .font(.subheadline.bold())
                .foregroundStyle(!isAutoMode ? .white : .gray)
                .padding(.horizontal, 14).padding(.vertical, 7)
                .frame(minHeight: 44)
                .background(!isAutoMode ? Color.accentColor : Color.white.opacity(0.1), in: Capsule())
            }
        }
        .padding(.top, 8)
    }

    // MARK: - Controls

    @ViewBuilder
    private var cropControls: some View {
        VStack {
            Text("Zoom").font(.caption).foregroundStyle(.secondary)
            Slider(value: $scale, in: 0.5...8.0).tint(.white)
        }
    }

    @ViewBuilder
    private var adjustControls: some View {
        VStack(spacing: 8) {
            VStack(spacing: 0) {
                HStack {
                    Image(systemName: "sun.max.fill").font(.caption2).foregroundStyle(.secondary)
                    Text("Brightness").font(.caption2).foregroundStyle(.secondary)
                    Spacer()
                }
                Slider(value: $brightness, in: -0.5...0.5).tint(.white)
            }
            VStack(spacing: 0) {
                HStack {
                    Image(systemName: "circle.lefthalf.filled").font(.caption2).foregroundStyle(.secondary)
                    Text("Contrast").font(.caption2).foregroundStyle(.secondary)
                    Spacer()
                }
                Slider(value: $contrast, in: 0.5...1.5).tint(.white)
            }
        }
    }

    @ViewBuilder
    private var perspectiveControls: some View {
        VStack(spacing: 8) {
            VStack(spacing: 0) {
                HStack {
                    Image(systemName: "arrow.up.and.down.square").font(.caption2).foregroundStyle(.secondary)
                    #if os(iOS)
                    Text("Vertical").font(.caption2).foregroundStyle(.secondary)
                    #endif
                    Spacer()
                }
                Slider(value: $vPerspective, in: -0.3...0.3).tint(.white)
            }
            VStack(spacing: 0) {
                HStack {
                    Image(systemName: "arrow.left.and.right.square").font(.caption2).foregroundStyle(.secondary)
                    #if os(iOS)
                    Text("Horizontal").font(.caption2).foregroundStyle(.secondary)
                    #endif
                    Spacer()
                }
                Slider(value: $hPerspective, in: -0.3...0.3).tint(.white)
            }
        }
    }

    // MARK: - Auto Zoom

    /// Computes scale so `activeImage` fills the card guide frame, accounting for aspect ratio.
    private func autoFitScale(for img: UIImage) -> CGFloat {
        let imgW = img.size.width
        let imgH = img.size.height
        guard imgW > 0, imgH > 0 else { return 1.0 }
        let imgAspect = imgW / imgH
        // scaledToFill: the shorter dimension touches the frame edge
        if imgAspect > cardAspectRatio {
            // Image is wider → height is the limiting dimension
            return cardHeight / (cardWidth / imgAspect)
        } else {
            // Image is taller → width is the limiting dimension
            return cardWidth / (cardHeight * imgAspect)
        }
    }

    private func applyAutoZoomIfNeeded() {
        hasAppliedAutoZoom = true
        let fitScale: CGFloat
        if isAutoMode && canToggleAuto {
            // Auto mode: image is already perspective-corrected and cropped to card — show full, no extra zoom
            fitScale = 1.0
        } else {
            fitScale = autoFitScale(for: activeImage)
        }
        withAnimation(.easeInOut(duration: 0.25)) {
            scale = fitScale
            lastScale = fitScale
            offset = .zero
            dragOffset = .zero
        }
    }

    // MARK: - Reset

    private func resetTransforms() {
        offset = .zero
        dragOffset = .zero
        brightness = 0.0
        contrast = 1.0
        rotation = 0.0
        vPerspective = 0.0
        hPerspective = 0.0
        hasAppliedAutoZoom = false
        // Auto zoom will be triggered by onChange/onAppear
    }

    private func reset() {
        withAnimation {
            resetTransforms()
            isAutoMode = canToggleAuto
        }
        applyAutoZoomIfNeeded()
    }

    // MARK: - Renderable View

    @ViewBuilder
    private var renderableView: some View {
        Image(uiImage: activeImage)
            .resizable()
            .aspectRatio(contentMode: isAutoMode && canToggleAuto ? .fit : .fill)
            .brightness(brightness)
            .contrast(contrast)
            .rotationEffect(.degrees(rotation))
            .projectionEffect(perspectiveTransform)
            .scaleEffect(scale)
            .offset(CGSize(width: offset.width + dragOffset.width,
                           height: offset.height + dragOffset.height))
    }

    private var perspectiveTransform: ProjectionTransform {
        var transform = CATransform3DIdentity
        transform.m34 = -1.0 / 1000
        transform = CATransform3DRotate(transform, vPerspective, 1, 0, 0)
        transform = CATransform3DRotate(transform, hPerspective, 0, 1, 0)
        return ProjectionTransform(transform)
    }

    // MARK: - Save

    private func saveCroppedImage() {
        let renderer = ImageRenderer(content:
            renderableView
                .frame(width: cardWidth, height: cardHeight)
        )
        renderer.scale = 3.0
        guard let uiImage = renderer.uiImage else { onSave(activeImage); return }

        // Final sharpen pass for crisp output
        guard let ciInput = CIImage(image: uiImage) else { onSave(uiImage); return }
        let sharpen = CIFilter.unsharpMask()
        sharpen.inputImage = ciInput
        sharpen.radius = 1.0
        sharpen.intensity = 0.4
        guard let sharpened = sharpen.outputImage,
              let cgOut = CIContext().createCGImage(sharpened, from: sharpened.extent) else {
            onSave(uiImage); return
        }
        onSave(UIImage(cgImage: cgOut, scale: uiImage.scale, orientation: uiImage.imageOrientation))
    }
}

struct MarkerPreviewBadge: View {
    let card: SavedCardRecord

    var body: some View {
        ZStack {
            Group {
                if card.markerShape == .circle {
                    Circle()
                        .fill(card.markerColor.color)
                } else {
                    RoundedRectangle(cornerRadius: 5, style: .continuous)
                        .fill(card.markerColor.color)
                }
            }
            .frame(width: 24, height: 24)

            if let markerSymbolName = card.markerSymbolName {
                if markerSymbolName.hasPrefix("sf:") {
                    Image(systemName: String(markerSymbolName.dropFirst(3)))
                        .font(.system(size: 11, weight: .bold))
                } else if markerSymbolName.hasPrefix("txt:") {
                    Text(String(markerSymbolName.dropFirst(4)))
                        .font(.system(size: 11, weight: .bold, design: .rounded))
                }
            } else {
                Image(systemName: "slash.circle")
                    .font(.system(size: 11))
                    .foregroundStyle(.secondary)
            }
        }
        .foregroundStyle(card.markerOuterColor.color)
    }
}

struct MarkerEditorSheet: View {
    let cardID: String
    @ObservedObject var store: CardWalletStore
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            if let card = store.card(withID: cardID) {
                List {
                    Section {
                        Picker("Shape", selection: Binding(get: { card.markerShape }, set: { store.setMarkerShape($0, for: card.id) })) {
                            Text("Circle").tag(SavedCardMarkerShape.circle); Text("Square").tag(SavedCardMarkerShape.square)
                        }.pickerStyle(.segmented)
                    }
                    Section("Colors") {
                        ColorPicker("Shape Color", selection: Binding(get: { card.markerColor.color }, set: { store.setMarkerColor($0, for: card.id) }))
                        ColorPicker("Symbol Color", selection: Binding(get: { card.markerOuterColor.color }, set: { store.setMarkerOuterColor($0, for: card.id) }))
                    }

                    Section("Icon Symbol") {
                        let icons = [
                            "sf:bus.fill", "sf:tram.fill", "sf:train.side.front.car", "sf:ferry.fill", "sf:bicycle",
                            "sf:creditcard.fill", "sf:star.fill", "sf:heart.fill", "sf:tag.fill", "sf:briefcase.fill",
                            "sf:map.fill", "sf:mappin", "sf:house.fill", "sf:lock.fill", "sf:iphone", "sf:bolt.fill",
                            "sf:leaf.fill", "sf:ticket.fill", "sf:bag.fill", "sf:cart.fill", "sf:airplane",
                            "sf:antenna.radiowaves.left.and.right", "sf:camera.fill", "sf:flashlight.on.fill",
                            "sf:music.note", "sf:video.fill", "sf:gamecontroller.fill", "sf:building.fill",
                            "sf:fuelpump.fill", "sf:cup.and.saucer.fill", "sf:pawprint.fill", "sf:graduationcap.fill"
                        ]
                        let letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZ".map { "txt:\($0)" }
                        let numbers = "0123456789".map { "txt:\($0)" }
                        let candidates = icons + letters + numbers
                        
                        let columns = [GridItem(.adaptive(minimum: 44))]
                        LazyVGrid(columns: columns, spacing: 10) {
                            Button {
                                store.setMarkerSymbolName(nil, for: card.id)
                            } label: {
                                ZStack {
                                    if card.markerShape == .circle {
                                        Circle()
                                            .strokeBorder(Color.secondary, style: StrokeStyle(lineWidth: 1, dash: [4]))
                                    } else {
                                        RoundedRectangle(cornerRadius: 11, style: .continuous)
                                            .strokeBorder(Color.secondary, style: StrokeStyle(lineWidth: 1, dash: [4]))
                                    }
                                    Image(systemName: "slash.circle")
                                        .font(.title3)
                                        .foregroundStyle(.secondary)
                                }
                                .frame(width: 44, height: 44)
                            }
                            .buttonStyle(.plain)

                            ForEach(candidates, id: \.self) { id in
                                iconButton(id, card: card)
                            }
                        }
                        .padding(.vertical, 8)
                    }
                }
                .navigationTitle("Card Icon")
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) {
                        Button { dismiss() } label: {
                            Label("Done", systemImage: "checkmark")
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func iconButton(_ id: String, card: SavedCardRecord) -> some View {
        Button {
            store.setMarkerSymbolName(id, for: card.id)
        } label: {
            ZStack {
                let isSelected = id == card.markerSymbolName
                let shapeColor = isSelected ? card.markerColor.color : Color(uiColor: .secondarySystemFill)
                
                if card.markerShape == .circle {
                    Circle().fill(shapeColor)
                } else {
                    RoundedRectangle(cornerRadius: 11, style: .continuous).fill(shapeColor)
                }
                
                if id.hasPrefix("sf:") {
                    Image(systemName: String(id.dropFirst(3))).font(.title3)
                } else {
                    Text(String(id.dropFirst(4))).font(.title3.bold())
                }
            }
            .frame(width: 44, height: 44)
            .foregroundStyle(id == card.markerSymbolName ? card.markerOuterColor.color : .primary)
        }
        .buttonStyle(.plain)
    }
}

struct KeyValueRow: View {
    let title: String
    let value: String
    var body: some View {
        HStack {
            // Titles are English keys; look them up so rows follow the app language.
            Text(Localizer.localize(title)).foregroundStyle(.secondary)
            Spacer()
            Text(Localizer.localize(value)).multilineTextAlignment(.trailing).textSelection(.enabled)
        }
    }
}

/// The balance rows of the scan result and Card Information. An Octopus – China T-Union card
/// with a reported exchange rate shows both currencies and the rate; any other card keeps its
/// single Balance row.
struct BalanceRows: View {
    let balance: String
    let dual: DualCurrencyBalance?
    /// A qualification that changes what the balance means, such as CEPAS on-card value only.
    var scopeNote: String? = nil

    var body: some View {
        amountRows
        if let scopeNote {
            Text(Localizer.localize(scopeNote))
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
    }

    @ViewBuilder
    private var amountRows: some View {
        if let dual {
            KeyValueRow(title: "HKD Balance", value: balance)
            if let yuan = dual.yuanBalance {
                KeyValueRow(title: "CNY Balance", value: yuan).monospacedDigit()
            }
            KeyValueRow(title: "Exchange Rate", value: dual.rateText)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text(String(format: Localizer.localize("Exchange rate: 1 Hong Kong dollar equals %@ Chinese yuan."),
                                                dual.exchangeRate.rate)))
            if let validUntil = dual.exchangeRate.validUntil {
                let expired = dual.exchangeRate.isExpired()
                // Once the rate has expired the hour no longer matters, so the row keeps to one line.
                let date = Self.expiryText(validUntil, includeTime: !expired)
                if expired {
                    HStack {
                        Text(Localizer.localize("Rate Valid Until")).foregroundStyle(.secondary)
                        Spacer()
                        HStack(spacing: 4) {
                            Image(systemName: "exclamationmark.triangle.fill").font(.caption)
                            Text(String(format: Localizer.localize("Expired %@"), date)).multilineTextAlignment(.trailing)
                        }
                        .foregroundStyle(.orange)
                    }
                    .accessibilityElement(children: .combine)
                } else {
                    KeyValueRow(title: "Rate Valid Until", value: date)
                }
            }
        } else {
            KeyValueRow(title: "Balance", value: balance)
        }
    }

    /// The rate's expiry in Hong Kong time, as Octopus states it, to the minute it was given
    /// while it is still valid.
    private static func expiryText(_ date: Date, includeTime: Bool) -> String {
        let format = UserDefaults.standard.string(forKey: "dateFormat") ?? "yyyy-MM-dd"
        let formatter = DateFormatter()
        formatter.timeZone = OctopusExchangeRate.issuerTimeZone
        formatter.dateFormat = !includeTime ? format
            : format + ((format.contains("/") || format.contains("-")) ? " HH:mm" : ", HH:mm")
        return formatter.string(from: date)
    }
}

struct ImagePicker: UIViewControllerRepresentable {
    var sourceType: UIImagePickerController.SourceType = .camera
    var didFinish: (UIImage) -> Void
    var didCancel: (() -> Void)?

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let picker = UIImagePickerController()
        picker.delegate = context.coordinator
        picker.sourceType = sourceType
        return picker
    }

    func updateUIViewController(_ uiViewController: UIImagePickerController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        let parent: ImagePicker
        init(_ parent: ImagePicker) { self.parent = parent }
        func imagePickerController(_ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            if let image = info[.originalImage] as? UIImage { parent.didFinish(image) }
            picker.dismiss(animated: true)
        }
        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) {
            parent.didCancel?()
            picker.dismiss(animated: true)
        }
    }
}
struct QuickHistorySheet: View {
    let mode: HistoryMode
    let card: SavedCardRecord
    let store: CardWalletStore?
    @Environment(\.dismiss) private var dismiss

    enum HistoryMode {
        case transactions, transit
    }

    var body: some View {
        NavigationStack {
            SavedCardHistoryReader(card: card) { snapshot in
                CardHistoryList(mode: mode, card: card, store: store, snapshot: snapshot)
            }
            .navigationTitle(mode == .transactions ? "Transactions" : "Transit Activity")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button { dismiss() } label: {
                        Label("Done", systemImage: "checkmark")
                    }
                }
            }
        }
    }
}

/// The history list shared by the Quick History sheet and the wide Cards
/// layout's history pane, so rows, recency sorting, the transaction detail
/// sheet and swipe-to-delete with pending deletions are identical in both.
struct CardHistoryList: View {
    enum Appearance {
        /// The sheet's existing native list, unchanged.
        case sheet
        /// A grey rounded record group on the Cards screen's systemBackground.
        case pane
    }

    let mode: QuickHistorySheet.HistoryMode
    let card: SavedCardRecord
    let store: CardWalletStore?
    let snapshot: SavedCardHistorySnapshot?
    var appearance: Appearance = .sheet
    /// Passed to each row. Nil keeps the rows' own detail sheet (the Quick
    /// History sheet); the wide Cards pane presents it above its layout branch.
    var onOpenDetails: ((TransitTransaction) -> Void)? = nil
    @State private var pendingDeletions: Set<String> = []

    private var rowsAreCurrent: Bool { snapshot?.isCurrent(for: card) == true }

    private func delete(_ transaction: TransitTransaction, kind: RawHistoryKind, rawData: String,
                        from store: CardWalletStore) {
        guard rowsAreCurrent, let snapshot else { return }
        let checkCurrent = appearance == .pane
        if checkCurrent {
            guard let latest = store.card(withID: card.id), snapshot.isCurrent(for: latest) else { return }
        }
        pendingDeletions.insert(rawData)
        // Recheck at the deferred mutation too, in case the wallet changes
        // after the swipe action has already been accepted.
        store.deleteLocalRecord(cardID: card.id, kind: kind, rawData: rawData, sourceRecordIDs: transaction.sourceRecordIDs,
                                canDelete: { !checkCurrent || snapshot.isCurrent(for: $0) })
    }

    private var checkedOpenDetails: ((TransitTransaction) -> Void)? {
        guard let onOpenDetails else { return nil }
        return { transaction in
            guard rowsAreCurrent, let latest = store?.card(withID: card.id),
                  snapshot?.isCurrent(for: latest) == true else { return }
            onOpenDetails(transaction)
        }
    }

    @ViewBuilder
    var body: some View {
        switch appearance {
        case .sheet:
            list
        case .pane:
            list
                .listStyle(.insetGrouped)
                .scrollContentBackground(.hidden)
                .background(Color(uiColor: .systemBackground))
        }
    }

    private var list: some View {
        List {
            if snapshot == nil {
                ProgressView()
                    .modifier(HistoryRowBackground(appearance: appearance))
            } else if mode == .transactions {
                historySection(snapshot?.history.transactions ?? [], kind: .transactions)
            } else {
                historySection(snapshot?.history.transit ?? [], kind: .transit)
            }
        }
        .onChange(of: snapshot?.input) { _ in
            // Pending masks belong to the old decoded rows, not a new result
            // that may still contain a legitimate duplicate of the same raw row.
            if appearance == .pane { pendingDeletions.removeAll() }
        }
    }

    private func historySection(_ transactions: [TransitTransaction], kind: RawHistoryKind) -> some View {
        let canInteract = rowsAreCurrent
        let openDetails = checkedOpenDetails
        return Section {
            let rows = SavedCardHistoryRow.visible(transactions, hiding: pendingDeletions)
            if rows.isEmpty {
                Text("No records found").foregroundStyle(.secondary)
                    .modifier(HistoryRowBackground(appearance: appearance))
            } else {
                ForEach(rows) { row in
                    let tx = row.transaction
                    TransitTransactionRow(tx: tx, cardFamily: card.cardFamily, reportCard: card, onOpenDetails: openDetails)
                        .padding(.vertical, 4)
                        .modifier(HistoryRowBackground(appearance: appearance))
                        .disabled(!canInteract)
                        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                            if canInteract, let rawData = tx.rawData, let store {
                                Button(role: .destructive) {
                                    delete(tx, kind: kind, rawData: rawData, from: store)
                                } label: {
                                    Label("Delete", systemImage: "trash")
                                }
                            }
                        }
                }
            }
        }
    }
}

/// Pane rows use secondarySystemBackground; the sheet keeps its native rows.
private struct HistoryRowBackground: ViewModifier {
    let appearance: CardHistoryList.Appearance

    @ViewBuilder
    func body(content: Content) -> some View {
        switch appearance {
        case .sheet:
            content
        case .pane:
            content.listRowBackground(Color(uiColor: .secondarySystemBackground))
        }
    }
}

struct HistorySheetItem: Identifiable {
    let id = UUID()
    let mode: QuickHistorySheet.HistoryMode
    let card: SavedCardRecord
}

/// A transaction detail opened from the wide Cards history pane. It stores the
/// record values themselves, so the sheet stays resolvable after the pane that
/// opened it is removed (e.g. the device closes to the compact stack).
struct TransactionDetailSheetItem: Identifiable {
    let id = UUID()
    let cardID: String
    let tx: TransitTransaction
    let cardFamily: String?
    let reportCard: SavedCardRecord
}
