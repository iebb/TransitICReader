import Foundation

/// History-only label. The line/stop bytes remain a code, not a station name or a map key.
struct TUnionBusRoute {
    let city: String
    let cityID: String
    let name: String
    let stationID: String

    var label: String { String(format: String(localized: "Route %@"), name) }
    var summary: String { "\(city) · \(label)" }
}

/// Index the card's actual travel sources once per list. Reconciliation already puts the
/// unique trip's source ID on both rows, even when a City Union payment represents the pair.
struct TUnionBusRoutes {
    private var trips: [String: TransitApplicationRecord] = [:]

    init(on card: SavedCardRecord) {
        for app in card.applicationSnapshots {
            // City Union and other China families share the broad .tUnion brand. Old
            // flattened wallets can lack an AID but still name the family and travel file.
            guard app.technology == "ISO7816",
                  ["china t-union", "t-union"].contains(app.cardFamily.lowercased()),
                  app.isTUnion || (card.applications == nil && app.selectedAID == nil) else { continue }
            for record in app.records where record.kind == .transit && record.sfi == 0x1E {
                trips[record.sourceID(in: app.id)] = record
            }
        }
    }

    static func resolve(_ tx: TransitTransaction, on card: SavedCardRecord) -> TUnionBusRoute? {
        Self(on: card).resolve(tx)
    }

    func resolve(_ tx: TransitTransaction) -> TUnionBusRoute? {
        guard [.busOn, .busOff, .bus].contains(tx.category), let ids = tx.sourceRecordIDs else { return nil }
        let sources = ids.compactMap { trips[$0] }
        // Data(hexString:) is deliberately permissive elsewhere. Reject separators,
        // non-hex values and odd lengths here before it can strip or pad anything.
        guard sources.count == 1, let record = sources.first, record.hex.utf8.count == 96,
              record.hex.allSatisfy({ $0.isASCII && $0.isHexDigit }) else { return nil }
        let data = record.data
        guard [UInt8(0x03), 0x04, 0x02, 0x06].contains(data[0]), data[9] == 0x02 else { return nil }

        // Enrichment uses the trip's location, so recheck a payment's own terminal
        // against its native catalog before replacing the trip's unresolved label.
        if tx.rawData?.utf8.count == 46, let terminal = tx.terminalID {
            if tx.sourceApplicationID == "ISO7816:\(CityUnionDecoder.applicationAID)" {
                guard CityUnionStationDatabase.lookup(terminalID: terminal, date: tx.date) == nil else { return nil }
            } else {
                guard TUnionCityDatabase.lookupTerminalStation(recordKind: "18", terminalID: terminal) == nil else { return nil }
            }
        }

        let cityID = data.sliceHexString(start: 32, length: 2)
        let stationID = data.sliceHexString(start: 10, length: 7)
        let terminalID = data.sliceHexString(start: 1, length: 8)
        guard TUnionCityDatabase.lookupTravelStation(cityID: cityID, stationID: stationID, terminalID: terminalID) == nil,
              let name = Self.names[cityID + stationID.prefix(4)],
              let city = TUnionCityDatabase.lookupCityName(for: cityID) else { return nil }
        return TUnionBusRoute(city: city, cityID: cityID, name: name, stationID: stationID)
    }

    private static let names: [String: String] = {
        guard let url = Bundle.main.url(forResource: "tunion_bus_routes", withExtension: "tsv"),
              let text = try? String(contentsOf: url, encoding: .utf8) else { return [:] }
        var names: [String: String] = [:]
        var seen = Set<String>()
        for line in text.split(separator: "\n") {
            let fields = line.split(separator: "\t", omittingEmptySubsequences: false)
            guard fields.count == 3, fields[0].count == 4, fields[1].count == 4 else { continue }
            let key = String(fields[0]) + fields[1]
            let name = String(fields[2])
            names[key] = seen.insert(key).inserted && !name.trimmingCharacters(in: .whitespaces).isEmpty ? name : nil
        }
        return names
    }()
}
