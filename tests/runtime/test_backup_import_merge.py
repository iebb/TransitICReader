"""Importing a CardBal backup and rescanning a card both keep every saved record.

Runs the production wallet methods. The registry stand-in numbers records as the
real decoders do: by place on a Korean card, and by gate for Japanese gate records.
"""
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from tests.runtime.test_tripreader_backup import method
from tools.paths import ROOT


@unittest.skipUnless(shutil.which("swiftc"), "Requires Swift")
class BackupImportMergeTests(unittest.TestCase):
    def test_import_and_rescan_keep_every_record(self):
        utils = (ROOT / "ios/CardBal/NFC/NFCUtils.swift").read_text()
        models = utils[utils.index("struct ResultField:"):utils.index("struct TransactionDecoderRegistry")]
        models += utils[utils.index("struct TransitCardSnapshot:"):utils.index("enum StatusKind")]
        models += utils[utils.index("extension Data {"):utils.index("struct BERTLVNode")]
        saved = (ROOT / "ios/CardBal/Models/SavedCardRecord.swift").read_text()
        models += (ROOT / "ios/CardBal/Models/ScanResultField.swift").read_text().replace("import Foundation", "")
        look = re.search(r"^    var hasDefaultLook: Bool \{.*?^    }\n\n    mutating func copyLook.*?^    }", saved, re.M | re.S).group()
        applications = (ROOT / "ios/CardBal/Models/TransitApplications.swift").read_text()
        applications = applications.replace("#if !APPCLIP\n", "").replace("#endif\n", "")
        applications = applications[:applications.index("enum TransitApplicationHistory {")]
        store = (ROOT / "ios/CardBal/Models/CardWalletStore.swift").read_text()
        methods = "\n".join(method(store, name) for name in [
            "upsert", "mergeRawRecords", "consolidateMatchingCards", "mergedCard", "mergedBackupCard", "importBackup"])
        methods = methods.replace("    func consolidateMatchingCards", "    @discardableResult func consolidateMatchingCards")
        backup = store[store.index("struct CardBackupData:"):]
        content = (ROOT / "ios/CardBal/ContentView.swift").read_text()
        storage_id = re.search(r"    var storageIdentifier: String \{.*?^    }", content, re.M | re.S).group()
        harness = r'''
import Foundation
enum ICCardBrand {
    case tUnion, octopus, snapperPlus, clipper, other
    static func from(family: String) -> Self { family.contains("Octopus") ? .octopus : family.contains("Union") ? .tUnion : .other }
}
enum CityUnionDecoder { static let applicationAID = "A00000000386980701" }
enum TUnionDecoder { static let applicationAID = "A000000632010105" }
enum ClipperDecoder { static func canonicalHistoryRecord(_ raw: String) -> String { raw } }
enum TransitApplicationHistory {
    static func decode(_ apps: [TransitApplication], kind: RawHistoryKind) -> [TransitTransaction] { [] }
}
struct TransactionDecoderRegistry {
    static func decode(raw: String, family: String, technology: String, context: [String], at index: Int, kind: RawHistoryKind,
                       relatedContext: [String] = []) -> TransitTransaction? {
        TransitTransaction(date: Date(timeIntervalSince1970: Double(Int(raw.suffix(4), radix: 16) ?? 0)), amount: 0, terminalID: nil, type: "",
                           rawData: raw, recordNumber: technology == "FeliCa" ? 7 : index + 1)
    }
}
struct SavedCardRecord: Codable, Equatable {
    static func rawRecordHasContent(_ raw: String) -> Bool { !raw.isEmpty }
    static func defaultColor(for family: String) -> String { "default" }
    enum Design: String, Codable { case classic, other }
    var id: String
    var technology: String, cardFamily: String, identifierLabel: String, identifierValue: String, rawIdentifierValue: String
    var pmm: String?, systemCode: String?, selectedAID: String?, balanceText: String?, balanceDetail: String?, realSerialNumber: String?, region: String?
    var resultFields: [SavedCardField], rawTransactions: [String], rawTransitHistory: [String]
    var scannedAt: Date
    var applications: [TransitApplication]?
    var mergedIdentifiers: [String]?
    var issuingCity: String?, cardTypeStr: String?, issueDateStr: String?, expiryDateStr: String?
    var enhancedFeliCaDecoded: Bool?, customTitle: String?, customDisplaySerialNumber: String?, isPinned: Bool?
    var order = 0
    var markerSymbolName: String?, markerColor: String?, markerOuterColor: String?, markerShape: String?
    var faceImageFileName: String?, isUsingImage: Bool?, hideTitleOnImage: Bool?, hideSerialNumber: Bool?, frostedHeader: Bool?
    var imageFaceEnhancer: String?, autoImageTextColors: Bool?, autoTitleTextColor: String?, autoBalanceTextColor: String?
    var titleTextColorOverride: String?, balanceTextColorOverride: String?
    var color = "default", design = Design.classic
    init(snapshot: TransitCardSnapshot) {
        id = snapshot.storageIdentifier; technology = snapshot.technology; cardFamily = snapshot.cardFamily
        identifierLabel = snapshot.identifierLabel; identifierValue = snapshot.identifierValue; rawIdentifierValue = snapshot.rawIdentifierValue
        pmm = snapshot.pmm; systemCode = snapshot.systemCode; selectedAID = snapshot.selectedAID
        balanceText = snapshot.balanceText; balanceDetail = snapshot.balanceDetail; realSerialNumber = snapshot.realSerialNumber; region = snapshot.region
        resultFields = snapshot.resultFields.map(SavedCardField.init); rawTransactions = snapshot.rawTransactions; rawTransitHistory = snapshot.rawTransitHistory
        scannedAt = snapshot.scannedAt; applications = snapshot.applications
    }
''' + look + r'''
}
final class Wallet {
    var cards: [SavedCardRecord] = []
    var deletedCards: [String: Date] = [:]
    let faces: URL
    init(_ faces: URL) { self.faces = faces }
    func autoApplyPresetIfMatching(id: String) {}
    func markMapDataChanged() {}
    @discardableResult func save() -> Bool { true }
    func ensureCardFaceDirectoryExists() throws {}
    func cardFaceFileURL(fileName: String) -> URL { faces.appendingPathComponent(fileName) }
''' + methods + "\n}\nextension TransitCardSnapshot {\n" + storage_id + "\n}\n" + backup + models + applications + r'''
func check(_ condition: @autoclosure () -> Bool, _ message: String) { precondition(condition(), message) }
func records(_ range: ClosedRange<Int>) -> [String] { range.reversed().map { String(format: "%028X%04X", 0xAB, $0) } }
func read(_ technology: String, _ family: String, aid: String? = nil, at: Double, uses: [String] = [], trips: [String] = []) -> TransitCardSnapshot {
    TransitCardSnapshot(technology: technology, cardFamily: family, identifierLabel: "UID", identifierValue: "01020304", rawIdentifierValue: "01020304",
        pmm: nil, systemCode: nil, selectedAID: aid, balanceText: "BALANCE \(Int(at))", balanceDetail: nil, realSerialNumber: "SERIAL", region: nil,
        resultFields: [], rawSections: [], rawTransactions: uses, rawTransitHistory: trips, scannedAt: Date(timeIntervalSince1970: at))
}
@main struct Tests {
    static func main() throws {
        let faces = URL(fileURLWithPath: CommandLine.arguments[1])
        func wallet() -> Wallet { Wallet(faces) }
        func data(_ cards: [SavedCardRecord], _ assets: [String: Data] = [:]) throws -> Data {
            try CardBackupData.encoder.encode(CardBackupData(version: 2, cards: cards, faceAssets: assets))
        }

        // Rescans: trips that left the card stay saved.
        for (technology, family) in [("ISO7816", "T-money"), ("FeliCa", "Suica")] {
            let scanned = wallet()
            scanned.upsert(snapshot: read(technology, family, at: 100, trips: records(1...10)))
            scanned.upsert(snapshot: read(technology, family, at: 200, trips: records(6...15)))
            check(scanned.cards.count == 1 && scanned.cards[0].rawTransitHistory == records(1...15), "\(family) rescan lost trips")
        }

        // An older backup adds to the card and rolls nothing back.
        let phone = wallet()
        phone.upsert(snapshot: read("ISO7816", "T-money", at: 300, uses: records(5...40), trips: records(21...40)))
        phone.cards[0].order = 3
        var old = SavedCardRecord(snapshot: read("ISO7816", "T-money", at: 100, uses: records(1...10), trips: records(1...10)))
        old.customTitle = "Old name"; old.color = "red"; old.faceImageFileName = "photo.jpg"; old.isUsingImage = true
        var other = old
        other.id = "ISO7816|OTHER"; other.realSerialNumber = "OTHER"
        let result = try phone.importBackup(data([old, other]))
        check(result.imported == 2 && result.merged == 1 && phone.cards.count == 2, "Import counts")
        let card = phone.cards.first { $0.id == old.id }!
        check(card.rawTransactions == records(1...40), "Import lost transactions")
        check(card.rawTransitHistory == records(21...40) + records(1...10), "Import lost trips")
        check(card.balanceText == "BALANCE 300" && card.scannedAt == Date(timeIntervalSince1970: 300) && card.order == 3, "Import rolled the card back")
        check(card.customTitle == "Old name" && card.color == "red" && card.faceImageFileName == "photo.jpg", "Backup look was not used for a plain card")
        let once = phone.cards
        _ = try phone.importBackup(data([old, other]))
        check(phone.cards == once, "Importing twice changed the wallet")

        // A newer backup supplies the balance, but not the name and look chosen here.
        let customised = wallet()
        customised.upsert(snapshot: read("ISO7816", "T-money", at: 50, uses: records(1...3)))
        customised.cards[0].customTitle = "Mine"; customised.cards[0].color = "blue"
        try Data([1]).write(to: faces.appendingPathComponent("photo.jpg"))
        _ = try customised.importBackup(data([old], ["photo.jpg": Data([2]), "new.jpg": Data([3])]))
        check(customised.cards[0].balanceText == "BALANCE 100" && customised.cards[0].rawTransactions == records(1...10), "Newer backup was ignored")
        check(customised.cards[0].customTitle == "Mine" && customised.cards[0].color == "blue", "Backup replaced the chosen look")
        let kept = try Data(contentsOf: faces.appendingPathComponent("photo.jpg"))
        let added = try Data(contentsOf: faces.appendingPathComponent("new.jpg"))
        check(kept == Data([1]), "Import overwrote a saved photo")
        check(added == Data([3]), "Import skipped a new photo")

        // Applications, and a backup from before applications were kept.
        var modern = read("ISO7816", "Tianfu Tong", aid: "AID", at: 300, uses: records(6...15))
        modern.applications = [TransitApplication(snapshot: modern, records: modern.rawTransactions.enumerated().map {
            TransitApplicationRecord(kind: .transaction, sfi: 0x05, index: $0.offset + 1, hex: $0.element) })]
        let legacy = SavedCardRecord(snapshot: read("ISO7816", "Tianfu Tong", at: 100, uses: records(1...10)))
        let imported = wallet()
        imported.upsert(snapshot: modern)
        _ = try imported.importBackup(data([legacy]))
        check(imported.cards.count == 1 && imported.cards[0].applications?.count == 1, "Legacy backup split the card")
        check(imported.cards[0].rawTransactions == records(1...15) && imported.cards[0].balanceText == "BALANCE 300", "Legacy backup history")
        let upgraded = wallet()
        upgraded.cards = [legacy]
        upgraded.upsert(snapshot: modern)
        check(upgraded.cards[0].rawTransactions == records(1...15), "Rescan dropped history saved before applications")
        print("PASS")
    }
}
'''
        with tempfile.TemporaryDirectory(prefix="cardbal-backup-merge-") as temporary:
            directory = Path(temporary)
            (directory / "faces").mkdir()
            swift = directory / "test.swift"
            swift.write_text(harness)
            binary = directory / "test-backup-merge"
            build = subprocess.run(["swiftc", "-parse-as-library", str(swift), str(ROOT / "ios/CardBal/Helpers/SingaporeTransitCatalog.swift"),
                                    *[str(ROOT / "ios/CardBal/NFC/Profiles" / name) for name in [
                                        "SnapperPlusProtocol.swift", "AdditionalCardHistory.swift", "CEPASProtocol.swift",
                                        "CalypsoProtocol.swift", "StoredValueProtocol.swift"]], "-o", str(binary)],
                                   capture_output=True, text=True)
            self.assertEqual(build.returncode, 0, build.stdout + build.stderr)
            run = subprocess.run([str(binary), str(directory / "faces")], capture_output=True, text=True)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertIn("PASS", run.stdout)


if __name__ == "__main__":
    unittest.main()
