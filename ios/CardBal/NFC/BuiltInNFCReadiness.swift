import Combine
import Foundation

#if canImport(CoreNFC) && !targetEnvironment(macCatalyst)
import CoreNFC
#endif

/// Process-local hardware capability, not whether a particular scan will succeed.
@MainActor
final class BuiltInNFCReadiness {
    enum State: Sendable {
        case unknown, checking, available, unavailable
    }

    static let shared = BuiltInNFCReadiness {
        #if canImport(CoreNFC) && !targetEnvironment(macCatalyst) && os(iOS)
        NFCTagReaderSession.readingAvailable
        #else
        false
        #endif
    }

    private struct Attempt {
        let id: UUID
        let deadline: ContinuousClock.Instant
        let timer: Task<Void, Never>
        var waiters: [CheckedContinuation<State, Never>]
    }

    private static let probeQueue = DispatchQueue(label: "ad.neko.cardbal.nfc-capability",
                                                  qos: .userInitiated, attributes: .concurrent)
    private let probe: @Sendable () -> Bool
    private let timeout: Duration
    private var active: Attempt?
    // Timing out does not cancel synchronous XPC. Leave room for one recovery
    // attempt behind a hung call, but don't grow the queue if both calls hang.
    private var workers: Set<UUID> = []
    private let workerLimit = 2
    @Published private(set) var state: State = .unknown

    init(timeout: Duration = .milliseconds(1250), probe: @escaping @Sendable () -> Bool) {
        self.timeout = timeout
        self.probe = probe
    }

    func resolve() async -> State {
        if Task.isCancelled || state == .available { return state }
        return await withCheckedContinuation { waiter in
            if active != nil {
                active?.waiters.append(waiter)
                return
            }
            guard workers.count < workerLimit else {
                waiter.resume(returning: state)
                return
            }

            let id = UUID()
            let deadline = ContinuousClock.now.advanced(by: timeout)
            let timer = Task { [weak self] in
                do { try await Task.sleep(until: deadline, clock: .continuous) } catch { return }
                self?.finish(id, with: .unknown)
            }
            active = Attempt(id: id, deadline: deadline, timer: timer, waiters: [waiter])
            workers.insert(id)
            state = .checking

            // Synchronous XPC must not occupy the main actor or the cooperative executor.
            let probe = self.probe
            Self.probeQueue.async { [weak self] in
                let available = probe()
                Task { @MainActor [weak self] in
                    self?.workers.remove(id)
                    self?.finish(id, with: available ? .available : .unavailable)
                }
            }
        }
    }

    private func finish(_ id: UUID, with result: State) {
        // A timed-out worker can free a slot but cannot publish over a retry.
        guard let attempt = active, attempt.id == id else { return }
        active = nil
        attempt.timer.cancel()
        let resolved = ContinuousClock.now < attempt.deadline ? result : .unknown
        state = resolved
        for waiter in attempt.waiters { waiter.resume(returning: resolved) }
    }
}
