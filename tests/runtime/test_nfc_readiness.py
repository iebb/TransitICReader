"""Exercise the production NFC capability cache with a delayed probe on macOS."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class NFCReadinessTests(unittest.TestCase):
    @unittest.skipUnless(sys.platform == 'darwin' and shutil.which('swiftc'), 'Swift SDK tests run on remote macOS')
    def test_delayed_probe_is_off_main_coalesced_and_cached(self):
        harness = r'''
import Foundation

@main struct ReadinessTests {
    @MainActor static func main() async {
        await check(available: true)
        await check(available: false)
    }

    @MainActor static func check(available: Bool) async {
        let (started, signal) = AsyncStream<Void>.makeStream()
        let release = DispatchSemaphore(value: 0)
        let readiness = BuiltInNFCReadiness {
            precondition(!Thread.isMainThread)
            // A second invocation would also wait here, but only one permit is issued.
            signal.yield(())
            precondition(release.wait(timeout: .now() + 5) == .success, "Duplicate or blocked probe")
            return available
        }
        precondition(readiness.state == .unknown)
        let first = Task { await readiness.resolve() }
        var notifications = started.makeAsyncIterator()
        _ = await notifications.next()
        precondition(readiness.state == .unknown)  // Main actor runs while the probe is blocked.

        var secondEntered = false
        let second = Task {
            secondEntered = true
            return await readiness.resolve()
        }
        while !secondEntered { await Task.yield() }
        first.cancel()  // Leaving one caller must not cancel the shared hardware check.
        release.signal()
        let expected: BuiltInNFCReadiness.State = available ? .available : .unavailable
        let firstResult = await first.value
        let secondResult = await second.value
        let cachedResult = await readiness.resolve()
        precondition(firstResult == expected && secondResult == expected)
        precondition(cachedResult == expected && readiness.state == expected)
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
