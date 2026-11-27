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
    private var latestProbeID: UUID?
    private var hasLateSuccess = false
    // Timing out does not cancel synchronous XPC. Leave room for one recovery
    // attempt behind a hung call, but don't grow the queue if both calls hang.
    private var workers: Set<UUID> = []
    private let workerLimit = 2
    @Published private(set) var state: State = .unknown

    init(timeout: Duration = .milliseconds(1250), probe: @escaping @Sendable () -> Bool) {
        self.timeout = timeout
        self.probe = probe
    }

    func resolve(acceptLateSuccess: Bool = false) async -> State {
        if Task.isCancelled || state == .available { return state }
        if hasLateSuccess {
            // Only a new explicit scan may use a result that missed the deadline.
            guard acceptLateSuccess else { return .unknown }
            hasLateSuccess = false
            state = .available
            return .available
        }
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
            latestProbeID = id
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
                    self?.probeCompleted(id, available: available)
                }
            }
        }
    }

    private func probeCompleted(_ id: UUID, available: Bool) {
        workers.remove(id)
        guard latestProbeID == id else { return }
        if let attempt = active, ContinuousClock.now < attempt.deadline {
            finish(id, with: available ? .available : .unavailable)
        } else {
            // The timer may not have run yet. Expire any remaining waiters
            // as unknown before retaining a positive result for the next tap.
            finish(id, with: .unknown)
            hasLateSuccess = available
        }
    }

    private func finish(_ id: UUID, with result: State) {
        guard let attempt = active, attempt.id == id else { return }
        active = nil
        attempt.timer.cancel()
        state = result
        for waiter in attempt.waiters { waiter.resume(returning: result) }
    }
}
