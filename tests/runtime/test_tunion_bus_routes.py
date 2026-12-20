"""Run the Apple History resolver, real application reconciliation and saved-card replay.

All transactions, terminals, stop matches and dates below are invented. Only the
route keys, names and city dictionary come from the shipped public resources.
"""
import contextlib
import json
import plistlib
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from tests.runtime.test_macau_pass import FIXTURE as DECODER_FIXTURE
from tools.paths import ROOT

IOS = ROOT / "ios/CardBal"


def models():
    """Extract the production data types without the views or UIColor conversion."""
    utils = (IOS / "NFC/NFCUtils.swift").read_text()
    saved = (IOS / "Models/SavedCardRecord.swift").read_text()
    content = (IOS / "ContentView.swift").read_text()
    # Share the unrelated decoder stubs with the Macau Pass runtime harness.
    stubs = DECODER_FIXTURE.split("struct TUnionDecoder:", 1)[0]
    stubs = stubs.replace("typealias CityUnionDecoder = UnrelatedDecoder", "typealias MacauPassDecoder = UnrelatedDecoder")
    stubs = stubs.replace("typealias ChineseTransitDecoder = UnrelatedDecoder", "")
    return "\n".join([
        stubs,
        utils[utils.index("public enum ICCardRegion"):utils.index("extension TransitTransaction {")],
        utils[utils.index("struct TransitCardSnapshot:"):utils.index("enum StatusKind")],
        utils[utils.index("extension Data {"):utils.index("struct BERTLVNode")],
        utils[utils.index("func formatCurrency("):utils.index("func formatUTF8OrHex")],
        saved[saved.index("struct SavedCardColor:"):saved.index("    var color: Color {")],
        saved[saved.index("    static let white = SavedCardColor"):saved.index("    var unifiedRecentTransactions:")],
        saved[saved.index("    var fullHexExportText:"):saved.index("    var cardNumber:")],
        saved[saved.index("    private static func normalizedHex("):],
        "extension TransitCardSnapshot {",
        content[content.index("    var storageIdentifier: String {"):content.index("    func toCard()")],
        "}",
    ])


