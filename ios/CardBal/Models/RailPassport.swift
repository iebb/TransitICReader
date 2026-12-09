import Combine
import Foundation
import SQLite3

/// These identifiers are local completion flags, not route or achievement IDs.
enum RailPassportStamp: String, Codable, CaseIterable, Identifiable, Sendable {
    case firstRide, cityHopper, cityCollector, threeCountries

    var id: String { rawValue }
    var threshold: Int {
        switch self {
        case .firstRide: return 1
        case .cityHopper, .threeCountries: return 3
        case .cityCollector: return 10
        }
    }
}

enum RailPassportPhase: Equatable { case checking, ready, failed }

struct RailPassportSnapshot {
    let phase: RailPassportPhase
    let earned: Set<RailPassportStamp>
    private let counts: [Int]?

    fileprivate init(phase: RailPassportPhase, earned: Set<RailPassportStamp>, progress: RailPassportProgress? = nil) {
        self.phase = phase
        self.earned = earned
        counts = progress.map { progress in
            RailPassportStamp.allCases.map { min(progress.count(for: $0), $0.threshold) }
        }
    }

    var hasEligibleRide: Bool? { count(for: .firstRide).map { $0 > 0 } }
    func count(for stamp: RailPassportStamp) -> Int? {
        guard let i = RailPassportStamp.allCases.firstIndex(of: stamp) else { return nil }
        return counts?[i]
    }
}

struct RailPassportProgress: Equatable, Sendable {
    var hasRide = false
    var cities = Set<String>()
    var countries = Set<String>()

    fileprivate func count(for stamp: RailPassportStamp) -> Int {
        switch stamp {
        case .firstRide: return hasRide ? 1 : 0
        case .cityHopper, .cityCollector: return cities.count
        case .threeCountries: return countries.count
        }
    }

    var completed: Set<RailPassportStamp> {
        Set(RailPassportStamp.allCases.filter { count(for: $0) >= $0.threshold })
    }
}

/// Deliberately separate from the wallet SQLite file (which is copied to iCloud)
/// and from CardBackupData. Persist completion only; never persist evidence.
struct RailPassportLedger {
    let url: URL

    func read() throws -> Set<RailPassportStamp> {
        do {
            let data = try Data(contentsOf: url)
            return Set(try JSONDecoder().decode([RailPassportStamp].self, from: data))
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return []
        }
    }

    func retain(_ completed: Set<RailPassportStamp>) throws -> Set<RailPassportStamp> {
        let previous = try read()
        let earned = previous.union(completed)
        guard earned != previous else { return earned }
        var directory = url.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        let ordered = RailPassportStamp.allCases.filter { earned.contains($0) }
        try JSONEncoder().encode(ordered).write(to: url, options: .atomic)
        return earned
    }

    func erase() throws {
        do {
            try FileManager.default.removeItem(at: url)
        } catch let error as CocoaError where error.code == .fileNoSuchFile || error.code == .fileReadNoSuchFile {
            // Already erased.
        }
    }
}

@MainActor
final class RailPassportStore: ObservableObject {
    @Published private(set) var snapshot = RailPassportSnapshot(phase: .checking, earned: [])
    private weak var wallet: CardWalletStore?
    private var observation: AnyCancellable?
    private var work: Task<RailPassportProgress, Error>?
    private var revision: Int?

    init(wallet: CardWalletStore) {
        self.wallet = wallet
        observation = wallet.$railPassportRevision.sink { [weak self] _ in
            // @Published fires before its property's new value is readable.
            Task { @MainActor [weak self] in self?.refresh() }
        }
    }

    deinit { work?.cancel() }

    func retry() {
        guard snapshot.phase == .failed else { return }
        refresh(force: true)
    }

    private func refresh(force: Bool = false) {
        guard let wallet else { return }
        let current = wallet.railPassportRevision
        guard force || revision != current else { return }
        revision = current
        work?.cancel()
        let ledger = wallet.railPassportLedger
        var earned = snapshot.earned
        do {
            earned = try ledger.read()
        } catch {
            snapshot = RailPassportSnapshot(phase: .failed, earned: earned)
            return
        }
        let history: [String]
        do {
            history = try wallet.railPassportSavedHistory()
        } catch {
            snapshot = RailPassportSnapshot(phase: .failed, earned: earned)
            return
        }
        snapshot = RailPassportSnapshot(phase: .checking, earned: earned)
        let catalogURL = Bundle.main.url(forResource: "cardbal_transit", withExtension: "sqlite")
        let job = Task.detached(priority: .utility) {
            try RailPassportEvidence.resolve(savedHistory: history, catalogURL: catalogURL)
        }
        work = job
        Task { [weak self, weak wallet] in
            let result = await job.result
            guard let self, let wallet, self.revision == current,
                  wallet.railPassportRevision == current, !job.isCancelled else { return }
            self.work = nil
            do {
                let progress = try result.get()
                self.snapshot = RailPassportSnapshot(phase: .ready, earned: try ledger.retain(progress.completed),
                                                     progress: progress)
            } catch {
                self.snapshot = RailPassportSnapshot(phase: .failed, earned: earned)
            }
        }
    }
}

