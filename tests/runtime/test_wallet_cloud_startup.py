"""Run normal wallet startup with a gated iCloud container and synthetic cards.

Only the cloud boundary is simulated. The store opens real SQLite files, starts
its own launch task and observers, and writes backups into temporary Documents.
"""
import json
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
import uuid
from contextlib import closing
from pathlib import Path

from tools.paths import IOS_APP


def production_source():
    store = (IOS_APP / "Models/CardWalletStore.swift").read_text()
    record = (IOS_APP / "Models/SavedCardRecord.swift").read_text()

    def section(start, end):
        return store[store.index(start):store.index(end, store.index(start))]

    # Keep the real record codec, initializer, observers, merge rules, SQLite,
    # backup codec and file coordination. Exclude NFC, image UI and networking.
    swift = "\n".join([
        record[:record.index("    var color: Color")] + "}",
        record[record.index("enum SavedCardDesign"):record.index("    var transactions:")] + "}",
        store[:store.index("    private var imageCache:")],
        section("    private let iCloudBackupKey", "    func upsert("),
        section("    func setCustomTitle(", "    func setCustomDisplaySerialNumber("),
        section("    func setHideSerialNumber(", "    func setFrostedHeader("),
        section("    func deleteCard(", "    func presets("),
        section("    private enum CloudRequest", "    @discardableResult\n    func importSnapshots("),
        section("    func exportBackup()", "    func updateOrder()"),
        section("    private func ensureCardFaceDirectoryExists(", "    private func defaultColor("),
        store[store.index("    private func sha256Hex("):],
    ])
    swift = swift.replace("UserDefaults.standard", "testDefaults")
    swift = swift.replace("FileManager.default.urls(", "sandboxURLs(")
    swift = swift.replace("NSUbiquitousKeyValueStore.", "TestKVS.")
    swift = swift.replace("FileManager.default.ubiquityIdentityToken", "Lookup.identity")
    swift = swift.replace('FileManager.default.url(forUbiquityContainerIdentifier: "iCloud.ad.neko.cardbal")',
                          "Lookup.resolve()")
    if "forUbiquityContainerIdentifier" in swift or "ubiquityIdentityToken" in swift:
        raise AssertionError("Unmocked iCloud access in wallet harness")
    return swift


