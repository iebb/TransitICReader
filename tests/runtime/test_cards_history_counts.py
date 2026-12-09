"""Run the production Cards history-count queue with generated card inputs.

Cards faces read their transaction and transit counts from one background
worker instead of decoding both histories while SwiftUI draws. The queue and
its input comparison are compiled from SavedCardRecord.swift; the card model
and history decoder are small adapters, so this checks scheduling, reuse and
invalidation, not SwiftUI rendering. Exact counts against the real decoders
are covered by the dual-application and Trip Reader backup tests.
"""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from tools.paths import ROOT


def between(text, start, end):
    return text.split(start, 1)[1].split(end, 1)[0]


ADAPTERS = r'''
import Combine
import Foundation

enum RawHistoryKind { case transactions, transit }
struct TransitApplicationRecord: Equatable, Sendable { let hex: String }
struct TransitApplication: Equatable, Sendable {
    var technology = "ISO7816", cardFamily = "China T-Union"
    var selectedAID: String? = "A00000063201010510009156000014A1", systemCode: String? = nil
    var records: [TransitApplicationRecord] = []
    var label = ""
}
struct SavedCardRecord: Equatable, Sendable {
    var id: String
    var technology = "ISO7816", cardFamily = "China T-Union"
    var selectedAID: String? = nil, systemCode: String? = nil
    var rawTransactions: [String] = [], rawTransitHistory: [String] = []
    var applications: [TransitApplication]? = nil
    var customTitle: String? = nil, order = 0
    var applicationSnapshots: [TransitApplication] { applications ?? [] }
    fileprivate func legacyHistory(kind: RawHistoryKind, countsOnly: Bool = false) -> [String] {
        kind == .transit ? rawTransitHistory : rawTransactions
    }
}
enum TransitApplicationHistory {
    static func counts(_ apps: [TransitApplication]) -> (transactions: Int, transit: Int) {
        (apps.reduce(0) { $0 + $1.records.filter { $0.hex.hasPrefix("P") }.count },
         apps.reduce(0) { $0 + $1.records.filter { $0.hex.hasPrefix("T") }.count })
    }
}
'''

