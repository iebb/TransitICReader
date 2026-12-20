#if DEBUG && targetEnvironment(simulator)
import SwiftUI

@main
struct RouteHost: App {
    private let card = try! savedBusCard()
    private let compact = CommandLine.arguments.contains("-compact")
    private let payments = CommandLine.arguments.contains("-payments")

    var body: some Scene {
        WindowGroup {
            QuickHistorySheet(mode: payments ? .transactions : .transit, card: card, store: nil)
                .tint(.primary)
                // Accessibility Medium scales caption 1 from 12 to 18 points.
                .dynamicTypeSize(compact ? .accessibility1 : .large)
                .frame(width: compact ? 320 : nil)
        }
    }
}

// Only public route keys and invented fares, balances and dates. Terminal fields
// use all-FF padding, not plausible IDs. No card number, UID, store or scan.
private func savedBusCard() throws -> SavedCardRecord {
    func bytes(_ number: UInt32) -> Data {
        withUnsafeBytes(of: number.bigEndian) { Data($0) }
    }
    let trips: [(city: String, line: String, kind: UInt8, date: String, fare: UInt32, balance: UInt32)] = [
        ("2900", "1151", 0x06, "20240402160000", 250, 1900),
        ("2900", "1152", 0x04, "20240402100000", 200, 2150),
        ("1610", "0012", 0x03, "20240401100000", 150, 2350),
    ]
    let travel = trips.enumerated().map { offset, trip in
        var data = Data(repeating: 0, count: 48)
        data[0] = trip.kind
        data.replaceSubrange(1..<9, with: Data(repeating: 0xFF, count: 8))
        data[9] = 0x02
        data.replaceSubrange(10..<12, with: Data(hexString: trip.line))
        data.replaceSubrange(17..<21, with: bytes(trip.fare))
        data.replaceSubrange(21..<25, with: bytes(trip.balance))
        data.replaceSubrange(25..<32, with: Data(hexString: trip.date))
        data.replaceSubrange(32..<34, with: Data(hexString: trip.city))
        return TransitApplicationRecord(kind: .transit, sfi: 0x1E, index: offset + 1, hex: data.hexString)
    }

    // One same-application payment, uniquely matched by time and fare. It has
    // no city or route of its own: only reconciliation can supply those labels.
    var debit = Data(repeating: 0, count: 23)
    debit[1] = 1
    debit.replaceSubrange(5..<9, with: bytes(trips[0].fare))
    debit[9] = 0x09
    debit.replaceSubrange(10..<16, with: Data(repeating: 0xFF, count: 6))
    debit.replaceSubrange(16..<23, with: Data(hexString: trips[0].date))
    let payment = TransitApplicationRecord(kind: .transaction, sfi: 0x18, index: 1, hex: debit.hexString)
    var snapshot = TransitCardSnapshot(
        technology: "ISO7816", cardFamily: "China T-Union", identifierLabel: "", identifierValue: "",
        rawIdentifierValue: "", pmm: nil, systemCode: nil, selectedAID: TUnionDecoder.applicationAID,
        balanceText: nil, balanceDetail: nil, realSerialNumber: nil, region: nil,
        resultFields: [], rawSections: [], rawTransactions: [payment.hex], rawTransitHistory: travel.map(\.hex),
        scannedAt: Date(timeIntervalSince1970: 1_712_102_400)
    )
    let application = TransitApplication(snapshot: snapshot, records: [payment] + travel)
    snapshot.applications = [application]
    let encoded = try JSONEncoder().encode(SavedCardRecord(snapshot: snapshot))
    let saved = try JSONDecoder().decode(SavedCardRecord.self, from: encoded)
    let rides = saved.transitHistory
    let payments = saved.transactions
    precondition(rides.count == 3 && payments.count == 1)
    let pair = [payment, travel[0]].map { $0.sourceID(in: application.id) }.sorted()
    precondition(rides[0].sourceRecordIDs == pair && payments[0].sourceRecordIDs == pair)
    precondition(payments[0].rawData == payment.hex.uppercased() && payments[0].amount == -2.5)
    return saved
}
#endif
