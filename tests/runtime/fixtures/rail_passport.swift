// Routes and timestamps below are generated; endpoint tokens are public catalogue keys.
func check(_ condition: Bool, _ message: String) {
    precondition(condition, message)
}

let directory = URL(fileURLWithPath: CommandLine.arguments[2])
let catalog = resourceURL(forResource: "cardbal_transit", withExtension: "sqlite")!
let tu = TUnionDecoder.applicationAID, cu = CityUnionDecoder.applicationAID

func wallet(_ family: String, _ technology: String, _ transactions: [String] = [], _ transit: [String] = [],
            aid: String? = nil, system: String? = nil, applications: [[String: Any]]? = nil,
            copy: Int = 0) throws -> String {
    let appearance = ["red": 0.0, "green": 0.0, "blue": 0.0]
    var data: [String: Any] = [
        "id": "fixture-\(copy)", "cardFamily": family, "technology": technology, "identifierLabel": "Fixture",
        "identifierValue": "fixture-\(copy)", "rawIdentifierValue": "fixture-\(copy)", "scannedAt": copy,
        "color": appearance, "markerColor": appearance, "markerOuterColor": appearance, "markerShape": "circle",
        "imageFaceEnhancer": "none", "autoImageTextColors": false, "design": "classic", "resultFields": [],
        "rawTransactions": transactions, "rawTransitHistory": transit, "region": "Issuer is not evidence",
        "issuingCity": "Issuer is not evidence",
    ]
    data["selectedAID"] = aid
    data["systemCode"] = system
    data["applications"] = applications
    return String(decoding: try JSONSerialization.data(withJSONObject: data), as: UTF8.self)
}

func jp(_ entry: String, exit: String = "00000", kind: UInt8 = 1, date: UInt16 = 0x3243) -> String {
    let a = Int(entry, radix: 16)!, b = Int(exit, radix: 16)!
    precondition(b == 0 || a >> 16 == b >> 16)
    var bytes = Data(count: 16)
    bytes[0] = 0x16
    bytes[1] = kind
    bytes[4] = UInt8(date >> 8)
    bytes[5] = UInt8(truncatingIfNeeded: date)
    bytes[6] = UInt8(truncatingIfNeeded: a >> 8)
    bytes[7] = UInt8(truncatingIfNeeded: a)
    bytes[8] = UInt8(truncatingIfNeeded: b >> 8)
    bytes[9] = UInt8(truncatingIfNeeded: b)
    bytes[15] = UInt8(a >> 16) << 6
    return bytes.hexString
}

func chinaTU(_ key: String, subtype: UInt8 = 1, kind: UInt8 = 3, date: String = "20250203123000", pad: String? = nil) -> String {
    var bytes = Data(count: 48)
    bytes[0] = kind
    bytes[9] = subtype
    let station = String(key.dropFirst(4)).padding(toLength: 14, withPad: "0", startingAt: 0)
    bytes.replaceSubrange(10..<17, with: Data(hexString: pad ?? station))
    bytes.replaceSubrange(25..<32, with: Data(hexString: date))
    bytes.replaceSubrange(32..<34, with: Data(hexString: String(key.prefix(4))))
    return bytes.hexString
}

func chinaCU(_ terminal: String, kind: UInt8 = 6, date: String = "20250203123000") -> String {
    var bytes = Data(count: 23)
    bytes[8] = 10
    bytes[9] = kind
    bytes.replaceSubrange(10..<16, with: Data(hexString: terminal))
    bytes.replaceSubrange(16..<23, with: Data(hexString: date))
    return bytes.hexString
}

func kr(_ code: String, event: UInt8 = 0, date: String = "20250203123000") -> String {
    var bytes = Data(count: 52)
    bytes[2] = event
    bytes.replaceSubrange(5..<11, with: Data(hexString: code))
    bytes.replaceSubrange(11..<18, with: Data(hexString: date))
    return bytes.hexString
}

func resolve(_ rows: [String], _ db: URL? = catalog) throws -> RailPassportProgress {
    try RailPassportEvidence.resolve(savedHistory: rows, catalogURL: db)
}

let jpRide = jp("00101")
let japan = try wallet("Suica", "FeliCa", [jpRide], system: "0003")
let japanCopy = try wallet("PASMO", "FeliCa", [jp("00301"), jpRide, jpRide.lowercased()], copy: 22)
let shanghai = try wallet("City Union", "ISO7816", [chinaCU("200011011199")], aid: cu)
let shanghaiAgain = try wallet("China T-Union", "ISO7816", [], [chinaTU("290000010011", kind: 4)], aid: tu)
let ningbo = try wallet("China T-Union", "ISO7816", [], [chinaTU("33200101")], aid: tu)
let korea = try wallet("T-money", "ISO7816", [], [kr("0000001000C9")])
check(try resolve([japan]).completed == [.firstRide], "First Ride not earned from the original dated 090F")
check(try resolve([japan, japanCopy]).cities.count == 1, "Two codes for one city, copies or scans inflated progress")
check(try resolve([shanghai]).countries == ["CN"], "City Union's reviewed terminal did not count")
check(try resolve([shanghai, shanghaiAgain]).cities.count == 1, "City Union/T-Union canonical aliases counted twice")
check(try resolve([ningbo]).countries == ["CN"], "T-Union's reviewed gate did not count")
check(try resolve([korea]).countries == ["KR"], "Korean mode + station gate did not count")
check(try resolve([japan, shanghai]).completed == [.firstRide], "Reached 3-city threshold with only two cities")
check(try resolve([japan, shanghai, ningbo]).completed == [.firstRide, .cityHopper], "Incorrect 3-city threshold")
check(try resolve([japan, shanghai, korea]).completed == [.firstRide, .cityHopper, .threeCountries], "Incorrect 3-country threshold")

