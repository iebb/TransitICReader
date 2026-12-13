"""Execute the production Swift station resolver and record decoders on macOS."""

import contextlib
import json
import re
import shutil
import sqlite3
import subprocess
import tempfile
import unittest
from pathlib import Path

from tools.paths import ROOT


def production_decoder_source():
    """The production record decoders, station catalogs and travel fare rule, with test adapters."""
    source = (ROOT / "ios/CardBal/NFC/Decoders/TUnionDecoder.swift").read_text()
    # From the catalogs to the end of the file, including TUnionTravelFare.
    catalog = source[source.index("enum CityUnionStationDatabase {"):].replace("Bundle.main.url(", "resourceURL(")
    source = source[source.index("struct TUnionDecoder:"):]
    methods = []
    for name in ("decodePBOC", "decodeTravelRecord", "decodePBOCType", "decodeTravelType", "formatBCDTime"):
        matches = re.findall(r"^    (?:private )?static func " + name + r"\(.*?^    }", source, re.M | re.S)
        assert matches, name
        methods.extend(matches)
    return ADAPTERS + catalog + "\nstruct TUnionDecoder {\n" + "\n".join(methods) + "\n}\n"


def run_swift(test, directory, main):
    swift = directory / "main.swift"
    swift.write_text(production_decoder_source() + main)
    binary = directory / "test-runtime"
    build = subprocess.run(["swiftc", str(swift), "-o", str(binary)], capture_output=True, text=True)
    test.assertEqual(build.returncode, 0, build.stdout + build.stderr)
    result = subprocess.run([str(binary), str(directory)], capture_output=True, text=True)
    test.assertEqual(result.returncode, 0, result.stdout + result.stderr)
    test.assertIn("PASS:", result.stdout)


ADAPTERS = r'''
import Foundation
import SQLite3
func resourceURL(forResource name: String, withExtension ext: String) -> URL? {
    let path = URL(fileURLWithPath: CommandLine.arguments[1]).appendingPathComponent(name + "." + ext)
    return FileManager.default.fileExists(atPath: path.path) ? path : nil
}
enum TransactionCategory { case topUp, purchase, adjustment, refund, unknown, busOn, trainOn, busOff, trainOff, bus, train }
enum CardBrand { case tUnion }
enum CardDateFormatting {
    static func parseCompactDateTime(_ text: String, format: String, brand: CardBrand) -> Date? { nil }
}
struct TransitTransaction {
    let date: Date?
    let time: String?
    let amount: Decimal
    let terminalID: String
    let type: String
    let category: TransactionCategory
    let balanceAfter: Decimal?
    let location: String?
    var entryStation: String? = nil
    var exitStation: String? = nil
    var entryStationCode: String? = nil
    var exitStationCode: String? = nil
    let rawData: String
    let recordNumber: Int
    var amountKnown: Bool = true
}
extension Data {
    var hexString: String { map { String(format: "%02X", $0) }.joined() }
    init(hex: String) {
        self.init(stride(from: 0, to: hex.count, by: 2).map { offset in
            UInt8(hex[hex.index(hex.startIndex, offsetBy: offset)..<hex.index(hex.startIndex, offsetBy: offset + 2)], radix: 16)!
        })
    }
}
'''