HARNESS = r'''
let root = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
let suite = UUID().uuidString
let activeSuite = CommandLine.arguments.dropFirst(3).first ?? suite
let testDefaults = UserDefaults(suiteName: activeSuite)!
func sandboxURLs(for: FileManager.SearchPathDirectory, in: FileManager.SearchPathDomainMask) -> [URL] { [root] }

// Empty history and no card faces in these fixtures.
struct SavedCardField: Codable, Hashable {}
struct TransitApplication: Codable, Hashable {
    static func merge(existing: [Self], incoming: [Self]) -> [Self] { fatalError() }
}
enum RawHistoryKind { case transactions, transit }
extension SavedCardRecord {
    var identityAliases: Set<String> { Set(mergedIdentifiers ?? []).union([id]) }
    var applicationSnapshots: [TransitApplication] { [] }
    mutating func applyApplications(_ apps: [TransitApplication]) { fatalError() }
    static func rawRecordHasContent(_ value: String) -> Bool { fatalError() }
}
extension CardWalletStore {
    func startRemoteFaces() {}
    func autoApplyPresetIfMatching(id: String) {}
    @discardableResult func resolveRemoteFaceSelections() -> Bool { false }
    func mergeRawRecords(existing: [String], incoming: [String], family: String, technology: String,
                         kind: RawHistoryKind) -> [String] {
        precondition(existing.isEmpty && incoming.isEmpty)
        return []
    }
}

final class TestKVS: NSObject {
    static let `default` = TestKVS()
    static let didChangeExternallyNotification = Notification.Name("TestKVSChanged")
    let available = !["unavailable", "offline-backup", "file-only"].contains(CommandLine.arguments[2])
    var data = try! Data(contentsOf: root.appendingPathComponent("backup.json"))
    var timestamp = 100.0
    var reads = 0
    var uploads: [Data] = []
    @discardableResult func synchronize() -> Bool { available }
    func double(forKey key: String) -> Double {
        precondition(key == "icloud_card_backup_updated_at")
        return timestamp
    }
    func data(forKey key: String) -> Data? {
        dispatchPrecondition(condition: .onQueue(.main))
        precondition(key == "icloud_card_backup")
        reads += 1
        return data
    }
    func set(_ value: Data, forKey key: String) {
        dispatchPrecondition(condition: .onQueue(.main))
        precondition(key == "icloud_card_backup")
        uploads.append(value)
        data = value
    }
    func set(_ value: Double, forKey key: String) {
        precondition(key == "icloud_card_backup_updated_at")
        timestamp = value
    }
}

// The worker cannot finish until a task on the main actor responds. No sleep
// or assumption about the launch timer or backup debounce interval is needed.
final class Lookup {
    static let requests = AsyncStream.makeStream(of: Lookup.self)
    static var identity: NSObject? = NSObject()
    private let ready = DispatchSemaphore(value: 0)
    private var result: URL?
    static func resolve() -> URL? {
        dispatchPrecondition(condition: .notOnQueue(.main))
        precondition(!Thread.isMainThread, "Container lookup blocks the UI")
        let lookup = Lookup()
        requests.continuation.yield(lookup)
        precondition(lookup.ready.wait(timeout: .now() + 15) == .success, "Main actor did not respond")
        return lookup.result
    }
    @MainActor func release(_ url: URL?) {
        result = url
        ready.signal()
    }
}

func assertHiddenNumber(_ cards: [SavedCardRecord], _ source: String) {
    guard let card = cards.first(where: { $0.id == "keep" }) else { fatalError("Missing card in \(source)") }
    precondition(card.scannedAt.timeIntervalSinceReferenceDate == 20, "Lost newer scan in \(source)")
    precondition(card.hideSerialNumber == true, "Newer scan made the hidden card number visible in \(source)")
}

extension CardWalletStore {
    @MainActor func enqueueBackup() async {
        precondition(testDefaults.double(forKey: localDataUpdatedAtKey) > 150, "Edit did not advance local timestamp")
        precondition(automaticCloudSyncTask != nil, "Local save lost its backup")
        scheduleAutomaticiCloudBackup(delay: 0)
        await automaticCloudSyncTask?.value
        precondition(cloudRequests.contains(.backup))
    }

    @MainActor func exercise(_ scenario: String) async throws {
        if scenario == "reopen-hidden" {
            assertHiddenNumber(cards, "relaunched wallet before sync")
            return
        }
        let cloud = TestKVS.default
        let container = root.appendingPathComponent("container")
        var requests = Lookup.requests.stream.makeAsyncIterator()
        let startup = await requests.next()!
        guard let initialID = cloudLookupID else { fatalError("No startup request") }
        precondition(cloudRequests == [.startup] && !isApplyingCloudSync)
        precondition(cloud.reads == 0 && cloud.uploads.isEmpty)

        if scenario == "interrupt" {
            precondition(cards.isEmpty)
            try importBackup(Data(contentsOf: root.appendingPathComponent("local.json")))
            precondition(cards.map(\.id) == ["B"] && testDefaults.double(forKey: localDataUpdatedAtKey) > 100)
            precondition(testDefaults.synchronize() && cloud.reads == 0 && cloud.uploads.isEmpty)
            return // Exit before the lookup completes, preserving preferences and the committed database.
        }
        if scenario == "restart" || scenario == "ordinary" {
            precondition(cards.map(\.id) == ["B"] && testDefaults.double(forKey: localDataUpdatedAtKey) > 100)
            precondition(testDefaults.double(forKey: lastAppliedCloudUpdateKey) == 0)
            startup.release(container)
            while !cloudWorkers.isEmpty { await Task.yield() }
            if scenario == "ordinary" {
                precondition(cards.map(\.id) == ["B"], "Forced an unrelated stale restore")
                return
            }
            // Only the automatic startup backup can publish the reconciled wallet.
            if cloud.uploads.isEmpty {
                await automaticCloudSyncTask?.value
                precondition(cloudLookupID != nil, "No automatic backup after restart")
                let backup = await requests.next()!
                backup.release(container)
                while !cloudWorkers.isEmpty { await Task.yield() }
            }
            precondition(cloud.uploads.count == 1)
            let stored = try CardBackupData.decoder.decode(CardBackupData.self, from: cloud.uploads[0])
            precondition(stored.cards.map(\.id).sorted() == ["A", "B"], "Restart overwrote unseen cloud card A")
            precondition(cards.map(\.id).sorted() == ["A", "B"])
            return
        }

        let automaticOnly = scenario == "fresh" || scenario == "file-only" || scenario == "hide-number"
        if scenario == "hide-number" {
            precondition(cards.first?.hideSerialNumber == false)
            setHideSerialNumber(true, for: "keep")
            precondition(cards.first?.hideSerialNumber == true)
            await enqueueBackup()
        } else if scenario == "overlap" || scenario == "stale" {
            precondition(cards.count == 2)
            // Explicit restore must reconcile remote-only cards even when the
            // user subsequently edits this device and the cloud stamp is older.
            if scenario == "stale" {
                restoreFromiCloud()
                while !isSyncing { await Task.yield() }
            }
            setCustomTitle("Edited while waiting", for: "keep")
            deleteCard("remove")
            await enqueueBackup()
            NotificationCenter.default.post(name: TestKVS.didChangeExternallyNotification, object: cloud)
            precondition(cloudRequests.contains(.restore))
            if scenario == "overlap" { restoreFromiCloud() }
        } else {
            precondition(scenario == "offline-backup" ? cards.count == 2 : cards.isEmpty)
            if scenario == "fresh" { cloud.timestamp = 101 } // metadata arrived while waiting
            if scenario == "addition" || scenario == "timeout" {
                try importBackup(Data(contentsOf: root.appendingPathComponent("local.json")))
                precondition(cards.map(\.id) == ["added"])
                if scenario == "addition" { await enqueueBackup() }
            }
            if !automaticOnly { backupToiCloud() }
        }
        if !automaticOnly {
            while !isSyncing { await Task.yield() }
            precondition(syncMessage == "Connecting to iCloud...")
        }
        precondition(cloudLookupID == initialID && cloudWorkers.count == 1)
        precondition(cloud.uploads.isEmpty && cloud.reads == 0)
        let unavailable = "iCloud is unavailable. Your cards are saved on this device."
        let missing = scenario == "unavailable" || scenario == "missing-directory"
        if scenario == "timeout" {
            // Arm the debounce, then invoke the production timeout handler before
            // yielding the main actor. Only the delayed backup may start a retry.
            scheduleAutomaticiCloudBackup(delay: 0)
            let delayed = automaticCloudSyncTask
            cancelCloudRequests()
            precondition(!isSyncing && syncMessage == unavailable)
            await delayed?.value
            precondition(cloudRequests == [.backup])
            let retry = await requests.next()!
            startup.release(root.appendingPathComponent("expired"))
            while cloudWorkers.contains(initialID) { await Task.yield() }
            precondition(syncMessage == unavailable && cloud.reads == 0 && cloud.uploads.isEmpty)
            retry.release(container)
        } else if scenario == "identity" {
            Lookup.identity = NSObject()
            NotificationCenter.default.post(name: .NSUbiquityIdentityDidChange, object: nil)
            precondition(!isSyncing && syncMessage == unavailable && cloudLookupID == nil)
            // Unforced retry must ignore the previous account's watermark.
            NotificationCenter.default.post(name: TestKVS.didChangeExternallyNotification, object: cloud)
            precondition(cloudRequests == [.restore])
            let retry = await requests.next()!
            startup.release(container)
            while cloudWorkers.contains(initialID) { await Task.yield() }
            precondition(!isSyncing && cards.isEmpty && cloud.reads == 0 && cloud.uploads.isEmpty)
            retry.release(root.appendingPathComponent("new-account"))
        } else {
            startup.release(missing ? nil : container)
        }
        while !cloudWorkers.isEmpty { await Task.yield() }
        precondition(!isSyncing && !isApplyingCloudSync && cloudLookupID == nil)
        if missing || scenario == "identity" || !cloud.available {
            precondition(cloud.uploads.isEmpty && cloud.timestamp == 100)
            precondition(testDefaults.double(forKey: lastUploadedCloudUpdateKey) == 0)
            if !cloud.available { precondition(cloud.reads == 0, "Read unsynchronized metadata") }
            if scenario == "identity" {
                precondition(cards.count == 3 && testDefaults.double(forKey: lastAppliedCloudUpdateKey) == 100)
            } else if scenario != "file-only" {
                precondition(syncMessage == unavailable, "Unexpected backup status: \(syncMessage ?? "none")")
            }
            return
        }
        precondition(cloud.reads == 1, "Unexpected KVS reads: \(cloud.reads)")
        if scenario == "fresh" {
            precondition(cards.count == 3 && testDefaults.double(forKey: lastAppliedCloudUpdateKey) == 101)
            precondition(automaticCloudSyncTask != nil, "Startup did not schedule a backup")
        } else {
            precondition(cloud.uploads.count == 1, "Expected one coalesced backup")
            let backup = try CardBackupData.decoder.decode(CardBackupData.self, from: cloud.uploads[0])
            precondition(backup.cards == cards)
            if scenario == "hide-number" {
                assertHiddenNumber(cards, "live wallet")
                assertHiddenNumber(backup.cards, "KVS backup")
            } else if scenario == "addition" {
                precondition(syncMessage == "Backup queued for iCloud.")
            } else if scenario == "timeout" {
                precondition(syncMessage != "Backup queued for iCloud.")
            } else {
                precondition(backup.deletedCards?["remove"] != nil)
                precondition(backup.cards.first { $0.id == "keep" }?.scannedAt.timeIntervalSinceReferenceDate == 20)
            }
            precondition(cloud.timestamp >= testDefaults.double(forKey: localDataUpdatedAtKey))
            precondition(testDefaults.double(forKey: lastUploadedCloudUpdateKey) == cloud.timestamp)
            precondition(testDefaults.double(forKey: lastAppliedCloudUpdateKey) == cloud.timestamp)
        }
    }
}

@main enum Driver {
    @MainActor static func main() async throws {
        let scenario = CommandLine.arguments[2]
        defer { if scenario != "interrupt" { testDefaults.removePersistentDomain(forName: activeSuite) } }
        if scenario == "stale" || scenario == "ordinary" {
            // Local state already superseded the cloud's timestamp (100) at launch.
            testDefaults.set(150.0, forKey: "cardbal_local_data_updated_at")
        } else if scenario == "identity" {
            testDefaults.set(200.0, forKey: "cardbal_last_applied_cloud_update_at")
        }
        try await CardWalletStore().exercise(scenario)
        print("PASS")
    }
}
'''