let both = try wallet("Suica", "FeliCa", [jp("00101", exit: "00103")])
check(try resolve([both]).cities.count == 2, "Both recorded rail endpoints should count")
let ten = ["00101", "00103", "00108", "00109", "0010D", "0010E", "00118", "00119", "0011B", "0011D"]
let nineCities = try wallet("Suica", "FeliCa", ten.dropLast().map { jp($0) })
let tenCities = try wallet("Suica", "FeliCa", ten.map { jp($0) })
check(try resolve([nineCities]).completed == [.firstRide, .cityHopper], "Nine cities reached City Collector")
check(try resolve([tenCities]).completed == [.firstRide, .cityHopper, .cityCollector], "Ten canonical cities did not reach City Collector")
let noCity = try wallet("Suica", "FeliCa", [jp("01115")])
let noCityProgress = try resolve([noCity])
check(noCityProgress.hasRide && noCityProgress.countries == ["JP"] && noCityProgress.cities.isEmpty,
      "Mapped station without a mapped city did not remain country-only evidence")

// Run each rejection in an otherwise empty wallet, then run them together.
// Aggregate labels so a Builder failure identifies every unexpected approval.
let negatives: [(String, String)] = try [
    ("JP pseudo station", wallet("Suica", "FeliCa", [jp("000F0")])),
    ("JP top-up using station bytes", wallet("Suica", "FeliCa", [jp("00101", kind: 2)])),
    ("JP bus using station bytes", wallet("Suica", "FeliCa", [jp("00101", kind: 0x0F)])),
    ("JP purchase using station bytes", wallet("Suica", "FeliCa", [jp("00101", kind: 70)])),
    ("JP empty date", wallet("Suica", "FeliCa", [jp("00101", date: 0)])),
    ("JP malformed saved hex", wallet("Suica", "FeliCa", ["GG" + String(jpRide.dropFirst(2))])),
    ("JP malformed empty record", wallet("Suica", "FeliCa", ["GG000000000000000000000000000000"])),
    ("JP gate without recorded area", wallet("Suica", "FeliCa", [], ["A0000101000032431230000000000000"])),
    ("JP wrong family", wallet("Octopus", "FeliCa", [jpRide], system: "8008")),
    ("JP wrong system", wallet("Suica", "FeliCa", [jpRide], system: "8008")),
    ("JP unknown station", wallet("Suica", "FeliCa", [jp("0FFFF")])),
    ("TU travel bytes stored as payment", wallet("China T-Union", "ISO7816", [chinaTU("33200101")], aid: tu)),
    ("TU bus subtype", wallet("China T-Union", "ISO7816", [], [chinaTU("33200101", subtype: 2)], aid: tu)),
    ("TU unknown subtype", wallet("China T-Union", "ISO7816", [], [chinaTU("33200101", subtype: 7)], aid: tu)),
    ("TU impossible calendar day", wallet("China T-Union", "ISO7816", [], [chinaTU("33200101", date: "20250230123000")], aid: tu)),
    ("TU non-BCD timestamp", wallet("China T-Union", "ISO7816", [], [chinaTU("33200101", date: "20250203123F00")], aid: tu)),
    ("TU nonzero station suffix", wallet("China T-Union", "ISO7816", [], [chinaTU("33200101", pad: "010100000000FF")], aid: tu)),
    ("TU unreviewed mode", wallet("China T-Union", "ISO7816", [], [chinaTU("34503113")], aid: tu)),
    ("TU unsupported event", wallet("China T-Union", "ISO7816", [], [chinaTU("33200101", kind: 0xFF)], aid: tu)),
    ("CU top-up using terminal bytes", wallet("City Union", "ISO7816", [chinaCU("200011011199", kind: 2)], aid: cu)),
    ("CU historical Shanghai bus overlap", wallet("City Union", "ISO7816", [chinaCU("200011011199", date: "20161231123000")], aid: cu)),
    ("CU one second before historical cutoff", wallet("City Union", "ISO7816", [chinaCU("200011011199", date: "20161231235959")], aid: cu)),
    ("CU impossible calendar day", wallet("City Union", "ISO7816", [chinaCU("200011011199", date: "20250230123000")], aid: cu)),
    ("CU non-BCD timestamp", wallet("City Union", "ISO7816", [chinaCU("200011011199", date: "20250203123F00")], aid: cu)),
    ("CU unreviewed regional terminal scope", wallet("City Union", "ISO7816", [chinaCU("310001028402")], aid: cu)),
    ("CU payment on TU application", wallet("China T-Union", "ISO7816", [chinaCU("200011011199")], aid: tu)),
    ("KR gate bytes stored as payment", wallet("T-money", "ISO7816", [kr("0000001000C9")])),
    ("KR flagged event", wallet("T-money", "ISO7816", [], [kr("0000001000C9", event: 3)])),
    ("KR unknown station", wallet("T-money", "ISO7816", [], [kr("FFFFFFFF00C9")])),
    ("KR bus with mapped endpoint", wallet("T-money", "ISO7816", [], [kr("3600035802E0")])),
    ("KR empty date", wallet("T-money", "ISO7816", [], [kr("0000001000C9", date: "00000000000000")])),
    ("KR opposite event for entry-only station", wallet("T-money", "ISO7816", [], [kr("221000000368", event: 1)])),
    ("KR incompatible application", wallet("U-Money", "ISO7816", [], [kr("0000001000C9")])),
    ("JP issuer without history", wallet("Suica", "FeliCa")),
    ("CN issuer without history", wallet("City Union", "ISO7816")),
    ("KR issuer without history", wallet("T-money", "ISO7816")),
]
var unexpected: [String] = []
for (label, savedRecord) in negatives {
    let progress = try resolve([savedRecord])
    if progress.hasRide || !progress.cities.isEmpty || !progress.countries.isEmpty {
        unexpected.append(label)
    }
}
check(unexpected.isEmpty, "Individual invalid evidence qualified: \(unexpected.joined(separator: ", "))")
check(try resolve(negatives.map { $0.1 }) == RailPassportProgress(), "Invalid evidence qualified only when combined")
let tuLeapDay = try wallet("China T-Union", "ISO7816", [], [chinaTU("33200101", date: "20240229123000")], aid: tu)
check(try resolve([tuLeapDay]).countries == ["CN"], "Valid TU leap day was rejected")
let cuCutover = try wallet("City Union", "ISO7816", [chinaCU("200011011199", date: "20170101000000")], aid: cu)
check(try resolve([cuCutover]).countries == ["CN"], "Valid CU rail at historical cutoff was rejected")
let ambiguous = directory.appendingPathComponent("ambiguous.sqlite")
check(try resolve([korea], ambiguous).completed.isEmpty, "Conflicting Korean event-scoped endpoint counted")
check(try resolve([ningbo], ambiguous).completed.isEmpty, "Conflicting T-Union zero-padded endpoint counted")

