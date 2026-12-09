#if canImport(CoreNFC) && !targetEnvironment(macCatalyst)
import CoreNFC
#endif
import Combine
import UIKit
import Foundation
import os
import SwiftUI

@MainActor
final class NFCTransitReader: NSObject, ObservableObject {
    private var latestStatusKind: StatusKind = .idle
    private let logger = Logger(subsystem: "ad.neko.cardbal", category: "NFC")

    @Published private(set) var latestSnapshot: TransitCardSnapshot?
    @Published private(set) var statusMessage = String(localized: "Ready to scan.")
    @Published private(set) var isScanning = false
    @Published private(set) var isPreparingScan = false
    @Published private(set) var builtInReadiness = BuiltInNFCReadiness.shared.state

    #if !APPCLIP
    var isEnhancedFeliCaDecodingEnabled = false
    var checkIfCardAlreadyEnhanced: ((String) -> Bool)?

    #endif
    private let localOnly: Bool
    private var readinessObservation: AnyCancellable?
    private var pendingManualScan: Task<Void, Never>?

    #if canImport(CoreNFC) && !targetEnvironment(macCatalyst)
    private enum ScanPhase { case regular, octopus, mainland }
    private var phase: ScanPhase = .regular
    private var readsCompanionProtocol = false
    private var pendingPrimary: TransitCardSnapshot?
    private var restartForCompanion = false
    private var secondSideTimeout: Task<Void, Never>?
    private var readingSession: NFCTagReaderSession?
    private var session: NFCTagReaderSession?
    private var scanProgress: ScanProgress?
    private var pendingSuzhouPIN: ChineseLocalProtocol.SuzhouPIN?

    #endif

    #if !APPCLIP
    @Published private(set) var externalReaderNames: [String] = []
    @Published var selectedExternalReaderName = UserDefaults.standard.string(forKey: "selectedExternalReaderName") {
        didSet {
            UserDefaults.standard.set(selectedExternalReaderName, forKey: "selectedExternalReaderName")
            updateStatus(String(localized: "Ready to scan."), kind: .idle)
        }
    }
    @Published var prefersExternalReader = UserDefaults.standard.bool(forKey: "prefersExternalReader") {
        didSet {
            cancelPendingScan()
            UserDefaults.standard.set(prefersExternalReader, forKey: "prefersExternalReader")
            updateStatus(String(localized: "Ready to scan."), kind: .idle)
        }
    }
    private let externalReader = ExternalCardReader()
    private var externalScanTask: Task<Void, Never>?
    private var externalScanID: UUID?

    #endif
    init(localOnly: Bool = false) {
        #if APPCLIP
        self.localOnly = true
        #else
        self.localOnly = localOnly
        #endif
        super.init()
        readinessObservation = BuiltInNFCReadiness.shared.$state.sink { [weak self] in
            self?.builtInReadiness = $0
        }
        #if !APPCLIP
        if !localOnly {
            externalReader.observeReaders { [weak self] names in
                Task { @MainActor in self?.externalReaderNames = names }
            }
        }
        #endif
    }

    #if !APPCLIP
    var requiresExternalReader: Bool {
        #if targetEnvironment(macCatalyst)
        return true
        #else
        return UIDevice.current.userInterfaceIdiom == .pad
        #endif
    }
    /// At least one external smart-card reader is connected right now.
    var hasConnectedExternalReader: Bool { !externalReaderNames.isEmpty }
    /// On iPhone an external reader is used only while one is connected; with
    /// none connected the app reads with iPhone NFC, whatever was chosen before.
    var usesExternalReader: Bool {
        !localOnly && (requiresExternalReader || (prefersExternalReader && hasConnectedExternalReader))
    }
    #endif
    var scanReadiness: BuiltInNFCReadiness.State {
        #if !APPCLIP
        if usesExternalReader {
            let reader = try? ExternalReaderSelection.choose(preferred: selectedExternalReaderName, available: externalReaderNames)
            return reader == nil ? .unavailable : .available
        }
        #endif
        return builtInReadiness
    }

