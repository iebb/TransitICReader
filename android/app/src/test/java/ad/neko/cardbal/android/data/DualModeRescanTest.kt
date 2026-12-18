package ad.neko.cardbal.android.data

import ad.neko.cardbal.android.nfc.ChineseLocalProtocol
import ad.neko.cardbal.android.nfc.OctopusExchangeRate
import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.time.Duration.Companion.hours

/** Synthetic two-protocol cards, then exactly one application from the selected reader. */
class DualModeRescanTest {
    private val first = Instant.parse("2026-11-01T08:00:00Z")
    private val later = first + 1.hours
    private val octopus = TransitCardSnapshot(
        technology = "FeliCa", cardFamily = "Octopus", systemCode = "8008", pmm = "0102030405060708",
        identifierLabel = "IDm", identifierValue = "0102 0304 0506 0708", rawIdentifierValue = "0102030405060708",
        realSerialNumber = "123456789", balanceText = "HK$50.0", scannedAt = first,
        resultFields = listOf(ResultField("Octopus Number", "123456789")),
        rawSections = listOf(RawDataSection("Decoded Balance", listOf(RawDataField("Raw Stored", "850")))),
        exchangeRate = OctopusExchangeRate("0.84"),
    )
    private val tUnion = TransitCardSnapshot(
        technology = "ISO7816", cardFamily = "China T-Union", selectedAID = "A000000632010105",
        identifierLabel = "UID", identifierValue = "04A1B2C3", rawIdentifierValue = "04A1B2C3",
        realSerialNumber = "3100000000000000001", balanceText = "CNY 42.00", scannedAt = first,
        resultFields = listOf(ResultField("Brand", "China T-Union")),
        rawTransactions = listOf("11".repeat(23)), rawTransitHistory = listOf("22".repeat(48)),
    )
    private val lingnan = tUnion.copy(
        cardFamily = "Lingnan Pass", selectedAID = ChineseLocalProtocol.LINGNAN_PURSE_AID,
        realSerialNumber = "5123456789", region = "Guangzhou", resultFields = listOf(ResultField("Brand", "Lingnan Pass")),
        rawTransitHistory = emptyList(),
    )

    private fun rescan(mainland: TransitCardSnapshot, incoming: TransitCardSnapshot): SavedCardRecord {
        val combined = TransitApplication.combine(listOf(mainland, octopus))!!
        val saved = upsertingSnapshot(emptyList(), combined).single().copy(customTitle = "Travel card")
        val oneSide = incoming.copy(applications = listOf(TransitApplication.from(incoming)))
        val card = upsertingSnapshot(listOf(saved), oneSide).single()

        assertEquals(saved.id, card.id)
        assertEquals("Travel card", card.customTitle)
        assertEquals("Dual Mode", card.technology)
        assertEquals("Octopus + ${mainland.cardFamily}", card.cardFamily)
        assertEquals(octopus.rawIdentifierValue, card.rawIdentifierValue)
        assertEquals(octopus.realSerialNumber, card.realSerialNumber)
        assertEquals(saved.resultFields, card.resultFields)
        assertEquals(saved.systemCode, card.systemCode)
        assertEquals(saved.pmm, card.pmm)
        assertEquals(saved.region, card.region)
        assertEquals(saved.copy(customTitle = null).displayTitle, card.copy(customTitle = null).displayTitle)
        assertEquals(later, card.scannedAt)
        assertEquals(2, card.applications!!.size)
        return card
    }

    @Test fun felicaOnlyRescanUpdatesOctopusAndKeepsTheEntireIsoApplication() {
        val updated = octopus.copy(
            balanceText = "HK$40.0", scannedAt = later,
            rawSections = listOf(RawDataSection("Decoded Balance", listOf(RawDataField("Raw Stored", "750")))),
        )
        for (mainland in listOf(tUnion, lingnan)) {
            val card = rescan(mainland, updated)
            val apps = card.applications!!
            assertEquals(TransitApplication.from(mainland), apps.single { it.technology == "ISO7816" })
            assertEquals(TransitApplication.from(updated), apps.single { it.isOctopus })
            assertEquals(updated.balanceText, card.balanceText)
            assertEquals(mainland.rawTransactions, card.rawTransactions)
            assertEquals(mainland.rawTransitHistory, card.rawTransitHistory)
        }
    }

    @Test fun isoOnlyRescanNeverSubstitutesASerialOrAmountForAnUncalibratedOctopus() {
        val unknown = octopus.copy(balanceText = null, realSerialNumber = null, exchangeRate = null,
            resultFields = listOf(ResultField("Card Number (IDm)", octopus.identifierValue)))
        for (mainland in listOf(tUnion, lingnan)) {
            val saved = SavedCardRecord.from(TransitApplication.combine(listOf(mainland, unknown))!!)
            val updated = mainland.copy(balanceText = "CNY 20.00", scannedAt = later)
            val iso = updated.copy(applications = listOf(TransitApplication.from(updated)))
            val card = upsertingSnapshot(listOf(saved), iso).single()
            assertEquals(saved.id, card.id)
            assertNull(card.realSerialNumber)
            assertNull(card.balanceText)
            val apps = card.applications!!
            assertEquals(TransitApplication.from(unknown), apps.single { it.isOctopus })
            assertEquals(updated.balanceText, apps.single { !it.isOctopus }.balanceText)
        }
    }

    @Test fun separateSingleRadioTapsNeverCreateAnInferredPair() {
        val f = octopus.copy(applications = listOf(TransitApplication.from(octopus)))
        val iso = tUnion.copy(applications = listOf(TransitApplication.from(tUnion)))
        val wallet = upsertingSnapshot(upsertingSnapshot(emptyList(), f), iso)
        assertEquals(setOf(f.storageIdentifier, iso.storageIdentifier), wallet.map { it.id }.toSet())
        assertEquals(listOf(1, 1), wallet.map { it.applications!!.size })
    }

    @Test fun isoOnlyRescanKeepsTheEntireOctopusApplicationAndAddsToMainlandHistory() {
        for (mainland in listOf(tUnion, lingnan)) {
            val updated = mainland.copy(
                balanceText = "CNY 35.00", scannedAt = later, rawTransactions = listOf("33".repeat(23)),
                rawTransitHistory = if (mainland == tUnion) listOf("44".repeat(48)) else emptyList(),
            )
            val card = rescan(mainland, updated)
            val apps = card.applications!!
            assertEquals(TransitApplication.from(octopus), apps.single { it.isOctopus })
            assertEquals(octopus.balanceText, card.balanceText)
            val latest = TransitApplication.from(updated)
            val expected = latest.copy(records = latest.records + TransitApplication.from(mainland).records)
            assertEquals(expected, apps.single { it.technology == "ISO7816" })
            assertEquals(updated.rawTransactions + mainland.rawTransactions, card.rawTransactions)
            assertEquals(updated.rawTransitHistory + mainland.rawTransitHistory, card.rawTransitHistory)
        }
    }
}