let app: [String: Any] = [
    "technology": "ISO7816", "cardFamily": "China T-Union", "identifier": "fixture", "selectedAID": tu,
    "fields": [], "diagnostics": [], "scannedAt": 0,
    "records": [["kind": "transit", "sfi": 30, "index": 1, "hex": chinaTU("33200101")]],
]
let combined = try wallet("Octopus / China T-Union", "Dual Mode", [jpRide], applications: [app])
let flattened = try wallet("Octopus / China T-Union", "Dual Mode", [], [chinaTU("33200101")], aid: tu, system: "8008")
check(try resolve([combined, flattened]) == resolve([ningbo]), "Application history or migration changed eligibility")
let wrongApp = app.merging(["records": [["kind": "transit", "sfi": 29, "index": 1, "hex": chinaTU("33200101")]]]) { _, new in new }
check(try resolve([wallet("China T-Union", "ISO7816", [], [chinaTU("33200101")], aid: tu, applications: [wrongApp])]).completed.isEmpty,
      "Wrong application file or stale flattened fallback counted")

do {
    _ = try resolve([japan], nil)
    preconditionFailure("An unavailable catalogue was reported as successful empty progress")
} catch {}
do {
    _ = try resolve(["{"], catalog)
    preconditionFailure("A malformed committed record was reported as successful empty progress")
} catch {}

let ledgerURL = directory.appendingPathComponent("local", isDirectory: true).appendingPathComponent("earned.json")
let ledger = RailPassportLedger(url: ledgerURL)
let completion = try resolve([tenCities, shanghai, korea]).completed
check(completion == Set(RailPassportStamp.allCases), "Preview stamp set is not exactly four")
check(try ledger.retain(completion) == completion, "Earned flags were not persisted")
let diskFlags = try JSONDecoder().decode([String].self, from: Data(contentsOf: ledgerURL))
check(diskFlags == RailPassportStamp.allCases.map(\.rawValue), "Persistence contains something other than completion flags")
let reopened = RailPassportLedger(url: ledgerURL)
check(try reopened.retain(resolve([]).completed) == completion, "Empty history after roll-off revoked earned stamps")
try reopened.erase()
try reopened.erase()
check(try RailPassportLedger(url: ledgerURL).read().isEmpty, "Actual erase failed to clear completion after reopen")
print("PASS: Rail Passport production adapters, thresholds, cold reopen and erase")
