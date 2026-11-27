"""Race regression against the production reload gate, without SwiftUI or MapKit."""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from tests.runtime.test_ride_map_camera_state import SOURCE, declaration


class RideMapReloadTests(unittest.TestCase):
    def test_reload_integration(self):
        source = SOURCE.read_text()
        body = declaration(source, 'var body: some View')
        self.assertEqual(body.count('.task(id:'), 1)
        self.assertIn('.task(id: request)', body)
        self.assertLess(body.index('mapContent'), body.index('ProgressView'))
        reload = declaration(source, 'private func reload(')
        self.assertIn('$0.revision == request.revision', reload)
        self.assertIn('store.loadFaceImage(fileName: name)?.cgImage', reload)
        self.assertIn('publish: { result in\n            guard request == loadKey', reload)
        builder = declaration(source, 'private struct RideMapBuilder')
        self.assertNotIn('CardWalletStore', builder)
        self.assertNotIn('loadFaceImage', builder)

    @unittest.skipUnless(shutil.which('swiftc'), 'Swift compiler unavailable')
    def test_newest_wins_and_cancelled_results_do_not_publish(self):
        gate = declaration(SOURCE.read_text(), 'private final class RideMapReloadGate')
        harness = r'''
import Foundation

@main struct ReloadTests {
    static func signalled(_ semaphore: DispatchSemaphore) -> Bool {
        semaphore.wait(timeout: .now()) == .success
    }

    @MainActor static func main() async {
        let gate = RideMapReloadGate<Int>()
        var prepared: [Int] = []
        var published: [Int] = []
        let started = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        let cancelled = DispatchSemaphore(value: 0)

        let first = Task { await gate.run(prepare: {
            prepared.append(1)
            return {
                started.signal()
                precondition(release.wait(timeout: .now() + 5) == .success)
                if Task.isCancelled { cancelled.signal() }
                return 1 // Simulate work that still produces output after cancellation.
            }
        }, publish: { published.append($0) }) }
        while !signalled(started) { await Task.yield() }

        // Each replacement starts on the main actor and enters the gate before
        // this continuation resumes: resume does not preempt that actor turn.
        func replacement(_ number: Int) async -> Task<Void, Never> {
            var signal: CheckedContinuation<Void, Never>?
            let task = Task { @MainActor in
                signal?.resume()
                await gate.run(prepare: {
                    prepared.append(number)
                    return { number }
                }, publish: { published.append($0) })
            }
            await withCheckedContinuation { signal = $0 }
            return task
        }

        let second = await replacement(2)
        let third = await replacement(3)
        precondition(prepared == [1], "replacement must wait for the active worker")
        release.signal()
        await first.value
        await second.value
        await third.value
        precondition(signalled(cancelled))
        precondition(prepared == [1, 3], "obsolete queued request started work")
        precondition(published == [3], "obsolete request published")

        // SwiftUI disappearance cancels the caller even with no replacement.
        let departing = Task { await gate.run(prepare: {
            return {
                started.signal()
                precondition(release.wait(timeout: .now() + 5) == .success)
                if Task.isCancelled { cancelled.signal() }
                return 4
            }
        }, publish: { published.append($0) }) }
        while !signalled(started) { await Task.yield() }
        departing.cancel()
        release.signal()
        await departing.value
        precondition(signalled(cancelled), "worker did not receive cancellation")
        precondition(published == [3], "cancelled caller published")
    }
}
'''
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / 'ReloadTests.swift').write_text('@MainActor\n' + gate + '\n' + harness)
            executable = path / 'reload-tests'
            subprocess.run(['swiftc', '-swift-version', '6', '-parse-as-library',
                            str(path / 'ReloadTests.swift'), '-o', str(executable)], check=True, timeout=60)
            subprocess.run([str(executable)], check=True, timeout=15)