    @discardableResult
    func prepareBuiltInReadiness(acceptLateSuccess: Bool = false) async -> BuiltInNFCReadiness.State {
        #if !APPCLIP
        guard localOnly || !requiresExternalReader else { return .unavailable }
        #endif
        return await BuiltInNFCReadiness.shared.resolve(acceptLateSuccess: acceptLateSuccess)
    }

    var canRequestScan: Bool {
        guard !isScanning, !isPreparingScan else { return false }
        #if !APPCLIP
        if usesExternalReader { return scanReadiness == .available }
        #endif
        // Explicit scans may retry a failed/timed-out iPhone capability check.
        return true
    }

    func requestScan(options: CardPollingOption = [.iso18092, .iso14443, .iso15693],
                     suzhouPIN: ChineseLocalProtocol.SuzhouPIN? = nil,
                     onUnavailable: (() -> Void)? = nil) {
        guard canRequestScan else { return }
        if scanReadiness == .available {
            startScanning(options: options, suzhouPIN: suzhouPIN)
            return
        }
        guard UIApplication.shared.applicationState == .active else { return }
        isPreparingScan = true
        updateStatus(String(localized: "Ready to scan."), kind: .idle)
        pendingManualScan = Task { [weak self] in
            guard let self else { return }
            let resolved = await self.prepareBuiltInReadiness(acceptLateSuccess: true)
            guard !Task.isCancelled else { return }
            self.pendingManualScan = nil
            self.isPreparingScan = false
            guard UIApplication.shared.applicationState == .active else { return }
            #if !APPCLIP
            guard !self.usesExternalReader else { return }
            #endif
            if resolved == .available {
                self.startScanning(options: options, suzhouPIN: suzhouPIN)
            } else if let onUnavailable {
                onUnavailable()
            } else {
                let message = resolved == .unknown
                    ? String(localized: "Card scanning isn't available right now. Try again later.")
                    : String(localized: "NFC reading is not available.")
                self.updateStatus(message, kind: .error)
            }
        }
    }

    func cancelPendingScan() {
        pendingManualScan?.cancel()
        pendingManualScan = nil
        if isPreparingScan { isPreparingScan = false }
    }

    func startScanning(options: CardPollingOption = [.iso18092, .iso14443, .iso15693], suzhouPIN: ChineseLocalProtocol.SuzhouPIN? = nil) {
        guard !isScanning else { return }
        #if !APPCLIP
        if usesExternalReader {
            isScanning = true
            DebugLog.shared.log("Scan", "External reader scan started")
            updateStatus(String(localized: "Reading card on external reader…"), kind: .idle)
            let scanID = UUID()
            externalScanID = scanID
            externalScanTask = Task { [weak self] in
                guard let self else { return }
                let progress = ScanProgress { [weak self] message in
                    guard let self, self.externalScanID == scanID else { return }
                    self.updateStatus(message, kind: .idle)
                }
                // Runs before any queued step can apply, so the result stays.
                defer {
                    progress.finish()
                    if self.externalScanID == scanID {
                        self.isScanning = false
                        self.externalScanTask = nil
                        self.externalScanID = nil
                    }
                }
                do {
                    let snapshot = try await ScanProgress.$current.withValue(progress) {
                        try await ChineseLocalProtocol.$suzhouPIN.withValue(suzhouPIN) {
                            try await self.externalReader.scan(readerName: self.selectedExternalReaderName, options: options)
                        }
                    }
                    try Task.checkCancellation()
                    guard self.externalScanID == scanID else { return }
                    DebugLog.shared.log("Scan", "External reader: read \(snapshot.cardFamily)")
                    self.latestSnapshot = snapshot
                    self.updateStatus(String(localized: "Read successful: ") + snapshot.cardFamily, kind: .success)
                } catch is CancellationError {
                    guard self.externalScanID == scanID else { return }
                    DebugLog.shared.log("Scan", "External reader scan cancelled")
                    self.updateStatus(String(localized: "Scan cancelled."), kind: .idle)
                } catch {
                    guard self.externalScanID == scanID else { return }
                    DebugLog.shared.log("Scan", "External reader scan failed: " + DebugLog.describe(error))
                    let message = (error as? NFCTestError) != nil
                        ? String(localized: "Could not read any supported transit card data.") : error.localizedDescription
                    self.updateStatus(message, kind: .error)
                }
            }
            return
        }
        #endif
        #if canImport(CoreNFC) && !targetEnvironment(macCatalyst)
        var nativeOptions: NFCTagReaderSession.PollingOption = []
        if options.contains(.iso18092) { nativeOptions.insert(.iso18092) }
        if options.contains(.iso14443) { nativeOptions.insert(.iso14443) }
        if options.contains(.iso15693) { nativeOptions.insert(.iso15693) }
        pendingSuzhouPIN = suzhouPIN
        startInternalScanning(options: nativeOptions)
        #else
        updateStatus(ExternalReaderError.noReader.localizedDescription, kind: .error)
        #endif
    }

