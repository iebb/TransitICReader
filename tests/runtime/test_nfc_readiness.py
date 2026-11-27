"""Exercise the production NFC capability cache with controlled probes on macOS."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class NFCReadinessTests(unittest.TestCase):
    @unittest.skipUnless(sys.platform == 'darwin' and shutil.which('swiftc'), 'Swift SDK tests run on remote macOS')
    def test_delayed_probe_coalescing_recovery_and_stale_results(self):
        harness = r'''
import Foundation

// Core NFC itself cannot be interrupted; use a semaphore per fake worker to
// hold that worker while testing the MainActor's independent timeout.
final class ControlledProbe: @unchecked Sendable {
    private let lock = NSLock()
    private var calls = 0
    private let releases = (0..<2).map { _ in DispatchSemaphore(value: 0) }
    private let results: [Bool]
    let started: AsyncStream<Int>
    private let signal: AsyncStream<Int>.Continuation

    init(_ results: [Bool]) {
        self.results = results
        (started, signal) = AsyncStream<Int>.makeStream()
    }

    func run() -> Bool {
        precondition(!Thread.isMainThread)
        let index = lock.withLock {
            defer { calls += 1 }
            return calls
        }
        precondition(index < results.count, "Unexpected additional Core NFC call")
        signal.yield(index)
        precondition(releases[index].wait(timeout: .now() + 8) == .success)
        return results[index]
    }

    func release(_ index: Int) { releases[index].signal() }
}

@main struct ReadinessTests {
    @MainActor static func main() async throws {
        await coalesceAndRetryNegative()
        try await recoverPastStall()
        try await useSlowSuccessOnNextTap()
        await capHungWorkers()
    }

    @MainActor static func coalesceAndRetryNegative() async {
        let probe = ControlledProbe([false, true])
        let readiness = BuiltInNFCReadiness(timeout: .seconds(2)) { probe.run() }
        precondition(readiness.state == .unknown)
        var starts = probe.started.makeAsyncIterator()
        let first = Task { await readiness.resolve() }
        let firstStart = await starts.next()
        precondition(firstStart == 0 && readiness.state == .checking)
        var secondEntered = false
        let second = Task {
            secondEntered = true
            return await readiness.resolve()
        }
        while !secondEntered { await Task.yield() }
        first.cancel() // A cancelled caller does not cancel the coalesced check.
        probe.release(0)
        let firstResult = await first.value
        let secondResult = await second.value
        precondition(firstResult == .unavailable && secondResult == .unavailable)
        let retry = Task { await readiness.resolve() }
        let retryStart = await starts.next()
        precondition(retryStart == 1 && readiness.state == .checking)
        probe.release(1)
        let retryResult = await retry.value
        let cachedResult = await readiness.resolve()
        precondition(retryResult == .available && cachedResult == .available && readiness.state == .available)
    }

    @MainActor static func recoverPastStall() async throws {
        let probe = ControlledProbe([false, true])
        let readiness = BuiltInNFCReadiness(timeout: .milliseconds(300)) { probe.run() }
        var starts = probe.started.makeAsyncIterator()
        let stalled = Task { await readiness.resolve() }
        let stallStart = await starts.next()
        precondition(stallStart == 0 && readiness.state == .checking)
        let stalledResult = await stalled.value
        precondition(stalledResult == .unknown && readiness.state == .unknown)
        // First XPC still blocked; the retry must execute on a different worker.
        let recovery = Task { await readiness.resolve() }
        let recoveryStart = await starts.next()
        precondition(recoveryStart == 1 && readiness.state == .checking)
        probe.release(1)
        let recoveryResult = await recovery.value
        precondition(recoveryResult == .available)
        probe.release(0)
        try await Task.sleep(for: .milliseconds(100))
        precondition(readiness.state == .available, "Late negative replaced recovered readiness")
    }

    @MainActor static func useSlowSuccessOnNextTap() async throws {
        // Any second probe traps; the next tap must use the first result.
        let probe = ControlledProbe([true])
        let readiness = BuiltInNFCReadiness(timeout: .milliseconds(300)) { probe.run() }
        var starts = probe.started.makeAsyncIterator()
        let firstTap = Task { await readiness.resolve(acceptLateSuccess: true) }
        let start = await starts.next()
        precondition(start == 0 && readiness.state == .checking)
        let expired = await firstTap.value
        precondition(expired == .unknown && readiness.state == .unknown)
        probe.release(0)
        try await Task.sleep(for: .milliseconds(100))
        precondition(readiness.state == .unknown, "Late success must not publish readiness for an expired intent")
        let passive = await readiness.resolve()
        precondition(passive == .unknown, "Automatic readiness must not use a late success")
        let nextTap = await readiness.resolve(acceptLateSuccess: true)
        precondition(nextTap == .available && readiness.state == .available)
    }

    @MainActor static func capHungWorkers() async {
        let probe = ControlledProbe([true, false])
        let readiness = BuiltInNFCReadiness(timeout: .milliseconds(300)) { probe.run() }
        var starts = probe.started.makeAsyncIterator()
        for index in 0..<2 {
            let blocked = Task { await readiness.resolve() }
            let started = await starts.next()
            precondition(started == index)
            let blockedResult = await blocked.value
            precondition(blockedResult == .unknown && readiness.state == .unknown)
        }
        for _ in 0..<10 {
            let saturated = await readiness.resolve()
            precondition(saturated == .unknown && readiness.state == .unknown)
        }
        probe.release(0)
        probe.release(1)
    }
}
'''
        with tempfile.TemporaryDirectory() as directory:
            swift = Path(directory) / 'readiness.swift'
            swift.write_text(harness)
            executable = swift.with_suffix('')
            subprocess.run(['swiftc', '-swift-version', '6', '-parse-as-library',
                            str(ROOT / 'ios/CardBal/NFC/BuiltInNFCReadiness.swift'),
                            str(swift), '-o', str(executable)], check=True)
            subprocess.run([str(executable)], check=True, timeout=20)