MAIN = r'''
func check(_ condition: @autoclosure () -> Bool, _ message: String) { precondition(condition(), message) }

final class Meter: @unchecked Sendable {
    private let lock = NSLock()
    private var calls: [String] = []
    private var gates: [String: DispatchSemaphore] = [:]
    private var environment = WalletCardHistoryEnvironment()
    var decodes: [String] { lock.withLock { calls } }
    func hold(_ id: String) -> DispatchSemaphore { lock.withLock { let gate = DispatchSemaphore(value: 0); gates[id] = gate; return gate } }
    var currentEnvironment: WalletCardHistoryEnvironment {
        get { lock.withLock { environment } }
        set { lock.withLock { environment = newValue } }
    }
    func decode(_ input: WalletCardHistoryInput) -> WalletCardHistoryCounts? {
        let gate = lock.withLock { () -> DispatchSemaphore? in
            calls.append(input.card.id)
            return gates.removeValue(forKey: input.card.id)
        }
        gate?.wait()
        return input.decode()
    }
}

@MainActor func settle(_ label: String, _ done: () -> Bool) async {
    for _ in 0..<2_000 where !done() { try? await Task.sleep(nanoseconds: 1_000_000) }
    check(done(), "Timed out: " + label)
    // Let any spurious extra work show up before the caller counts decodes.
    try? await Task.sleep(nanoseconds: 20_000_000)
}

func card(_ id: String, purchases: Int, trips: Int, legacy: Bool = false) -> SavedCardRecord {
    let records = (0..<purchases).map { TransitApplicationRecord(hex: "P\($0)") } + (0..<trips).map { TransitApplicationRecord(hex: "T\($0)") }
    var card = SavedCardRecord(id: id)
    if legacy {
        card.rawTransactions = records.filter { $0.hex.hasPrefix("P") }.map(\.hex)
        card.rawTransitHistory = records.filter { $0.hex.hasPrefix("T") }.map(\.hex)
    } else {
        card.applications = [TransitApplication(records: records)]
    }
    return card
}

@main struct Tests {
    @MainActor static func main() async {
        let meter = Meter()
        let queue = WalletCardHistoryQueue(readEnvironment: { meter.currentEnvironment }, decoder: { meter.decode($0) })
        func input(_ card: SavedCardRecord) -> WalletCardHistoryInput { WalletCardHistoryInput(card: card, environment: queue.environment) }

        // The front card and its wide pane share one decode; a second wallet card waits its turn.
        let front = card("front", purchases: 3, trips: 2), other = card("other", purchases: 1, trips: 4, legacy: true)
        let face = WalletCardHistoryRequest(), pane = WalletCardHistoryRequest(), second = WalletCardHistoryRequest()
        queue.attach(second, input: input(other), priority: false)
        queue.attach(face, input: input(front), priority: true)
        queue.attach(pane, input: input(front), priority: true)
        check(face.counts(for: input(front)) == nil, "A count appeared before it was decoded")
        await settle("first counts") { face.counts != nil && pane.counts != nil && second.counts != nil }
        check(face.counts(for: input(front)) == WalletCardHistoryCounts(transactions: 3, transit: 2), "Wrong front counts")
        check(pane.counts == face.counts, "The wide pane disagreed with its card face")
        check(second.counts(for: input(other)) == WalletCardHistoryCounts(transactions: 1, transit: 4), "Wrong legacy counts")
        check(meter.decodes.filter { $0 == "front" }.count == 1, "Face and pane decoded the same card twice: \(meter.decodes)")
        check(meter.decodes.count == 2, "Unexpected decodes: \(meter.decodes)")

        // Redraws, title, order and artwork changes do not decode again.
        var renamed = front; renamed.customTitle = "Commute"; renamed.order = 7
        queue.change(face, input: input(front), priority: true)
        queue.change(face, input: input(renamed), priority: true)
        check(face.counts(for: input(renamed)) == WalletCardHistoryCounts(transactions: 3, transit: 2), "A display-only edit hid the counts")
        await settle("redraw") { true }
        check(meter.decodes.count == 2, "A redraw decoded history: \(meter.decodes)")

        // Changed history never shows the old figures, even while the new ones are pending.
        let gate = meter.hold("front")
        let grown = card("front", purchases: 4, trips: 2)
        queue.change(face, input: input(grown), priority: true)
        queue.change(pane, input: input(grown), priority: true)
        check(face.counts(for: input(grown)) == nil && pane.counts == nil, "Old counts were shown for changed history")
        // A newer edit arrives while the previous decode is still running.
        let newest = card("front", purchases: 5, trips: 3)
        try? await Task.sleep(nanoseconds: 20_000_000)
        queue.change(face, input: input(newest), priority: true)
        queue.change(pane, input: input(newest), priority: true)
        gate.signal()
        await settle("newest counts") { face.counts != nil && pane.counts != nil }
        check(face.counts(for: input(newest)) == WalletCardHistoryCounts(transactions: 5, transit: 3), "A stale result was published")
        check(face.counts(for: input(grown)) == nil, "Counts were returned for a different input")
        check(meter.decodes.filter { $0 == "front" }.count == 3, "Coalesced decode count: \(meter.decodes)")

        // Equal history on another card face reuses the ready result immediately.
        let copy = WalletCardHistoryRequest()
        queue.attach(copy, input: input(newest), priority: false)
        check(copy.counts(for: input(newest)) == WalletCardHistoryCounts(transactions: 5, transit: 3), "Ready duplicate not reused")

        // A card without history shows no chips at once, without the worker.
        let blank = WalletCardHistoryRequest(), explicit = WalletCardHistoryRequest()
        var explicitEmpty = card("explicit", purchases: 0, trips: 0); explicitEmpty.applications = []
        let before = meter.decodes.count
        queue.attach(blank, input: input(card("blank", purchases: 0, trips: 0)), priority: false)
        queue.attach(explicit, input: input(explicitEmpty), priority: false)
        check(blank.counts == WalletCardHistoryCounts(transactions: 0, transit: 0), "Empty card waited for the worker")
        check(explicit.counts == WalletCardHistoryCounts(transactions: 0, transit: 0), "Explicit empty card waited for the worker")
        await settle("empty") { true }
        check(meter.decodes.count == before, "Empty cards were decoded")

        // Removing a card cancels its pending work and frees its result; another card still finishes.
        let removedGate = meter.hold("removed")
        let removed = WalletCardHistoryRequest(), later = WalletCardHistoryRequest()
        queue.attach(removed, input: input(card("removed", purchases: 2, trips: 2)), priority: true)
        queue.attach(later, input: input(card("later", purchases: 2, trips: 1)), priority: false)
        try? await Task.sleep(nanoseconds: 20_000_000)
        queue.detach(removed)
        removedGate.signal()
        await settle("after removal") { later.counts != nil }
        check(removed.counts == nil, "A removed card received counts")
        check(later.counts == WalletCardHistoryCounts(transactions: 2, transit: 1), "Later card counts")

        // Unmounting releases results; remounting decodes again (no hidden cache).
        queue.detach(face); queue.detach(pane); queue.detach(copy)
        check(face.counts == nil, "Detached face kept its counts")
        let remount = WalletCardHistoryRequest()
        let decodesBeforeRemount = meter.decodes.count
        queue.attach(remount, input: input(newest), priority: true)
        await settle("remount") { remount.counts != nil }
        check(meter.decodes.count == decodesBeforeRemount + 1, "Remount did not decode exactly once")

        // A system calendar, locale or time zone change recomputes counts.
        var changed = WalletCardHistoryEnvironment(); changed.timeZone = TimeZone(identifier: "Pacific/Kiritimati")!
        if changed == meter.currentEnvironment { changed.timeZone = TimeZone(identifier: "Pacific/Niue")! }
        meter.currentEnvironment = changed
        let beforeEnvironment = meter.decodes.count
        queue.refreshEnvironment()
        check(queue.environment == changed, "Environment change ignored")
        await settle("environment") { remount.counts != nil && second.counts != nil && later.counts != nil }
        check(remount.counts(for: input(newest)) == WalletCardHistoryCounts(transactions: 5, transit: 3), "Recomputed counts")
        check(meter.decodes.count == beforeEnvironment + 3, "Environment change decode count: \(meter.decodes)")
        print("PASS: Cards history counts decode once off the main thread, coalesce, and never show stale figures")
    }
}
'''