    #if !APPCLIP
    func cancelExternalScan() {
        externalScanID = nil
        externalScanTask?.cancel()
        externalScanTask = nil
        isScanning = false
    }
    #endif

    func clearResult() { latestSnapshot = nil }

    func cancelScanning() {
        cancelPendingScan()
        #if !APPCLIP
        cancelExternalScan()
        #endif
        #if canImport(CoreNFC) && !targetEnvironment(macCatalyst)
        let active = session
        session = nil
        resetScan()
        active?.invalidate()
        #endif
        updateStatus(String(localized: "Scan cancelled."), kind: .idle)
    }

    var hasScanError: Bool { latestStatusKind == .error }


    var showsScanStatus: Bool { isScanning || latestStatusKind == .error }

    var statusSymbol: String {
        switch latestStatusKind {
        case .idle: return "dot.radiowaves.left.and.right"
        case .success: return "checkmark.circle.fill"
        case .error: return "exclamationmark.triangle.fill"
        }
    }

    var statusColor: Color {
        switch latestStatusKind {
        case .idle: return .secondary
        case .success: return .green
        case .error: return .orange
        }
    }

    private func updateStatus(_ message: String, kind: StatusKind) {
        statusMessage = Localizer.localize(message)
        latestStatusKind = kind
        #if !APPCLIP
        logger.log("Status: \(message, privacy: .public)")
        #endif
    }


    #if canImport(CoreNFC) && !targetEnvironment(macCatalyst)
    private func startInternalScanning(options: NFCTagReaderSession.PollingOption = [.iso18092, .iso14443, .iso15693]) {
        guard !isScanning else { return }
        guard builtInReadiness == .available else {
            pendingSuzhouPIN = nil
            return
        }
        phase = .regular
        readsCompanionProtocol = !localOnly && options.contains([.iso18092, .iso14443])
        beginScanning(options: options)
    }

