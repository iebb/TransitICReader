package ad.neko.cardbal.android.data

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real card histories, decoded with the bundled station catalog. */
class SampleWalletEditingTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val decoder = TransactionDecoder(context)
    private val cards = javaClass.classLoader!!.getResourceAsStream("owner-wallet.json")!!.bufferedReader().use {
        Json { ignoreUnknownKeys = true }.decodeFromString<CardBackupData>(it.readText()).cards
    }

    @Test fun deletingAnyRowRemovesThatRowAlone() {
        fun rows(card: SavedCardRecord) = decoder.transactionsFor(card).map { it.sourceApplicationID to it.rawData }
        var checked = 0
        val failures = mutableListOf<String>()
        for (card in cards) {
            val before = rows(card)
            decoder.transactionsFor(card).forEach { tx ->
                val after = rows(decoder.removingRecord(card, tx))
                val expected = before - setOf(tx.sourceApplicationID to tx.rawData)
                if (after.toSet() != expected.toSet()) failures += "${card.id} ${tx.rawData}: ${before.size} -> ${after.size}"
                checked++
            }
        }
        assertTrue(checked > 100)
        assertEquals("", failures.joinToString("\n"))
    }

    @Test fun atlasPlacesTheSampleWallet() {
        val atlas = CityAtlas.load(context, cards, decoder)
        assertTrue(atlas.countries.size > 1)
        for (level in AtlasLevel.entries) {
            val visits = atlas.visits.getValue(level)
            assertTrue(visits.isNotEmpty())
            assertEquals(visits.size, visits.map { it.id }.toSet().size)
            assertTrue(atlas.lines.getValue(level).isNotEmpty())
        }
    }
}