SWIFT = r'''
import Foundation

typealias Record = TransitApplicationRecord
let tu = TUnionDecoder.applicationAID, cu = CityUnionDecoder.applicationAID
let stamp = "20240203120600"
let gate = "ABCD000000000001"
let terminal = "990000000001"

func trip(_ code: String = "0012", city: String = "1610", type: UInt8 = 3, subtype: UInt8 = 2,
          gateID: String = gate, suffix: String = "0000000000", sfi: Int = 0x1E) -> Record {
    var data = Data(repeating: 0, count: 48)
    data[0] = type
    data.replaceSubrange(1..<9, with: Data(hexString: gateID))
    data[9] = subtype
    data.replaceSubrange(10..<17, with: Data(hexString: code + suffix))
    data[20] = 200
    data[23] = 8
    data.replaceSubrange(25..<32, with: Data(hexString: stamp))
    data.replaceSubrange(32..<34, with: Data(hexString: city))
    return Record(kind: .transit, sfi: sfi, index: 1, hex: data.hexString)
}

func debit(_ index: UInt8 = 1, type: UInt8 = 6, cents: UInt8 = 200, device: String = terminal) -> Record {
    var data = Data(repeating: 0, count: 23)
    data[1] = index; data[8] = cents; data[9] = type
    data.replaceSubrange(10..<16, with: Data(hexString: device))
    data.replaceSubrange(16..<23, with: Data(hexString: stamp))
    return Record(kind: .transaction, sfi: 0x18, index: Int(index), hex: data.hexString)
}

func snapshot(_ records: [Record], aid: String? = tu, family: String = "China T-Union") -> TransitCardSnapshot {
    var result = TransitCardSnapshot(technology: "ISO7816", cardFamily: family, identifierLabel: "", identifierValue: "",
        rawIdentifierValue: "", pmm: nil, systemCode: nil, selectedAID: aid, balanceText: nil, balanceDetail: nil,
        realSerialNumber: nil, region: nil, resultFields: [], rawSections: [],
        rawTransactions: records.filter { $0.kind == .transaction }.map(\.hex),
        rawTransitHistory: records.filter { $0.kind == .transit }.map(\.hex), scannedAt: Date(timeIntervalSince1970: 100))
    result.applications = [TransitApplication(snapshot: result, records: records)]
    return result
}

func checkPair(_ card: SavedCardRecord, sources: Int, representative: String, expected: String = "13") throws {
    let encoder = JSONEncoder(); encoder.outputFormatting = .sortedKeys
    let encoded = try encoder.encode(card), export = card.fullHexExportText
    let saved = try JSONDecoder().decode(SavedCardRecord.self, from: encoded)
    precondition(saved == card)
    let payments = saved.transactions, rides = saved.transitHistory
    precondition(payments.count == 1 && rides.count == 1)
    let payment = payments[0], ride = rides[0]
    precondition(payment.sourceApplicationID == "ISO7816:" + representative)
    precondition(payment.sourceRecordIDs?.count == sources && payment.sourceRecordIDs == ride.sourceRecordIDs)
    precondition(payment.rawData == debit().hex && payment.terminalID == terminal)
    precondition(ride.rawData == saved.rawTransitHistory.first && ride.sourceApplicationID == "ISO7816:" + tu)
    let index = TUnionBusRoutes(on: saved)
    for row in [payment, ride] {
        let route = index.resolve(row)
        precondition(route?.name == expected && route?.city == "太原市")
        precondition(TUnionBusRoutes.resolve(row, on: saved)?.name == expected)
        precondition(row.entryStation == "Station 00120000000000" && row.entryStationCode == "161000120000000000")
        precondition(row.location == "太原市 • Station 00120000000000" && row.exitStation == nil)
        precondition(row.type == "Bus Boarding" && row.category == .busOn && row.amountKnown && row.amount == -2)
        precondition(row.balanceAfter == Decimal(string: "20.48") && row.currencyCode == "CNY")
    }
    let after = try encoder.encode(saved)
    precondition(after == encoded && saved.fullHexExportText == export && !export.contains("Route"))
}

func checkUnlinked(_ snapshot: TransitCardSnapshot, payments: Int, transit: Int) {
    let card = SavedCardRecord(snapshot: snapshot)
    precondition(card.transactions.count == payments && card.transitHistory.count == transit)
    for row in card.transactions + card.transitHistory where row.rawData?.count == 46 {
        precondition(TUnionBusRoutes.resolve(row, on: card) == nil, "Unmatched payment acquired a route")
    }
}

func noRoute(_ source: TransitCardSnapshot) {
    let card = SavedCardRecord(snapshot: source)
    for row in card.transactions + card.transitHistory {
        precondition(TUnionBusRoutes.resolve(row, on: card) == nil, "Unexpected route for \(row.type)")
    }
}

if CommandLine.arguments.contains("duplicate-key") {
    noRoute(snapshot([debit(), trip()]))
    let other = SavedCardRecord(snapshot: snapshot([trip("001B")]))
    precondition(TUnionBusRoutes.resolve(other.transitHistory[0], on: other)?.name == "1")
    print("PASS: duplicate keys suppressed without losing other routes")
    exit(0)
}

let examples: [(String, String, UInt8, String, TransactionCategory)] = [
    ("1610", "001B", 3, "1", .busOn), ("1610", "0012", 4, "13", .busOff),
    ("2900", "4247", 2, "浦东104", .bus), ("2900", "1151", 6, "国际旅游度假区1", .bus),
    ("2900", "1152", 4, "国际旅游度假区2", .busOff),
]
for (city, code, type, name, category) in examples {
    let raw = trip(code, city: city, type: type, suffix: "F012345678").hex.lowercased()
    let record = Record(kind: .transit, sfi: 0x1E, index: 1, hex: raw)
    var card = SavedCardRecord(snapshot: snapshot([record]))
    for legacy in [false, true] {
        if legacy { card.applications = nil }
        let row = card.transitHistory[0]
        let route = TUnionBusRoutes.resolve(row, on: card)!
        let cityName = city == "1610" ? "太原市" : "上海市"
        precondition(route.name == name && route.cityID == city && route.stationID == code + "F012345678")
        precondition(route.summary == cityName + " · Route " + name)
        precondition(row.category == category && row.rawData == raw.uppercased() && row.terminalID == gate)
        precondition(row.stableID == "ISO7816:" + tu + "|" + raw.uppercased())
        precondition(row.sourceRecordIDs == ["ISO7816:" + tu + "|transit:30:" + raw.uppercased()])
    }
}

var old = SavedCardRecord(snapshot: snapshot([trip()], aid: nil))
precondition(TUnionBusRoutes.resolve(old.transitHistory[0], on: old) == nil)
old.applications = nil
precondition(TUnionBusRoutes.resolve(old.transitHistory[0], on: old)?.name == "13")
let national = snapshot([debit(), trip()])
let local = snapshot([debit()], aid: cu, family: "City Union")
let saved = SavedCardRecord(snapshot: national)
try checkPair(saved, sources: 2, representative: tu)
var legacy = saved; legacy.applications = nil
try checkPair(legacy, sources: 2, representative: tu)
for order in [[national, local], [local, national]] {
    let combined = SavedCardRecord(snapshot: TransitCardSnapshot.combining(order)!)
    try checkPair(combined, sources: 3, representative: cu)
    let individual = combined.cardsByApplication
    try checkPair(individual.first { $0.selectedAID == tu }!, sources: 2, representative: tu)
    let cityOnly = individual.first { $0.selectedAID == cu }!
    precondition(TUnionBusRoutes.resolve(cityOnly.transactions[0], on: cityOnly) == nil)
    precondition(TUnionBusRoutes.resolve(combined.transactions[0], on: cityOnly) == nil)
}
// Without a mirrored TU payment the existing match requires the exact padded terminal.
let padded = snapshot([trip(gateID: "0000" + terminal)])
try checkPair(SavedCardRecord(snapshot: TransitCardSnapshot.combining([local, padded])!), sources: 2, representative: cu)
let distinct = snapshot([trip("001B"), trip(gateID: "0000" + terminal)])
let cross = SavedCardRecord(snapshot: TransitCardSnapshot.combining([local, distinct])!)
precondition(cross.transitHistory.count == 2 && cross.transactions.count == 1)
precondition(TUnionBusRoutes.resolve(cross.transactions[0], on: cross)?.name == "13")
checkUnlinked(TransitCardSnapshot.combining([local, snapshot([trip()])])!, payments: 1, transit: 2)
checkUnlinked(local, payments: 1, transit: 1)
checkUnlinked(snapshot([debit()]), payments: 1, transit: 1)
checkUnlinked(snapshot([debit(cents: 199), trip()]), payments: 1, transit: 2)
checkUnlinked(snapshot([debit(), debit(2), trip()]), payments: 2, transit: 3)
let competing = snapshot([debit(), trip(), trip("001B")])
checkUnlinked(competing, payments: 1, transit: 3)
let ambiguous = SavedCardRecord(snapshot: competing)
let labels = ambiguous.transitHistory.compactMap { TUnionBusRoutes.resolve($0, on: ambiguous)?.name }
precondition(labels.sorted() == ["1", "13"], "Direct rides should keep their own labels")

for record in [trip("0012", city: "2900"), trip("4247"), trip("0000", gateID: "0012000000000000"),
               trip("FFFF", suffix: "0012000000"), trip("0012", city: "2220"), trip(type: 1),
               trip(subtype: 1), trip(subtype: 3), trip(sfi: 0x18), debit(type: 2)] {
    noRoute(snapshot([record]))
}
for code in ["1663", "3455", "4131"] { noRoute(snapshot([trip(code, city: "2900")])) }
for raw in [String(trip().hex.dropFirst()), "!" + trip().hex.dropFirst(), trip().hex + "00", trip().hex + " ", "0302"] {
    noRoute(snapshot([Record(kind: .transit, sfi: 0x1E, index: 1, hex: raw)]))
}
let mixedFiles = SavedCardRecord(snapshot: snapshot([trip(sfi: 0x18), trip()]))
let byFile = mixedFiles.transitHistory.sorted { $0.recordNumber! < $1.recordNumber! }
precondition(byFile.count == 2 && byFile[0].rawData == byFile[1].rawData)
precondition(TUnionBusRoutes.resolve(byFile[0], on: mixedFiles) == nil)
precondition(TUnionBusRoutes.resolve(byFile[1], on: mixedFiles)?.name == "13")
noRoute(snapshot([Record(kind: .transaction, sfi: 0x1E, index: 1, hex: trip().hex)]))
noRoute(snapshot([trip()], aid: cu, family: "City Union"))
noRoute(snapshot([trip()], aid: cu))
noRoute(snapshot([trip()], family: "City Union"))
noRoute(snapshot([trip()], family: "China Local"))
noRoute(snapshot([trip()], aid: "0000"))
noRoute(snapshot([debit(), trip(subtype: 1)]))

// A real line/stop match, terminal-only stop with no station key, and a padded SFI 18
// stop all beat a reviewed route code, including on the reconciled payment row.
for record in [trip(suffix: "AAAA000000"), trip(gateID: "ABCD000000000099"), trip(gateID: "0000990000000099")] {
    let source = snapshot([debit(), record])
    precondition(source.transitHistory[0].entryStation == "Synthetic stop")
    precondition(source.transactions[0].entryStation == "Synthetic stop")
    noRoute(source)
}
// Same-application terminals can differ; an actual payment-side stop must still win.
let knownPayment = SavedCardRecord(snapshot: snapshot([debit(device: "990000000099"), trip()]))
let knownLocal = snapshot([debit(device: "200099000001")], aid: cu, family: "City Union")
let localTrip = snapshot([trip(gateID: "0000200099000001")])
let knownCombined = SavedCardRecord(snapshot: TransitCardSnapshot.combining([knownLocal, localTrip])!)
for card in [knownPayment, knownCombined] {
    let payment = card.transactions[0]
    precondition(payment.sourceRecordIDs?.count == 2 && payment.category == .busOn)
    precondition(TUnionBusRoutes.resolve(payment, on: card) == nil)
    precondition(TUnionBusRoutes.resolve(card.transitHistory[0], on: card)?.name == "13")
}
print("PASS: Apple bus routes, source membership, saved History and exact pairing")
'''