    private func beginScanning(options: NFCTagReaderSession.PollingOption) {
        let newSession: NFCTagReaderSession?
        if #available(iOS 26.4, *), phase != .regular {
            newSession = NFCTagReaderSession(configuration: dualConfiguration(), delegate: self, queue: nil)
        } else {
            newSession = NFCTagReaderSession(pollingOption: options, delegate: self, queue: nil)
        }
        guard let newSession else {
            DebugLog.shared.log("Scan", "Scan not started: unable to start session")
            if let pendingPrimary { latestSnapshot = pendingPrimary }
            resetScan()
            updateStatus("Unable to start session.", kind: .error)
            return
        }
        self.session = newSession
        isScanning = true
        let protocols: [(NFCTagReaderSession.PollingOption, String)] = [(.iso18092, "FeliCa"), (.iso14443, "ISO 14443"), (.iso15693, "ISO 15693")]
        let polled = protocols.filter { options.contains($0.0) }.map(\.1).joined(separator: ", ")
        DebugLog.shared.log("Scan", phase == .regular
            ? "Scan session started; polling \(polled.isEmpty ? "nothing" : polled)"
            : "Second-interface session started; polling \(phase == .mainland ? "ISO 14443" : "FeliCa 8008")")
        let message = phase == .regular
            ? String(localized: "Hold your iPhone near a transit card.")
            : String(localized: "Keep the same card near your iPhone while reading finishes.")
        newSession.alertMessage = Localizer.localize(message)
        updateStatus(message, kind: .idle)
        newSession.begin()
        if phase != .regular { scheduleSecondSideTimeout(for: newSession) }
    }

    @available(iOS 26.4, *)
    private func dualConfiguration() -> NFCTagReaderSession.Configuration {
        NFCTagReaderSession.Configuration(
            pollingOption: phase == .mainland ? [.iso14443] : [.iso18092],
            iso7816SelectIdentifiers: [CityUnionDecoder.applicationAID, TUnionDecoder.applicationAID] + ChineseLocalProtocol.Kind.lingnan.aids,
            feliCaSystemCodes: ["8008"]
        )
    }

    private func restartPolling(_ session: NFCTagReaderSession) {
        if #available(iOS 26.4, *), phase != .regular {
            session.restartPolling(configuration: dualConfiguration())
        } else {
            session.restartPolling()
        }
    }

    /// How long to look for a dual card's other interface. A real dual Octopus/T-Union card showed
    /// its other side about 0.13 s after polling restarted. Mainland cards pay this whole wait;
    /// Octopus cards only wait when the service reported an exchange rate.
    static let secondSideWait: Duration = .seconds(2)

    private func scheduleSecondSideTimeout(for session: NFCTagReaderSession) {
        secondSideTimeout?.cancel()
        secondSideTimeout = Task { @MainActor [weak self] in
            do { try await Task.sleep(for: Self.secondSideWait) } catch { return }
            guard let self, self.session === session, self.phase != .regular else { return }
            DebugLog.shared.log("Scan", "No second interface within \(Self.secondSideWait.components.seconds) s")
            self.finishPartial(session: session)
        }
    }

    /// Shows reading steps on this session's sheet and in the app status.
    private func beginProgress(for session: NFCTagReaderSession) -> ScanProgress {
        endProgress()
        let progress = ScanProgress { [weak self] message in
            guard let self, self.session === session else { return }
            session.alertMessage = Localizer.localize(message)
            self.updateStatus(message, kind: .idle)
        }
        scanProgress = progress
        return progress
    }

    /// Final, error and prompt lines replace any step still pending.
    private func endProgress() {
        scanProgress?.finish()
        scanProgress = nil
    }

    private func resetScan() {
        pendingSuzhouPIN = nil
        endProgress()
        secondSideTimeout?.cancel()
        secondSideTimeout = nil
        pendingPrimary = nil
        restartForCompanion = false
        phase = .regular
        readsCompanionProtocol = false
        readingSession = nil
        isScanning = false
    }


    private func finish(with snapshot: TransitCardSnapshot, session: NFCTagReaderSession) {
        guard self.session === session else { return }
        DebugLog.shared.log("Scan", "Finished: \(snapshot.cardFamily), \(snapshot.applicationSnapshots.count) application(s), "
                            + "balance \(snapshot.balanceText == nil ? "not available" : "shown")")
        latestSnapshot = snapshot
        updateStatus("Read successful: \(snapshot.cardFamily)", kind: .success)
        self.session = nil
        resetScan()
        session.alertMessage = Localizer.localize(ScanStep.done.message)
        session.invalidate()
    }

    private func finishPartial(session: NFCTagReaderSession, alreadyInvalidated: Bool = false) {
        guard self.session === session, let pendingPrimary else { return }
        DebugLog.shared.log("Scan", "Finished with the first interface only: \(pendingPrimary.cardFamily)")
        latestSnapshot = pendingPrimary
        updateStatus("Read successful: \(pendingPrimary.cardFamily)", kind: .success)
        self.session = nil
        resetScan()
        if !alreadyInvalidated {
            session.alertMessage = Localizer.localize(ScanStep.done.message)
            session.invalidate()
        }
    }

    private func fail(_ message: String, session: NFCTagReaderSession) {
        guard self.session === session else { return }
        if pendingPrimary != nil {
            DebugLog.shared.log("Scan", "Second interface failed: \(message)")
            finishPartial(session: session)
            return
        }
        DebugLog.shared.log("Scan", "Failed: \(message)")
        updateStatus(message, kind: .error)
        self.session = nil
        resetScan()
        session.invalidate(errorMessage: message)
    }

    private func accept(_ snapshot: TransitCardSnapshot, session: NFCTagReaderSession) {
        guard self.session === session else { return }
        let hasOctopus = snapshot.applicationSnapshots.contains(where: \.isOctopus)
        // Lingnan Pass pairs like T-Union: older 岭南通·八达通 cards carry it beside Octopus.
        let hasMainland = snapshot.applicationSnapshots.contains(where: { $0.isTUnion || $0.isCityUnion || $0.isLingnan })
        switch phase {
        case .regular:
            guard readsCompanionProtocol, hasOctopus != hasMainland,
                  !snapshot.applicationSnapshots.contains(where: { $0.systemCode == "8005" }),
                  !snapshot.applicationSnapshots.contains(where: \.isMacauPass) else {
                finish(with: snapshot, session: session)
                return
            }
            // Read Octopus first. Only a card the Octopus service gave a mainland exchange rate
            // has a China T-Union side, so any other Octopus card finishes without waiting.
            if hasOctopus && !snapshot.applicationSnapshots.contains(where: { $0.isOctopus && $0.exchangeRate != nil }) {
                DebugLog.shared.log("Scan", "No exchange rate for this Octopus card; not checking for a mainland interface")
                finish(with: snapshot, session: session)
                return
            }
            // The ordinary scan reads either interface first, then checks the
            // other protocol while the user keeps the same physical card in place.
            pendingPrimary = snapshot
            phase = hasOctopus ? .mainland : .octopus
            DebugLog.shared.log("Scan", "First interface read (\(snapshot.cardFamily)); checking the "
                                + (hasOctopus ? "mainland ISO 7816" : "Octopus FeliCa") + " interface of the same card")
            endProgress()
            let message = String(localized: "Keep the same card near your iPhone while reading finishes.")
            updateStatus(message, kind: .idle)
            session.alertMessage = Localizer.localize(message)
            if #available(iOS 26.4, *) {
                restartPolling(session)
                scheduleSecondSideTimeout(for: session)
            } else {
                // Only start the next reader after the old one has invalidated.
                restartForCompanion = true
                session.invalidate()
            }
        case .octopus, .mainland:
            guard let pendingPrimary,
                  phase == .octopus ? hasOctopus : hasMainland,
                  let combined = TransitCardSnapshot.combining([pendingPrimary, snapshot]) else {
                DebugLog.shared.log("Scan", "Second interface read \(snapshot.cardFamily), which does not pair with the first")
                finishPartial(session: session)
                return
            }
            DebugLog.shared.log("Scan", "Second interface read (\(snapshot.cardFamily)); combined")
            finish(with: combined, session: session)
        }
    }
    #endif
}