/// Resolve original saved records, not the Atlas presence list, rendered route,
/// enriched payment rows, scanner dates, or issuer fields.
enum RailPassportEvidence {
    private enum Adapter: Hashable { case japan, tUnion, cityUnion, korea }
    private struct Record: Hashable {
        let adapter: Adapter
        let family: String
        let bytes: Data
    }

    // The current bundled SQLite catalogue has blank CN mode columns. These are
    // narrowly scoped station-key prefixes, not terminal guesses or a CN mode
    // default. Tests audit every shipped key under them against the pinned
    // Trip Reader source cache's explicit metro classification.
    static let tUnionMetroPrefixes = ["10000100", "29000001", "29000002", "332001", "690009"]
    static let cityUnionMetroPrefixes = ["20001101", "20001102"]
    private static let japanFamilies: Set<String> = [
        "suica", "pasmo", "icoca", "manaca", "sugoca", "hayakaken", "kitaca", "nimoca", "toica", "japan transit ic"
    ]
    private static let koreaFamilies: Set<String> = [
        "t-money", "tmoney", "ezl", "cashbee", "ezl / cashbee", "namane", "climate card", "moiba", "k-cash", "kcash"
    ]

    static func resolve(savedHistory: [String], catalogURL: URL?) throws -> RailPassportProgress {
        let decoder = JSONDecoder()
        var records = Set<Record>()
        for json in savedHistory {
            try Task.checkCancellation()
            records.formUnion(Self.records(in: try decoder.decode(SavedCardRecord.self, from: Data(json.utf8))))
        }
        return try resolve(records: records, catalogURL: catalogURL)
    }

    static func resolve(cards: [SavedCardRecord], catalogURL: URL?) throws -> RailPassportProgress {
        try resolve(records: Set(cards.flatMap(records(in:))), catalogURL: catalogURL)
    }

    private static func records(in card: SavedCardRecord) -> [Record] {
        func adapter(_ technology: String, _ family: String, _ aid: String?, _ system: String?) -> Adapter? {
            let name = family.lowercased().trimmingCharacters(in: .whitespacesAndNewlines)
            if technology == "FeliCa", (system == nil || system?.uppercased() == "0003"), japanFamilies.contains(name) {
                return .japan
            }
            guard technology == "ISO7816" else { return nil }
            let selected = aid?.uppercased()
            if selected == CityUnionDecoder.applicationAID { return .cityUnion }
            if selected == TUnionDecoder.applicationAID { return .tUnion }
            if selected == nil {
                if name == "city union" { return .cityUnion }
                if ["china t-union", "t-union"].contains(name) { return .tUnion }
            }
            return koreaFamilies.contains(name) ? .korea : nil
        }
        func record(_ adapter: Adapter, _ family: String, _ hex: String, _ transit: Bool, _ sfi: Int?) -> Record? {
            let length: Int
            switch adapter {
            case .japan:
                // 090F has an explicit process and region. Legacy 16-bit gate
                // records lack the area bits and may be resolved by inference.
                guard !transit, sfi == nil || sfi == 0 else { return nil }
                length = 16
            case .tUnion:
                guard transit, sfi == nil || sfi == 0x1E else { return nil }
                length = 48
            case .cityUnion:
                guard !transit, sfi == nil || sfi == 0x18 else { return nil }
                length = 23
            case .korea:
                guard transit, sfi == nil || sfi == 3 else { return nil }
                length = 52
            }
            // Work only with the saved format; never repair malformed payloads.
            guard hex.utf8.count == length * 2, hex.utf8.allSatisfy({ (48...57).contains($0) || (65...70).contains($0) || (97...102).contains($0) }) else { return nil }
            let bytes = Data(hexString: hex)
            guard bytes.count == length, bytes.contains(where: { $0 != 0 }), bytes.contains(where: { $0 != 0xFF }) else { return nil }
            return Record(adapter: adapter, family: adapter == .korea ? family : "", bytes: bytes)
        }
        let apps = card.applicationSnapshots
        if !apps.isEmpty || card.applications != nil {
            return apps.flatMap { app -> [Record] in
                guard let source = adapter(app.technology, app.cardFamily, app.selectedAID, app.systemCode) else { return [] }
                return app.records.compactMap {
                    guard $0.kind != .auxiliary else { return nil }
                    return record(source, app.cardFamily, $0.hex, $0.kind == .transit, $0.sfi)
                }
            }
        }
        guard let source = adapter(card.technology, card.cardFamily, card.selectedAID, card.systemCode) else { return [] }
        return card.rawTransactions.compactMap { record(source, card.cardFamily, $0, false, nil) }
            + card.rawTransitHistory.compactMap { record(source, card.cardFamily, $0, true, nil) }
    }

