package ad.neko.cardbal.android.data

import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class WalletEditingTest {
    private fun card(id: String, order: Int = 0) = SavedCardRecord(
        id = id, cardFamily = "Test", technology = "FeliCa", identifierLabel = "IDm", rawIdentifierValue = id,
        identifierValue = id, scannedAt = Instant.parse("2026-01-01T00:00:00Z"), color = SavedCardColor.Black, order = order,
    )

    @Test fun movingACardRenumbersTheWallet() {
        // Cards saved before ordering existed all share place 0.
        val cards = listOf(card("a"), card("b"), card("c"))
        val moved = movingCard(cards, "c", 0)
        assertEquals(listOf("c", "a", "b"), moved.map { it.id })
        assertEquals(listOf(0, 1, 2), moved.map { it.order })
        assertEquals(listOf("a", "b", "c"), movingCard(moved, "c", 99).map { it.id })
    }

    @Test fun movingNothingLeavesTheWalletUntouched() {
        val cards = listOf(card("a"), card("b"))
        assertSame(cards, movingCard(cards, "a", 0))
        assertSame(cards, movingCard(cards, "missing", 1))
        assertEquals(emptyList<SavedCardRecord>(), movingCard(emptyList(), "a", 0))
    }

    private val day = Instant.parse("2026-01-01T00:00:00Z")
    private fun tx(raw: String, date: Instant = day) = TransitTransaction(type = "Transaction", rawData = raw, date = date)

    @Test fun removingARecordTakesEveryCopyOfItOnly() {
        val saved = card("a").copy(rawTransactions = listOf("0A", "0a", "0B"), rawTransitHistory = listOf("0C"))
        val result = saved.removingRecord(tx("0A")) { it.rawTransactions.distinct().map(::tx) }
        assertEquals(listOf("0B"), result.rawTransactions)
        assertEquals(listOf("0C"), result.rawTransitHistory)
    }

    @Test fun removingAPaymentTakesTheTripItWasHiding() {
        val saved = card("a").copy(rawTransactions = listOf("0A", "0B"), rawTransitHistory = listOf("1A", "1B"))
        // A trip shows on its own only once its payment is gone.
        val other = Instant.parse("2026-01-02T00:00:00Z")
        val history = { card: SavedCardRecord ->
            card.rawTransactions.map { tx(it, if (it == "0A") day else other) } +
                card.rawTransitHistory.filter { "0${it[1]}" !in card.rawTransactions }.map { tx(it, if (it == "1A") day else other) }
        }
        val result = saved.removingRecord(tx("0A"), history)
        assertEquals(listOf("0B"), result.rawTransactions)
        assertEquals(listOf("1B"), result.rawTransitHistory)
    }

    @Test fun aRowWithoutRawDataRemovesNothing() {
        val saved = card("a").copy(rawTransactions = listOf("0A"))
        assertSame(saved, saved.removingRecord(TransitTransaction(type = "Transaction")) { emptyList() })
    }
}