#if canImport(CoreNFC) && !targetEnvironment(macCatalyst)
extension NFCTransitReader: NFCTagReaderSessionDelegate {
    nonisolated func tagReaderSessionDidBecomeActive(_ session: NFCTagReaderSession) {
        #if !APPCLIP
        logger.log("NFC session active.")
        #endif
        DebugLog.shared.log("Scan", "Session active")
    }

    nonisolated func tagReaderSession(_ session: NFCTagReaderSession, didInvalidateWithError error: Error) {
        Task { @MainActor in
            guard self.session === session else { return }
            DebugLog.shared.log("Scan", "Session invalidated: " + DebugLog.describe(error))
            if self.restartForCompanion {
                guard UIApplication.shared.applicationState != .background else {
                    self.finishPartial(session: session, alreadyInvalidated: true)
                    return
                }
                self.restartForCompanion = false
                self.session = nil
                self.beginScanning(options: self.phase == .mainland ? [.iso14443] : [.iso18092])
                return
            }
            if self.pendingPrimary != nil {
                self.finishPartial(session: session, alreadyInvalidated: true)
                return
            }
            self.session = nil
            self.resetScan()
            if (error as NSError).code == 200 {
                self.updateStatus(String(localized: "Ready to scan."), kind: .idle)
            } else {
                self.updateStatus("Session invalidated: \(error.localizedDescription)", kind: .error)
            }
        }
    }