@unittest.skipUnless(shutil.which("swiftc"), "Requires Swift")
class CardsHistoryCountQueueTests(unittest.TestCase):
    def test_queue_reuses_coalesces_and_invalidates(self):
        saved = (ROOT / "ios/CardBal/Models/SavedCardRecord.swift").read_text()
        queue = saved[saved.index("struct WalletCardHistoryCounts:"):]
        with tempfile.TemporaryDirectory(prefix="cardbal-cards-counts-") as temporary:
            swift = Path(temporary) / "test.swift"
            swift.write_text(ADAPTERS + queue + MAIN)
            binary = Path(temporary) / "test-cards-counts"
            build = subprocess.run(["swiftc", "-swift-version", "5", "-parse-as-library", str(swift), "-o", str(binary)],
                                   capture_output=True, text=True)
            self.assertEqual(build.returncode, 0, build.stdout + build.stderr)
            run = subprocess.run([str(binary)], capture_output=True, text=True, timeout=120)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertIn("PASS:", run.stdout)


class CardsHistoryCountSourceTests(unittest.TestCase):
    """Source contracts: Cards faces never decode full history while drawing."""

    def test_cards_faces_use_the_queue_and_only_the_scan_preview_stays_immediate(self):
        content = (ROOT / "ios/CardBal/ContentView.swift").read_text()
        wallet = (ROOT / "ios/CardBal/Views/WalletCardView.swift").read_text()
        detail = (ROOT / "ios/CardBal/Views/SavedCardDetailView.swift").read_text()
        face = between(wallet, "struct WalletCardView: View {", "private func historyButton(")
        self.assertNotIn("card.transactions", face)
        self.assertNotIn("card.transitHistory", face)
        self.assertIn("WalletCardHistoryCountScope(card: card, priority:", face)
        pane = between(content, "private struct CardHistoryPane: View {", "@ViewBuilder")
        self.assertNotIn("card.transactions", pane)
        self.assertNotIn("card.transitHistory", pane)
        self.assertIn("WalletCardHistoryCountScope(card: card, priority: true)", pane)
        cards = between(content, "struct CardsView: View {", "private struct WalletStackPane: View {")
        self.assertNotIn("immediateHistoryCounts", cards)
        self.assertIn("prioritizesHistory: store.cards.first?.id == card.id", cards)
        # Only the fresh scan result decodes its just-scanned card once for its chips.
        self.assertEqual(content.count("immediateHistoryCounts: { card.immediateWalletHistoryCounts }"), 1)
        scan = between(content, "struct ScanHomeView: View {", "struct CardsView: View {")
        self.assertIn("immediateHistoryCounts: { card.immediateWalletHistoryCounts }", scan)
        self.assertNotIn("immediateHistoryCounts", detail)

    def test_saved_card_detail_and_customize_never_decode_history_on_the_main_actor(self):
        """Saved-card detail and Customize are entered and left repeatedly. Their
        preview chips use the off-main count worker; their lists use the reader."""
        detail = (ROOT / "ios/CardBal/Views/SavedCardDetailView.swift").read_text()
        for full_decode in ("immediateWalletHistoryCounts", "immediateHistoryCounts", "card.transactions",
                            "card.transitHistory", ".unifiedRecentTransactions", "TransitApplicationHistory.decode",
                            "TransitApplicationHistory.counts", "TransactionDecoderRegistry.", "legacyHistory("):
            self.assertNotIn(full_decode, detail)
        saved = between(detail, "struct SavedCardDetailView: View {", "struct CardCustomizeView: View {")
        customize = detail[detail.index("struct CardCustomizeView: View {"):]
        preview = between(saved, "private func cardPreviewSection(", ".frame(maxWidth: .infinity)")
        live = between(customize, "private func livePreview(", ".frame(maxWidth: 300)")
        for face in (preview, live):
            self.assertIn("WalletCardView(", face)
            self.assertIn("prioritizesHistory: true", face)
        # Without immediate counts, a WalletCardView face reads the shared count scope.
        wallet = (ROOT / "ios/CardBal/Views/WalletCardView.swift").read_text()
        body = between(wallet, "struct WalletCardView: View {", "private func face(")
        self.assertIn("if let immediateHistoryCounts {", body)
        self.assertIn("WalletCardHistoryCountScope(card: card, priority: prioritizesHistory || isExpanded || isSelected)", body)
        # Detail rows load off the UI actor through the cancellable reader.
        self.assertIn("SavedCardHistoryReader(card: card, isEnabled: viewSelection != .settings)", saved)


if __name__ == "__main__":
    unittest.main()
