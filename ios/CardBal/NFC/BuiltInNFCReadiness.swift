import Foundation

#if canImport(CoreNFC) && !targetEnvironment(macCatalyst)
import CoreNFC
#endif

/// Process-local hardware capability, not whether a particular scan will succeed.
@MainActor
final class BuiltInNFCReadiness {
    enum State: Sendable {
        case unknown, available, unavailable
    }

    static let shared = BuiltInNFCReadiness {
        #if canImport(CoreNFC) && !targetEnvironment(macCatalyst) && os(iOS)
        NFCTagReaderSession.readingAvailable
        #else
        false
        #endif
    }

    private static let probeQueue = DispatchQueue(label: "ad.neko.cardbal.nfc-capability", qos: .userInitiated)
    private let probe: @Sendable () -> Bool
    private var inFlight: Task<State, Never>?
    private(set) var state: State = .unknown

    init(probe: @escaping @Sendable () -> Bool) {
        self.probe = probe
    }

    func resolve() async -> State {
        if state != .unknown { return state }
        if let inFlight { return await inFlight.value }

        // Core NFC can block in synchronous XPC. Use a Dispatch queue, not
        // the main actor or a Swift cooperative executor, for that call.
        let probe = self.probe
        let task = Task {
            let available = await withCheckedContinuation { continuation in
                Self.probeQueue.async { continuation.resume(returning: probe()) }
            }
            let resolved: State = available ? .available : .unavailable
            state = resolved
            inFlight = nil
            return resolved
        }
        inFlight = task
        return await task.value
    }
}