    nonisolated func tagReaderSession(_ session: NFCTagReaderSession, didDetect tags: [NFCTag]) {
        Task { @MainActor in
            guard self.session === session, self.isScanning, self.readingSession !== session, !tags.isEmpty else { return }
            // One dual-protocol card may be reported once per technology.
            // Start with its FeliCa interface and discover ISO afresh after the
            // protocol switch. Two discoveries of the same type remain ambiguous.
            let felicaTags = tags.filter { if case .feliCa = $0 { return true }; return false }
            let isoTags = tags.filter { if case .iso7816 = $0 { return true }; return false }
            let dualDiscovery = self.phase == .regular && self.readsCompanionProtocol
                && tags.count == 2 && felicaTags.count == 1 && isoTags.count == 1
            guard (tags.count == 1 || dualDiscovery),
                  let tag = dualDiscovery ? felicaTags.first : tags.first else {
                DebugLog.shared.log("Scan", "Detected \(tags.count) tags (\(felicaTags.count) FeliCa, \(isoTags.count) ISO 7816, "
                                    + "\(tags.count - felicaTags.count - isoTags.count) other); asking for one card")
                self.endProgress()
                session.alertMessage = String(localized: "Present only one transit card.")
                self.restartPolling(session)
                return
            }
            self.readingSession = session
            let suzhouPIN = self.pendingSuzhouPIN
            self.pendingSuzhouPIN = nil
            defer {
                if self.readingSession === session { self.readingSession = nil }
            }
            self.secondSideTimeout?.cancel()
            DebugLog.shared.log("Scan", "Tag detected: " + self.describeDetectedTag(tag)
                                + (dualDiscovery ? " (with an ISO 7816 interface)" : ""))
            do {
                try await session.connect(to: tag)
                guard self.session === session else { return }
                guard let cardTag = CardTag(tag) else {
                    DebugLog.shared.log("Scan", "Tag type not supported")
                    self.fail("Could not read any supported transit card data.", session: session)
                    return
                }
                let progress = self.beginProgress(for: session)
                // The second-side line stays until that side's first step.
                if self.phase == .regular { progress.report(.found) }
                // The mainland side tries City Union / T-Union first, as before; Lingnan Pass only when they are absent.
                var decoders: [TransitCardDecoder.Type] = phase == .mainland
                    ? [ChineseTransitDecoder.self, ChineseLocalDecoder.self]
                    : phase == .octopus ? [OctopusFeliCaDecoder.self] : [
                        CEPASDecoder.self, MacauPassDecoder.self, ClipperDecoder.self, ClipperUltralightDecoder.self,
                        StoredValueDecoder.self, TianfuTongDecoder.self, ChineseTransitDecoder.self, CalypsoDecoder.self, KSX6924Decoder.self,
                        // After the 2.5.2 ISO readers: its SELECTs must not disturb a City Union / T-Union read.
                        ChineseLocalDecoder.self,
                        EdyDecoder.self, WAONDecoder.self, NanacoDecoder.self, JapaneseICDecoder.self
                    ]
                #if !APPCLIP
                // Madrid cards are read online, after the public DESFire layouts.
                if phase == .regular,
                   let index = decoders.firstIndex(where: { ObjectIdentifier($0) == ObjectIdentifier(StoredValueDecoder.self) }) {
                    decoders.insert(MadridTTPDecoder.self, at: index + 1)
                }
                #endif
                // When the phone found the card by a Calypso application (La Carte),
                // read it before decoders that open other applications on the card.
                if phase == .regular, CalypsoDecoder.isPreselected(cardTag),
                   let index = decoders.firstIndex(where: { ObjectIdentifier($0) == ObjectIdentifier(CalypsoDecoder.self) }) {
                    decoders.insert(decoders.remove(at: index), at: 0)
                }
                var snapshot: TransitCardSnapshot?
                var declined: [String] = []
                for decoder in decoders {
                    guard self.session === session else { return }
                    let canDecode = await decoder.canDecode(tag: cardTag)
                    guard self.session === session else { return }
                    guard canDecode else {
                        declined.append(String(describing: decoder))
                        continue
                    }
                    do {
                        snapshot = try await CardReadPolicy.$localOnly.withValue(self.localOnly) {
                            try await ScanProgress.$current.withValue(progress) {
                                try await ChineseLocalProtocol.$suzhouPIN.withValue(suzhouPIN) {
                                    try await decoder.decode(tag: cardTag, scannedAt: Date())
                                }
                            }
                        }
                        guard self.session === session else { return }
                        DebugLog.shared.log("Scan", "\(decoder): read \(snapshot?.cardFamily ?? "card")")
                        break
                    } catch {
                        DebugLog.shared.log("Scan", "\(decoder): " + DebugLog.describe(error))
                    }
                }
                guard self.session === session else { return }
                if !declined.isEmpty {
                    DebugLog.shared.log("Scan", "Not for this tag: " + declined.joined(separator: ", "))
                }
                // A card with a local application beside City Union / T-Union keeps both views.
                if phase == .regular, let primary = snapshot {
                    snapshot = await ScanProgress.$current.withValue(progress) {
                        await ChineseLocalDecoder.addingLocalApplication(to: primary, tag: cardTag)
                    }
                }
                    guard self.session === session else { return }
                    #if !APPCLIP
                    if let detectedSnapshot = snapshot,
                       detectedSnapshot.technology == "FeliCa",
                       detectedSnapshot.systemCode == "0003",
                       case .feliCa(let feliCa) = tag {

                        let isEnhanced = !localOnly && isEnhancedFeliCaDecodingEnabled
                        if isEnhanced {
                            let storageIdentifier = "FeliCa|\(detectedSnapshot.rawIdentifierValue)"
                            let alreadyDecoded = checkIfCardAlreadyEnhanced?(storageIdentifier) ?? false
                            if !alreadyDecoded {
                                progress.report(.details)
                                let serial = try? await performEnhancedFeliCaHandshake(tag: feliCa)
                                DebugLog.shared.log("Scan", "Enhanced FeliCa details " + (serial == nil ? "not available" : "read"))
                                if let sn = serial {
                                    let systemCodes = (try? await feliCa.requestSystemCode().map { $0.hexString.uppercased() }) ?? [detectedSnapshot.systemCode ?? "0003"]
                                    let detectedBrand = FeliCaProfile.all[0].detectedBrand(using: systemCodes, realSN: sn)

                                    var updatedFields = detectedSnapshot.resultFields
                                    if let index = updatedFields.firstIndex(where: { $0.title == "Detected Type" }) {
                                        updatedFields[index] = ResultField(title: "Detected Type", value: detectedBrand)
                                    }

                                    snapshot = TransitCardSnapshot(
                                        technology: detectedSnapshot.technology,
                                        cardFamily: detectedBrand,
                                        identifierLabel: detectedSnapshot.identifierLabel,
                                        identifierValue: detectedSnapshot.identifierValue,
                                        rawIdentifierValue: detectedSnapshot.rawIdentifierValue,
                                        pmm: detectedSnapshot.pmm,
                                        systemCode: detectedSnapshot.systemCode,
                                        selectedAID: detectedSnapshot.selectedAID,
                                        balanceText: detectedSnapshot.balanceText,
                                        balanceDetail: detectedSnapshot.balanceDetail,
                                        realSerialNumber: sn,
                                        region: detectedSnapshot.region,
                                        resultFields: updatedFields,
                                        rawSections: detectedSnapshot.rawSections,
                                        rawTransactions: detectedSnapshot.rawTransactions,
                                        rawTransitHistory: detectedSnapshot.rawTransitHistory,
                                        scannedAt: detectedSnapshot.scannedAt
                                    )
                                }
                            }
                        }
                    }

                    #endif

                guard self.session === session else { return }
                if dualDiscovery && snapshot?.applicationSnapshots.contains(where: \.isOctopus) != true {
                    DebugLog.shared.log("Scan", "FeliCa side of the two tags is not Octopus; asking for one card")
                    self.endProgress()
                    session.alertMessage = String(localized: "Present only one transit card.")
                    self.restartPolling(session)
                } else if let snapshot {
                    progress.report(.finishing)
                    self.accept(snapshot, session: session)
                } else {
                    self.fail("Could not read any supported transit card data.", session: session)
                }
            } catch {
                DebugLog.shared.log("Scan", "Tag read failed: " + DebugLog.describe(error))
                self.fail(error.localizedDescription, session: session)
            }
        }
    }
}

 #if !APPCLIP
