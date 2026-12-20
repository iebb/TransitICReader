// Appended to the temporary copy of SavedCardDetailView.swift only.
#if DEBUG && targetEnvironment(simulator)
@main
struct PresetHost: App {
    init() {
        let bundle = Bundle.main
        let wallet = bundle.url(forResource: "Synthetic", withExtension: "json")!
        setenv("CARDBAL_SAMPLE_BACKUP", wallet.path, 1)
        precondition(ProcessInfo.processInfo.environment["CARDBAL_SAMPLE_BACKUP"] == wallet.path)

        // Seed before the real singleton or store can read the cache.
        let directory = RemoteCardFaceCatalog().directory
        try! FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let manifest = try! Data(contentsOf: bundle.url(forResource: "manifest", withExtension: "json")!)
        try! manifest.write(to: directory.appendingPathComponent("manifest.json"))
        for entry in try! JSONDecoder().decode(RemoteFaceManifest.self, from: manifest).entries {
            let png = bundle.bundleURL.appendingPathComponent(entry.token)
            try! Data(contentsOf: png).write(to: directory.appendingPathComponent(entry.token))
        }
        let catalog = RemoteCardFaceCatalog.shared
        precondition(catalog.manifest?.entries.count == 7)
        precondition(catalog.manifest!.entries.allSatisfy { catalog.cachedImage(for: $0.token) != nil })
        precondition(UIImage(named: "ezl") != nil)
    }

    var body: some Scene {
        WindowGroup { PickerLauncher().tint(.primary) }
    }
}

private struct PickerLauncher: View {
    @StateObject private var store = CardWalletStore()
    @State private var presenting = false
    @State private var photo: PhotosPickerItem?

    var body: some View {
        Button("Open card faces") { presenting = true }
            .accessibilityIdentifier("qa.open")
            .accessibilityValue(Text(verbatim: store.card(withID: "fixture")?.faceImageFileName ?? "none"))
            .sheet(isPresented: $presenting) {
                let picker = CardFacePickerSheet(cardID: "fixture", store: store, selectedPhotoItem: $photo, onCamera: {})
                if ProcessInfo.processInfo.environment["QA_NARROW_JA"] == "1" {
                    // Simulate the narrowest layout without changing the native screen size.
                    picker.frame(width: 320).environment(\.locale, Locale(identifier: "ja"))
                } else {
                    picker
                }
            }
    }
}
#endif