def card(identifier):
    color = dict(red=0.2, green=0.3, blue=0.4)
    return dict(id=identifier, customTitle=identifier, scannedAt=10, cardFamily="Test",
                markerColor=color, markerOuterColor=color, markerShape="circle", color=color,
                design="classic", imageFaceEnhancer="none", autoImageTextColors=False,
                technology="Test", identifierLabel="Test", rawIdentifierValue=identifier,
                identifierValue=identifier, resultFields=[], rawTransactions=[], rawTransitHistory=[])


def seed_database(path, cards):
    path.parent.mkdir(parents=True, exist_ok=True)
    with closing(sqlite3.connect(path)) as db:
        db.execute("CREATE TABLE cards (id TEXT PRIMARY KEY, json_data TEXT)")
        db.executemany("INSERT INTO cards VALUES (?, ?)", [(c["id"], json.dumps(c)) for c in cards])
        db.commit()


@unittest.skipUnless(sys.platform == "darwin" and shutil.which("swiftc"), "Requires macOS Swift")
class WalletCloudStartupTests(unittest.TestCase):
    def test_automatic_cloud_startup(self):
        with tempfile.TemporaryDirectory(prefix="cardbal-cloud-") as temporary:
            path = Path(temporary)
            swift = path / "Startup.swift"
            binary = path / "wallet-tests"
            swift.write_text(production_source() + HARNESS)
            build = subprocess.run(["swiftc", "-parse-as-library", str(swift), "-o", str(binary)],
                                   capture_output=True, text=True, timeout=120)
            self.assertEqual(build.returncode, 0, build.stdout + build.stderr)
            for scenario in ("hide-number", "restart", "ordinary", "overlap", "stale", "identity", "timeout", "unavailable",
                             "missing-directory", "fresh", "addition", "offline-backup", "file-only"):
                with self.subTest(scenario=scenario):
                    self.exercise(binary, path / scenario, scenario)

    def exercise(self, binary, root, scenario):
        local = root / "CardBal/cards.sqlite"
        remote = root / "container/Documents/cards.sqlite"
        remote.parent.mkdir(parents=True)
        if scenario in ("restart", "ordinary"):
            suite = "CardBalSynthetic." + uuid.uuid4().hex
            seed_database(remote, [card("A")])
            for name, identifier in (("backup", "A"), ("local", "B")):
                data = dict(version=2, cards=[card(identifier)], faceAssets={})
                (root / f"{name}.json").write_text(json.dumps(data))
            if scenario == "ordinary":
                seed_database(local, [card("B")])
                self.launch(binary, root, scenario, suite)
                self.check_database(local, {"B": "B"}, set())
            else:
                self.launch(binary, root, "interrupt", suite)
                self.check_database(local, {"B": "B"}, set())
                self.launch(binary, root, scenario, suite)
                for database in (local, remote):
                    self.check_database(database, {"A": "A", "B": "B"}, set())
            return
        cards = [card(name) for name in ("keep", "remove", "remote")]
        if scenario == "hide-number":
            cards = [dict(card("keep"), hideSerialNumber=False)]
            seed_database(local, cards)
            cards[0]["scannedAt"] = 20  # cloud still has Show Card Number enabled
        elif scenario in ("overlap", "stale", "offline-backup"):
            seed_database(local, cards[:2])
        if scenario in ("overlap", "stale"):
            cards[0]["scannedAt"] = 20  # newer scan should not undo an in-flight rename
        (root / "backup.json").write_text(json.dumps(dict(version=2, cards=cards, faceAssets={})))
        if scenario in ("addition", "timeout"):
            (root / "local.json").write_text(json.dumps(dict(version=2, cards=[card("added")], faceAssets={})))
        if scenario in ("offline-backup", "file-only"):
            seed_database(remote, cards[2:])
            original = remote.read_bytes()
        self.launch(binary, root, scenario)
        if scenario == "hide-number":
            for database in (local, remote):
                with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as db:
                    row = db.execute("SELECT json_data FROM cards WHERE id = 'keep'").fetchone()
                    self.assertIsNotNone(row, database)
                    saved = json.loads(row[0])
                    self.assertIs(saved.get("hideSerialNumber"), True, database)
                    self.assertEqual(saved["scannedAt"], 20, database)
            self.launch(binary, root, "reopen-hidden")
        elif scenario in ("offline-backup", "file-only"):
            self.assertEqual(remote.read_bytes(), original, "Overwrote SQLite despite failed KVS sync")
            expected = {"remote": "remote"} if scenario == "file-only" else {"keep": "keep", "remove": "remove"}
            self.check_database(local, expected, set())
        elif scenario in ("overlap", "stale"):
            expected = {"keep": "Edited while waiting", "remote": "remote"}
            for database in (local, remote):
                self.check_database(database, expected, {"remove"})
        elif scenario in ("fresh", "addition", "timeout"):
            expected = {c["id"]: c["customTitle"] for c in cards}
            if scenario in ("addition", "timeout"):
                self.assertFalse((root / "expired/Documents/cards.sqlite").exists())
                expected["added"] = "added"
                self.check_database(remote, expected, set())
            self.check_database(local, expected, set())
        else:
            self.assertFalse(remote.exists())
            if scenario == "unavailable":
                self.check_database(local, {}, set())
                self.launch(binary, root, "fresh")  # valid response on the next launch
                self.check_database(local, {c["id"]: c["customTitle"] for c in cards}, set())

    def launch(self, binary, root, scenario, *args):
        run = subprocess.run([str(binary), str(root), scenario, *args], capture_output=True, text=True, timeout=25)
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("PASS", run.stdout)

    def check_database(self, path, expected, deleted):
        with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)) as db:
            rows = db.execute("SELECT id, json_data FROM cards")
            self.assertEqual({key: json.loads(data)["customTitle"] for key, data in rows}, expected)
            markers = db.execute("SELECT id FROM deleted_cards WHERE deleted_at > 0")
            self.assertEqual({row[0] for row in markers}, deleted)