    private static func resolve(records: Set<Record>, catalogURL: URL?) throws -> RailPassportProgress {
        var result = RailPassportProgress()
        guard !records.isEmpty else { return result }
        guard let catalogURL else { throw RailPassportReadError.unavailable }
        let catalog = try RailPassportDatabase(url: catalogURL)
        for record in records {
            try Task.checkCancellation()
            let data = record.bytes
            switch record.adapter {
            case .japan:
                guard let row = JapaneseICDecoder.decodeTransaction(block: data, context: [], index: 0, family: "Japan Transit IC"),
                      row.date != nil, row.category == .train else { continue }
                for endpoint in [row.entryStationCode, row.exitStationCode].compactMap({ $0 }) {
                    try collect(catalog, namespace: "jp.felica.hex", code: String(endpoint.dropFirst(2)),
                                event: "any", country: "JP", status: "csv", into: &result)
                }
            case .tUnion:
                // 1E gate record, not a PBOC payment. Subtype 01 and the
                // independently reviewed metro station key must both agree.
                guard data[9] == 0x01, [0x03, 0x04].contains(data[0]),
                      let row = TUnionDecoder.decodeTravelRecord(data: data, index: 0),
                      let date = row.date, matchesRecordedChinaTimestamp(data, at: 25, decoded: date) else { continue }
                let city = data.subdata(in: 32..<34).hexString.uppercased()
                let station = data.subdata(in: 10..<17).hexString.uppercased()
                let fullCode = city + station
                guard let recorded = TUnionCityDatabase.lookupStationKey(cityID: city, stationID: station),
                      fullCode.dropFirst(recorded.count).allSatisfy({ $0 == "0" }),
                      tUnionMetroPrefixes.contains(where: { recorded.hasPrefix($0) }),
                      (row.category == .trainOn && row.entryStationCode == recorded
                        || row.category == .trainOff && row.exitStationCode == recorded),
                      let place = try endpoint(catalog, namespace: "cn.tunion.station_key", code: recorded,
                                               event: "any", country: "CN", status: "csv"),
                      try hasUniqueTUnionStation(catalog, fullCode: fullCode, stationID: place.id) else { continue }
                add(place, into: &result)
            case .cityUnion:
                guard [0x06, 0x09].contains(data[9]),
                      let row = CityUnionDecoder.decodeTransitRecord(data: data, index: 0),
                      row.category == .train || row.category == .trainOn || row.category == .trainOff,
                      let date = row.date, matchesRecordedChinaTimestamp(data, at: 16, decoded: date),
                      let terminal = row.terminalID,
                      let station = CityUnionStationDatabase.lookup(terminalID: terminal, date: date),
                      cityUnionMetroPrefixes.contains(where: { station.prefix.hasPrefix($0) }),
                      let stationKey = station.stationKey else { continue }
                // A terminal proves one endpoint; it need not say entry or exit.
                // Both checked-in aliases must agree on its canonical station.
                let byKey = try endpoint(catalog, namespace: "cn.tunion.station_key", code: stationKey,
                                         event: "any", country: "CN", status: "csv")
                let byTerminal = try endpoint(catalog, namespace: "cn.cityunion.terminal_prefix", code: station.prefix,
                                              event: "any", country: "CN", status: "csv")
                if let byKey, byTerminal == byKey { add(byKey, into: &result) }
            case .korea:
                let brand = ICCardBrand.from(family: record.family)
                guard brand.isKorean, data[2] == 0 || data[2] == 1,
                      KoreanTransitTimestampDecoder.decode(data, brand: brand) != nil else { continue }
                guard let modes = KOTRISTransportModeCatalog.bundled else { throw RailPassportReadError.unavailable }
                guard modes.mode(forKoreanTransitRecord: data)?.transportClass == .rail else { continue }
                let code = data.subdata(in: 5..<11).hexString.uppercased()
                try collect(catalog, namespace: "kr.ksx.location", code: code, event: data[2] == 0 ? "entry" : "exit",
                            country: "KR", status: "reviewed", into: &result)
            }
        }
        return result
    }