@unittest.skipUnless(shutil.which("swiftc"), "Requires the Swift toolchain")
class TUnionStationRuntimeTests(unittest.TestCase):
    def test_exact_terminal_fallbacks_and_station_prefix_precedence(self):
        main = r'''
func check(_ condition: @autoclosure () -> Bool, _ message: String) {
    precondition(condition(), message)
}
check(TUnionCityDatabase.lookupStationKey(cityID: "3320", stationID: "01010000000000") == "33200101", "Ningbo short code")
check(TUnionCityDatabase.lookupStationName(cityID: "3450", stationID: "31130000000000") == "仙居南", "Taizhou missing rail code")
check(TUnionCityDatabase.lookupTerminalStation(recordKind: "18", terminalID: "413101784816")?.cityID == "3310", "PBOC exact lookup")
check(TUnionCityDatabase.lookupTerminalStation(recordKind: "18", terminalID: "413101784817") == nil, "Neighboring gate guessed")
check(TUnionCityDatabase.lookupTerminalStation(recordKind: "18", terminalID: "41310178481600") == nil, "Terminal prefix accepted")
check(TUnionCityDatabase.lookupTerminalStation(recordKind: "18", terminalID: "AABBCCDDEEFF") == nil, "Ambiguous city guessed")
check(TUnionCityDatabase.lookupTerminalStation(recordKind: "18", terminalID: "aabbccddeeff", cityID: "3310")?.name == "杭州市站", "City filtering or case normalization")
check(TUnionCityDatabase.lookupTerminalStation(recordKind: "18", terminalID: "413101784816", cityID: "3320") == nil, "Wrong city matched")
let brt = TUnionCityDatabase.lookupTravelStation(cityID: "3610", stationID: "FFFFFFFFFFFFFF", terminalID: "0000413106085352")
check(brt?.name == "铜陵新村" && brt?.stationKey == nil, "Terminal-only BRT invented a map code")
let priority = TUnionCityDatabase.lookupTravelStation(cityID: "3320", stationID: "01010000000000", terminalID: "0000413106085352")
check(priority?.name == "高桥西", "Terminal overrode exact station prefix")
check(TUnionCityDatabase.lookupTravelStation(cityID: "3310", stationID: "FFFFFFFFFFFFFF", terminalID: "0000413101784816")?.name == "市民中心", "Padded PBOC terminal fallback")
check(TUnionCityDatabase.lookupTravelStation(cityID: "3310", stationID: "FFFFFFFFFFFFFF", terminalID: "FFFF413101784816") == nil, "Nonzero terminal prefix truncated")
check(CityUnionStationDatabase.cityName("2000") == "上海市", "CU city 2000 must be Shanghai")
check(CityUnionStationDatabase.cityName("5180") == "深圳市", "CU Shenzhen city differs from TU 5840")
check(CityUnionStationDatabase.lookup(terminalID: "200011011101", date: nil) == nil, "Undated Shanghai CU terminal guessed")
check(CityUnionStationDatabase.lookup(terminalID: "200011011101", date: Date(timeIntervalSince1970: 1_000_000_000)) == nil, "Pre-2017 Shanghai CU terminal guessed")
check(CityUnionStationDatabase.lookup(terminalID: "200011011101", date: Date(timeIntervalSince1970: 1_800_000_000))?.name == "莘庄", "Shanghai prefix lookup regressed")
let shenzhen = TUnionCityDatabase.lookupTravelStation(cityID: "5840", stationID: "00000000000016", terminalID: "0000000268035001")
check(shenzhen?.name == "后瑞" && shenzhen?.stationKey == nil, "Shenzhen terminal lookup or invented map code")
check(TUnionCityDatabase.lookupTravelStation(cityID: "5840", stationID: "00000000000016", terminalID: "0000000240013001")?.name == "岗厦", "Conflicting station field overrode Shenzhen terminal")
check(TUnionCityDatabase.lookupTravelStation(cityID: "5840", stationID: "00000000000015", terminalID: "0000000268008001")?.name == "会展中心", "Shenzhen second reported field")
check(TUnionCityDatabase.lookupTravelStation(cityID: "5840", stationID: "00000000000016", terminalID: "0000000368035001") == nil, "Shenzhen discriminator ignored")
check(TUnionCityDatabase.lookupTravelStation(cityID: "3320", stationID: "FFFFFFFFFFFFFF", terminalID: "0000000268035001") == nil, "Wrong city used Shenzhen terminal")
check(CityUnionStationDatabase.shenzhenTravelTerminal(cityID: "5840", terminalID: "0000000268035ZZZ") == nil, "Invalid Shenzhen terminal accepted")
check(CityUnionStationDatabase.lookup(terminalID: "518068035001", date: nil)?.name == "后瑞", "Shenzhen CU terminal lookup")
check(CityUnionStationDatabase.lookup(terminalID: "518068099001", date: nil) == nil, "Broad Shenzhen line prefix matched a station")
check(CityUnionStationDatabase.cityName("3100") == "杭州市", "CU city 3100 must be Hangzhou")
check(CityUnionStationDatabase.lookup(terminalID: "310001028402", date: nil)?.stationKey == "331000010006", "Hangzhou CU terminal lookup")
check(CityUnionStationDatabase.lookup(terminalID: "310001028499", date: nil) == nil, "Unlisted Hangzhou terminal guessed")
check(CityUnionStationDatabase.lingnanLookup(terminalID: "010000163423")?.name == "天河客运站", "Lingnan Pass terminal lookup")
check(CityUnionStationDatabase.lingnanLookup(terminalID: "0100001634") == nil, "Lingnan terminal prefix accepted")
check(CityUnionStationDatabase.lookup(terminalID: "010000163423", date: nil) == nil, "Lingnan terminal resolved as City Union")
var pboc = Data(repeating: 0, count: 23)
pboc[9] = 0x06
pboc.replaceSubrange(10..<16, with: Data(hex: "413101784816"))
check(TUnionDecoder.decodePBOC(data: pboc, index: 0)?.location == "杭州市 • 市民中心", "PBOC station not surfaced")
check(TUnionDecoder.decodePBOC(data: pboc, index: 0, resolveTUnionTerminals: false)?.location == nil, "Another card family used T-Union terminals")
pboc[9] = 0x02
check(TUnionDecoder.decodePBOC(data: pboc, index: 0)?.location == nil, "Top-up mislabeled as station purchase")
var travel = Data(repeating: 0, count: 48)
travel[0] = 0x03
travel[9] = 0x02
travel.replaceSubrange(1..<9, with: Data(hex: "0000413106085352"))
travel.replaceSubrange(10..<17, with: Data(hex: "FFFFFFFFFFFFFF"))
travel.replaceSubrange(32..<34, with: Data(hex: "3610"))
let trip = TUnionDecoder.decodeTravelRecord(data: travel, index: 0)
check(trip?.entryStation == "铜陵新村" && trip?.entryStationCode == nil, "BRT decoder output")
travel.replaceSubrange(1..<9, with: Data(hex: "0000000268035001"))
travel.replaceSubrange(10..<17, with: Data(hex: "00000000000016"))
travel.replaceSubrange(32..<34, with: Data(hex: "5840"))
let shenzhenTrip = TUnionDecoder.decodeTravelRecord(data: travel, index: 0)
check(shenzhenTrip?.entryStation == "后瑞" && shenzhenTrip?.entryStationCode == nil, "Shenzhen decoder output")
travel.replaceSubrange(1..<9, with: Data(hex: "0000000268099001"))
let unknownShenzhen = TUnionDecoder.decodeTravelRecord(data: travel, index: 0)
check(unknownShenzhen?.entryStationCode == "TU:5840:1E:0000000268099001", "Shenzhen report repeated a non-station field")
check(unknownShenzhen?.location?.contains("Terminal 0000000268099001") == true, "Unknown Shenzhen terminal not surfaced")
print("PASS: production T-Union station and terminal decoding")
'''
        with tempfile.TemporaryDirectory(prefix="cardbal-tunion-") as temporary:
            directory = Path(temporary)
            (directory / "TUnionLineStations.json").write_text(json.dumps({"33200101": "高桥西", "34503113": "仙居南"}))
            (directory / "TUnionCityCodes.json").write_text(json.dumps({"3310": "杭州市", "3610": "合肥市"}))
            with contextlib.closing(sqlite3.connect(directory / "cardbal_transit.sqlite")) as connection, connection:
                connection.execute("CREATE TABLE tunion_terminal_stations (record_kind, city_id, terminal_code, station_name, station_key)")
                connection.executemany("INSERT INTO tunion_terminal_stations VALUES (?, ?, ?, ?, ?)", [
                    ("18", "3310", "413101784816", "市民中心", "331000040011"),
                    ("1e", "3610", "0000413106085352", "铜陵新村", None),
                    ("18", "3310", "AABBCCDDEEFF", "杭州市站", None),
                    ("18", "3320", "AABBCCDDEEFF", "宁波市站", None),
                ])
                connection.execute("CREATE TABLE cityunion_terminal_prefixes (terminal_prefix, station_name, line_name, station_type, station_key)")
                connection.executemany("INSERT INTO cityunion_terminal_prefixes VALUES (?, ?, ?, ?, ?)", [
                    ("2000110111", "莘庄", "1号线", "地铁", "290000010011"),
                    ("518068035", "后瑞", "1号线", "地铁", None),
                    ("518040013", "岗厦", "10号线", "地铁", None),
                    ("518068008", "会展中心", "1号线", "地铁", None),
                    ("310001028402", "七堡", "1号线", "", "331000010006"),
                    ("010000163423", "天河客运站", "3号线", "", "581000030010"),
                ])
            run_swift(self, directory, main)

    def test_little_endian_travel_fares(self):
        """Same vectors as Android TUnionTravelRecordTest."""
        main = r'''
func check(_ condition: @autoclosure () -> Bool, _ message: String) {
    precondition(condition(), message)
}
// A Dongguan bus trip whose terminal wrote the fare C8000000 little-endian (¥2.00); balance 00001388 is ¥50.00.
let dongguan = Data(hex: "06000041310086165202210501016020" + "09C80000000000138820261205174521" + "602011616020FFFFFFFF008449000100")
func record(fare: String? = nil, balance: String? = nil, time: String? = nil, type: UInt8? = nil) -> Data {
    var data = dongguan
    if let fare { data.replaceSubrange(17..<21, with: Data(hex: fare)) }
    if let balance { data.replaceSubrange(21..<25, with: Data(hex: balance)) }
    if let time { data.replaceSubrange(25..<32, with: Data(hex: time)) }
    if let type { data[0] = type }
    return data
}
func decode(_ data: Data, _ context: [Data] = []) -> TransitTransaction {
    TUnionDecoder.decodeTravelRecord(data: data, index: 0, context: context)!
}
// The 14:22 bus exit before the trip and the next day's entry, both at ¥50.00.
let neighbours = [record(fare: "00000000", time: "20261205142200", type: 0x04),
                  record(fare: "00000000", time: "20261206140200", type: 0x03)]

// (a) The reported record.
for context in [[], neighbours, neighbours + [record()]] {
    let trip = decode(record(), context)
    check(trip.amountKnown && trip.amount == Decimal(string: "-2"), "Dongguan little-endian fare")
    check(trip.balanceAfter == 50, "Dongguan balance")
    check(trip.type == "Bus Trip" && trip.category == .bus, "Dongguan trip type")
    check(trip.location == "东莞市 • Station 21050101602009", "Dongguan city: \(trip.location ?? "nil")")
}

// (b) Normal big-endian fares are unchanged, up to ¥10,000, even when the balance does not match.
check(decode(record(fare: "000000C8")).amount == Decimal(string: "-2"), "Big-endian fare changed")
check(decode(record(fare: "00000000")).amountKnown && decode(record(fare: "00000000")).amount == 0, "Free trip became unknown")
check(decode(record(fare: "000F4240")).amount == -10_000, "¥10,000 big-endian fare changed")
let unrelated = record(fare: "00000000", balance: "00002710", time: "20261205142200")
check(decode(record(fare: "000000C8"), [unrelated]).amountKnown && decode(record(fare: "000000C8"), [unrelated]).amount == Decimal(string: "-2"),
      "Balance check applied to a big-endian fare")

// (c) An impossible fare without a plausible reversal is unknown; the balance is kept.
for fare in ["FFFFFFFF", "000F4241", "A1860100"] {
    let trip = decode(record(fare: fare))
    check(!trip.amountKnown && trip.amount == 0 && trip.balanceAfter == 50, "Impossible fare \(fare) shown")
}
check(TUnionTravelFare.fen(record(fare: "FFFFFFFF"), balanceBeforeFen: nil) == nil, "FFFFFFFF accepted")
check(TUnionTravelFare.fen(record(fare: "A0860100"), balanceBeforeFen: nil) == 100_000, "¥1,000 reversed fare rejected")

// (d) When the balance changed, the reversed fare must equal the drop.
let matching = record(fare: "00000000", balance: "00001450", time: "20261205142200")
let mismatching = record(fare: "00000000", balance: "0000157C", time: "20261205142200")
check(TUnionTravelFare.balanceBeforeFen(of: record(), in: [matching]) == 5200, "Balance before")
check(decode(record(), [matching]).amountKnown && decode(record(), [matching]).amount == Decimal(string: "-2"), "Matching drop rejected")
check(!decode(record(), [mismatching]).amountKnown && decode(record(), [mismatching]).amount == 0, "Mismatching drop accepted")
// Only the latest earlier record counts; later and same-time records are ignored.
let older = record(fare: "00000000", balance: "0000157C", time: "20261204080000")
let later = record(fare: "00000000", balance: "0000157C", time: "20261206140200")
check(decode(record(), [older, matching, later, record(balance: "0000157C")]).amount == Decimal(string: "-2"), "Wrong previous record")
// Disagreeing records at the latest earlier time leave the balance before unknown: rule 2 alone decides.
check(TUnionTravelFare.balanceBeforeFen(of: record(), in: [matching, mismatching]) == nil, "Ambiguous balance before")
check(decode(record(), [matching, mismatching]).amount == Decimal(string: "-2"), "Ambiguous context")
check(TUnionTravelFare.fen(record(), balanceBeforeFen: 5500) == nil, "Mismatch")
check(TUnionTravelFare.fen(record(), balanceBeforeFen: 5200) == 200, "Match")
check(TUnionTravelFare.fen(record(), balanceBeforeFen: 5000) == 200, "Unchanged balance")
check(TUnionTravelFare.limits.impossibleAboveFen == 1_000_000 && TUnionTravelFare.limits.reversedMaxFen == 100_000, "Limits differ from Android")
// A shared history switches from the single-row scan to its lazy index. Compare
// each lookup to the original scan, including duplicate and conflicting groups.
let invalid = record(balance: "0000157C", time: "2026120517FA00")
let emptyTime = record(time: "00000000000000")
let short = Data(record(time: "20261205171000").prefix(47))
for rows in [[later, matching, older, matching, invalid, emptyTime, short],
             [matching, mismatching, matching, older, later], [short, invalid], []] {
    var history = TUnionTravelFare.BalanceHistory(rows)
    for query in [record(), record(), later, matching, older, invalid, emptyTime,
                  record(time: "20261212000000"), record(time: "20261205142201")] {
        let expected = TUnionTravelFare.balanceBeforeFen(of: query, in: rows)
        check(history.balanceBeforeFen(of: query) == expected, "Indexed prior balance differs from scan")
        let indexed = TUnionDecoder.decodeTravelRecord(data: query, index: 0) { history.balanceBeforeFen(of: query) }!
        let scanned = decode(query, rows)
        check(indexed.amountKnown == scanned.amountKnown && indexed.amount == scanned.amount, "Indexed fare differs from scan")
    }
}
var lookups = 0
for fare in ["000000C8", "FFFFFFFF"] {
    _ = TUnionDecoder.decodeTravelRecord(data: record(fare: fare), index: 0) { lookups += 1; return nil }
}
check(lookups == 0, "Non-candidate fares forced history decoding")
print("PASS: T-Union little-endian travel fares")
'''
        with tempfile.TemporaryDirectory(prefix="cardbal-tunion-fare-") as temporary:
            directory = Path(temporary)
            # The shipped city names, so Dongguan (6020) is checked against the app's data.
            shutil.copy(ROOT / "ios/CardBal/Resources/TUnionCityCodes.json", directory / "TUnionCityCodes.json")
            (directory / "TUnionLineStations.json").write_text("{}")
            run_swift(self, directory, main)


if __name__ == "__main__":
    unittest.main()
