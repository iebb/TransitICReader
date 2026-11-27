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
        self.assertIn('faces: store.mapFaceSnapshot()', reload)
        self.assertNotIn('loadFaceImage', declaration(source, 'struct RideMapView: View'))
        self.assertIn('store.requestMissingMapFaces(result.missingRemoteTokens)', reload)
        build_input = declaration(source, 'private struct RideMapLoadInput')
        self.assertLess(build_input.index('mappability: resolved)'), build_input.index('faces.load(named:'))
        self.assertIn('publish: { result in\n            guard request == loadKey', reload)
        builder = declaration(source, 'private struct RideMapBuilder')
        self.assertNotIn('CardWalletStore', builder)
        self.assertNotIn('loadFaceImage', builder)
        self.assertIn('else {\n                    continue\n                }\n                let color = color()', builder)
        self.assertIn('if candidate.addsEndpointHits, let startStation {\n                    let color = color()', builder)
        self.assertIn('if candidate.addsEndpointHits, let endStation {\n                    let color = color()', builder)
        self.assertIn('color: color(),\n                        startPointID:', builder)

    @unittest.skipUnless(shutil.which('swiftc'), 'Swift compiler unavailable')
    def test_face_snapshot_disk_and_fallback_precedence(self):
        store = SOURCE.parent.parent / 'Models/CardWalletStore.swift'
        snapshot = declaration(store.read_text(), 'struct WalletMapFaceSnapshot:')
        harness = r'''
import Foundation

// UIKit stand-in: contentsOfFile exercises real temporary file reads and
// named represents the asset catalogue. The snapshot code is unchanged.
struct UIImage: Sendable {
    let value: String
    init(value: String) { self.value = value }
    init?(contentsOfFile path: String) {
        guard let value = try? String(contentsOfFile: path, encoding: .utf8) else { return nil }
        self.value = value
    }
    init?(named name: String) {
        guard ["offline", "bundled"].contains(name) else { return nil }
        self.value = "asset:" + name
    }
}
struct RemoteFaceManifest: Sendable {
    struct Entry { let token: String }
    func entryForBundledAsset(_ name: String) -> Entry? {
        name == "alias" ? Entry(token: "remote.suica.png") : nil
    }
    static func isToken(_ name: String) -> Bool { name.hasPrefix("remote.") && name.hasSuffix(".png") }
    static func publishedToken(for name: String) -> String? { isToken(name) ? name : nil }
    static func offlineAsset(for token: String) -> String? { token == "remote.suica.png" ? "offline" : nil }
}
''' + snapshot + r'''

@main struct SnapshotTests {
    static func main() async throws {
        let base = URL(fileURLWithPath: CommandLine.arguments[1])
        let local = base.appendingPathComponent("local")
        let remote = base.appendingPathComponent("remote")
        for dir in [local, remote] {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        }
        try "local-photo".write(to: local.appendingPathComponent("photo.jpg"), atomically: true, encoding: .utf8)
        try "not-the-bundle".write(to: local.appendingPathComponent("bundled"), atomically: true, encoding: .utf8)
        try "disk-face".write(to: remote.appendingPathComponent("remote.disk.png"), atomically: true, encoding: .utf8)
        let snapshot = WalletMapFaceSnapshot(cachedImages: ["remote.cached.png": UIImage(value: "memory")],
                                             manifest: RemoteFaceManifest(), remoteDirectory: remote, localDirectory: local)
        await Task.detached {
            func check(_ name: String, _ value: String?, _ missing: String? = nil) {
                let face = snapshot.load(named: name)
                precondition(face.image?.value == value && face.missingRemoteToken == missing, name)
            }
            check("remote.cached.png", "memory")
            check("remote.disk.png", "disk-face")
            check("alias", "asset:offline", "remote.suica.png")
            check("remote.missing.png", nil, "remote.missing.png")
            check("bundled", "asset:bundled")
            check("photo.jpg", "local-photo")
            check("no-local-photo.jpg", nil)
        }.value
    }
}
'''
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / 'SnapshotTests.swift').write_text(harness)
            executable = path / 'snapshot-tests'
            subprocess.run(['swiftc', '-swift-version', '6', '-parse-as-library',
                            str(path / 'SnapshotTests.swift'), '-o', str(executable)], check=True, timeout=60)
            subprocess.run([str(executable), str(path)], check=True, timeout=15)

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