extension NFCTransitReader {
    private func performEnhancedFeliCaHandshake(tag: any NFCFeliCaTag) async throws -> String? {
        guard let authServerURL = URL(string: "https://felica-auth.nyaa.ws/mutual-authentication") else {
            return nil
        }

        let idm = tag.currentIDm.hexString.uppercased()
        let (pmmData, _) = try await tag.polling(
            systemCode: Data(hexString: "0003"),
            requestCode: .noRequest,
            timeSlot: .max1
        )
        let pmm = pmmData.hexString.uppercased()

        let payload: [String: Any] = [
            "idm": idm,
            "pmm": pmm,
            "system_code": 0x0003,
            "areas": [0x0000, 0x0040, 0x0800, 0x0FC0, 0x1000],
            "services": [0x0048, 0x0088, 0x0810, 0x08C8, 0x090C, 0x1008, 0x1048, 0x108C, 0x10C8]
        ]

        var currentPayload = payload
        var sessionID: String?

        while true {
            var request = URLRequest(url: authServerURL)
            request.httpMethod = "POST"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONSerialization.data(withJSONObject: currentPayload)

            let (data, response) = try await URLSession.shared.data(for: request)
            guard let httpResponse = response as? HTTPURLResponse,
                  (200...299).contains(httpResponse.statusCode),
                  let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                return nil
            }

            if let receivedSessionID = json["session_id"] as? String {
                sessionID = receivedSessionID
            }

            let step = json["step"] as? String
            if step == "auth1" || step == "auth2" {
                guard let commandInfo = json["command"] as? [String: Any],
                      let frameHex = commandInfo["frame"] as? String else {
                    return nil
                }

                let frameData = Data(hexString: frameHex)
                let cardResponse = try await tag.sendFeliCaCommand(commandPacket: frameData)
                currentPayload = [
                    "session_id": sessionID ?? "",
                    "card_response": cardResponse.hexString.uppercased()
                ]
            } else if step == "complete" {
                if let result = json["result"] as? [String: Any],
                   let issueIDHex = result["issue_id"] as? String ?? result["idi"] as? String {
                    return formatFeliCaIDi(Data(hexString: issueIDHex))
                }
                return nil
            } else {
                return nil
            }
        }
    }
}