@unittest.skipUnless(sys.platform == "darwin" and shutil.which("swiftc"), "Requires Swift on macOS")
class TUnionBusRouteTests(unittest.TestCase):
    def test_history_and_unique_reconciliation(self):
        with tempfile.TemporaryDirectory(prefix="cardbal-tu-routes-") as temp:
            directory = Path(temp)
            (directory / "Models.swift").write_text(models())
            (directory / "main.swift").write_text(SWIFT)
            contents = directory / "History.app/Contents"
            binary = contents / "MacOS/History"
            binary.parent.mkdir(parents=True)
            resources = contents / "Resources"
            resources.mkdir()
            (contents / "Info.plist").write_bytes(plistlib.dumps({
                "CFBundleExecutable": "History", "CFBundleIdentifier": "ad.neko.cardbal.history-test",
                "CFBundleDevelopmentRegion": "en",
            }))
            shutil.copy2(ROOT / "data/stations/routes/raw/tunion_bus_routes.tsv", resources)
            shutil.copy2(IOS / "Resources/TUnionCityCodes.json", resources)
            shutil.copytree(IOS / "Resources/en.lproj", resources / "en.lproj")
            (resources / "TUnionLineStations.json").write_text(json.dumps({"16100012AAAA": "Synthetic stop"}))
            with contextlib.closing(sqlite3.connect(resources / "cardbal_transit.sqlite")) as db, db:
                db.execute("CREATE TABLE tunion_terminal_stations (record_kind, city_id, terminal_code, station_name, station_key)")
                db.executemany("INSERT INTO tunion_terminal_stations VALUES (?, ?, ?, ?, ?)", [
                    ("1e", "1610", "ABCD000000000099", "Synthetic stop", None),
                    ("18", "1610", "990000000099", "Synthetic stop", None),
                ])
                db.execute("CREATE TABLE cityunion_terminal_prefixes (terminal_prefix, station_name, line_name, station_type, station_key)")
                db.execute("INSERT INTO cityunion_terminal_prefixes VALUES ('200099000001', 'Synthetic stop', '', '公交', NULL)")
            sources = ["NFC/CardTransport.swift", "NFC/ScanProgress.swift", "NFC/Decoders/TransitCardDecoder.swift",
                       "NFC/Profiles/SnapperPlusProtocol.swift", "NFC/Decoders/TUnionDecoder.swift", "Utils/DateFormatting.swift",
                       "Models/ScanResultField.swift", "Models/TransitApplications.swift", "Helpers/TUnionBusRoutes.swift"]
            build = subprocess.run(["swiftc", str(directory / "Models.swift"), str(directory / "main.swift"),
                                    *[str(IOS / path) for path in sources], "-o", str(binary)],
                                   capture_output=True, text=True, timeout=120)
            self.assertEqual(build.returncode, 0, build.stdout + build.stderr)
            run = subprocess.run([str(binary)], capture_output=True, text=True, timeout=30)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertIn("PASS:", run.stdout)
            (resources / "tunion_bus_routes.tsv").write_text(
                "1610\t0012\tA\n1610\t0012\tB\n1610\t0012\tC\n1610\t001B\t1\n", encoding="utf-8")
            run = subprocess.run([str(binary), "duplicate-key"], capture_output=True, text=True, timeout=30)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertIn("PASS:", run.stdout)


if __name__ == "__main__":
    unittest.main()