    private static func matchesRecordedChinaTimestamp(_ data: Data, at offset: Int, decoded date: Date) -> Bool {
        // A display date is not proof that every BCD field was valid and read
        // exactly. Check the recorded local time against all decoded components.
        var fields: [Int] = []
        for byte in data[offset..<(offset + 7)] {
            let high = Int(byte >> 4), low = Int(byte & 0x0F)
            guard high <= 9, low <= 9 else { return false }
            fields.append(high * 10 + low)
        }
        let calendar = CardDateFormatting.calendar(for: .tUnion)
        let decoded = calendar.dateComponents([.year, .month, .day, .hour, .minute, .second], from: date)
        return decoded.year == fields[0] * 100 + fields[1]
            && decoded.month == fields[2] && decoded.day == fields[3]
            && decoded.hour == fields[4] && decoded.minute == fields[5] && decoded.second == fields[6]
    }

    private static func hasUniqueTUnionStation(_ db: RailPassportDatabase, fullCode: String, stationID: String) throws -> Bool {
        // Several networks right-pad station keys to the wire width. A longer
        // display match is not proof if a shorter zero-padded key names a
        // different station; an alias to the same canonical station is fine.
        var code = fullCode
        while code.count > 4 {
            var conflict = false
            try db.query("""
                SELECT station_id FROM station_identifiers
                WHERE namespace = 'cn.tunion.station_key' AND code = ? AND station_id <> ?
                """, bindings: [code, stationID]) { _ in conflict = true }
            if conflict { return false }
            guard code.last == "0" else { break }
            code.removeLast()
        }
        return true
    }

    private struct Endpoint: Hashable {
        let id: String
        let country: String
        let city: String?
    }

    private static func collect(_ db: RailPassportDatabase, namespace: String, code: String, event: String,
                                country: String, status: String, into result: inout RailPassportProgress) throws {
        if let place = try endpoint(db, namespace: namespace, code: code, event: event, country: country, status: status) {
            add(place, into: &result)
        }
    }

    private static func add(_ place: Endpoint, into result: inout RailPassportProgress) {
        result.hasRide = true
        result.countries.insert(place.country)
        if let city = place.city { result.cities.insert(city) }
    }

    private static func endpoint(_ db: RailPassportDatabase, namespace: String, code: String, event: String,
                                 country: String, status: String) throws -> Endpoint? {
        var candidates = Set<Endpoint>()
        var rejected = false
        try db.query("""
            SELECT s.id, s.country_code, c.id, s.is_pseudo, s.match_status, s.city_id
            FROM station_identifiers AS i
            JOIN stations AS s ON s.id = i.station_id
            LEFT JOIN cities AS c ON c.id = s.city_id AND c.country_code = s.country_code
            WHERE i.namespace = ? AND i.code = ? AND i.event_kind IN ('any', ?)
            """, bindings: [namespace, code, event]) { row in
            guard let id = RailPassportDatabase.text(row, 0), RailPassportDatabase.text(row, 1) == country,
                  sqlite3_column_int(row, 3) == 0, RailPassportDatabase.text(row, 4) == status else {
                rejected = true
                return
            }
            let city = RailPassportDatabase.text(row, 2)
            guard city == RailPassportDatabase.text(row, 5) else { rejected = true; return }
            candidates.insert(Endpoint(id: id, country: country, city: city))
        }
        return !rejected && candidates.count == 1 ? candidates.first : nil
    }
}

private enum RailPassportReadError: Error { case unavailable }

private final class RailPassportDatabase {
    private let handle: OpaquePointer

    init(url: URL) throws {
        var db: OpaquePointer?
        let result = sqlite3_open_v2(url.path, &db, SQLITE_OPEN_READONLY, nil)
        guard result == SQLITE_OK, let db else {
            if let db { sqlite3_close(db) }
            throw RailPassportReadError.unavailable
        }
        handle = db
        sqlite3_busy_timeout(db, 2_000)
    }

    deinit { sqlite3_close(handle) }

    func query(_ sql: String, bindings: [String] = [], row: (OpaquePointer) throws -> Void) throws {
        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement) }
        guard sqlite3_prepare_v2(handle, sql, -1, &statement, nil) == SQLITE_OK, let statement else {
            throw RailPassportReadError.unavailable
        }
        let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
        for (i, value) in bindings.enumerated() {
            guard sqlite3_bind_text(statement, Int32(i + 1), value, -1, transient) == SQLITE_OK else {
                throw RailPassportReadError.unavailable
            }
        }
        while true {
            switch sqlite3_step(statement) {
            case SQLITE_ROW: try row(statement)
            case SQLITE_DONE: return
            default: throw RailPassportReadError.unavailable
            }
        }
    }

    static func text(_ statement: OpaquePointer, _ column: Int32) -> String? {
        sqlite3_column_text(statement, column).map { String(cString: $0) }
    }
}