#endif

extension NFCTransitReader {
    /// Tag type, FeliCa system code and a shortened identifier for the debug log.
    private func describeDetectedTag(_ tag: NFCTag) -> String {
        switch tag {
        case .feliCa(let card):
            return "FeliCa, system \(card.currentSystemCode.hexString), IDm \(DebugLog.shortened(card.currentIDm))"
        case .iso7816(let card):
            let aid = card.initialSelectedAID.isEmpty ? "none" : card.initialSelectedAID
            return "ISO 7816, initial AID \(aid), UID \(DebugLog.shortened(card.identifier))"
        case .miFare(let card):
            let family: String
            switch card.mifareFamily {
            case .ultralight: family = "Ultralight"
            case .plus: family = "Plus"
            case .desfire: family = "DESFire"
            default: family = "unknown family"
            }
            return "MiFare \(family), UID \(DebugLog.shortened(card.identifier))"
        case .iso15693(let card):
            return "ISO 15693, UID \(DebugLog.shortened(card.identifier))"
        @unknown default:
            return "unknown tag type"
        }
    }
}

extension NFCFeliCaTag {
    func polling(systemCode: Data, requestCode: NFCFeliCaPollingRequestCode, timeSlot: NFCFeliCaPollingTimeSlot) async throws -> (Data, Data) {
        try await withCheckedThrowingContinuation { continuation in
            self.polling(systemCode: systemCode, requestCode: requestCode, timeSlot: timeSlot) { idm, pmm, error in
                if let error {
                    continuation.resume(throwing: error)
                } else {
                    continuation.resume(returning: (idm, pmm))
                }
            }
        }
    }
}

#endif
