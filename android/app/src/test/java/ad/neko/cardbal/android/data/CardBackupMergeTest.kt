package ad.neko.cardbal.android.data

import kotlinx.datetime.Instant
import org.junit.Assert.*
import org.junit.Test

/** Importing a CardBal backup never drops a saved record. */
class CardBackupMergeTest {
    private fun records(range: IntRange) = range.reversed().map { "%028X%04X".format(0xAB, it) }
    private fun read(
        technology: String, family: String, at: Long, uses: List<String> = emptyList(), trips: List<String> = emptyList(),
        aid: String? = null, systemCode: String? = null, serial: String = "SERIAL",
    ) = TransitCardSnapshot(
        technology = technology, cardFamily = family, identifierLabel = "UID", identifierValue = "01020304", rawIdentifierValue = "01020304",
        selectedAID = aid, systemCode = systemCode, balanceText = "BALANCE $at", realSerialNumber = serial,
        rawTransactions = uses, rawTransitHistory = trips, scannedAt = Instant.fromEpochSeconds(at),
    )

    @Test fun olderBackupAddsHistoryWithoutRollingBack() {
        val phone = SavedCardRecord.from(read("ISO7816", "T-money", 300, records(5..40), records(21..40))).copy(order = 3)
        val old = SavedCardRecord.from(read("ISO7816", "T-money", 100, records(1..10).map(String::lowercase), records(1..10)))
            .copy(customTitle = "Old name", color = SavedCardColor.Black, faceImageFileName = "photo.jpg")
        val other = SavedCardRecord.from(read("ISO7816", "T-money", 100, serial = "OTHER"))
        val (cards, merged) = mergingBackupCards(listOf(phone), listOf(old, other))
        assertEquals(1, merged)
        assertEquals(listOf(phone.id, other.id), cards.map { it.id })
        val card = cards.first()
        assertEquals(records(1..40), card.rawTransactions.map(String::uppercase))
        assertEquals(records(21..40) + records(1..10), card.rawTransitHistory)
        assertEquals(listOf("BALANCE 300", phone.scannedAt, 3), listOf(card.balanceText, card.scannedAt, card.order))
        // The phone's card was never customised, so the backup's look comes back.
        assertEquals(listOf("Old name", SavedCardColor.Black, "photo.jpg"), listOf(card.customTitle, card.color, card.faceImageFileName))
        assertEquals(cards, mergingBackupCards(cards, listOf(old, other)).first)
    }

    @Test fun newerBackupSuppliesTheBalanceButNotTheLook() {
        val phone = SavedCardRecord.from(read("ISO7816", "T-money", 100, records(1..3))).copy(customTitle = "Mine", color = SavedCardColor.White)
        val backup = SavedCardRecord.from(read("ISO7816", "T-money", 200, records(2..9))).copy(customTitle = "Theirs", color = SavedCardColor.Black)
        val card = phone.mergingBackup(backup)
        assertEquals(records(1..9), card.rawTransactions)
        assertEquals(listOf("BALANCE 200", "Mine", SavedCardColor.White), listOf(card.balanceText, card.customTitle, card.color))
    }

    @Test fun iPhoneTextForNoBalanceIsNotABalance() {
        val phone = SavedCardRecord.from(read("ISO7816", "Climate Card", 200)).copy(balanceText = null)
        val iPhone = SavedCardRecord.from(read("ISO7816", "Climate Card", 100)).copy(balanceText = "N/A")
        assertNull(mergingBackupCards(listOf(phone), listOf(iPhone)).first.single().balanceText)
        assertNull(mergingBackupCards(emptyList(), listOf(iPhone)).first.single().balanceText)
    }

    /** Amounts are differences between neighbours, so two phones' histories must interleave. */
    @Test fun japaneseHistoriesInterleaveByDateAndCounter() {
        fun use(day: Int, counter: Int) = "16010002%04X0000000000000000%04X00".format(0x3400 or day, counter).let { it.take(26) + it.takeLast(6) }
        val all = (1..12).reversed().map { use(1 + it / 3, it) }
        assertTrue(all.all { it.length == 32 })
        val phone = SavedCardRecord.from(read("FeliCa", "Suica", 300, all.take(3) + all.takeLast(3), systemCode = "0003"))
        val backup = SavedCardRecord.from(read("FeliCa", "Suica", 200, all.subList(3, 9), systemCode = "0003"))
        assertEquals(all, phone.mergingBackup(backup).rawTransactions)
        assertEquals(all, backup.mergingBackup(phone).rawTransactions)
    }

    @Test fun applicationsMergeWithABackupSavedBeforeThem() {
        val modern = read("ISO7816", "Tianfu Tong", 300, records(6..15), aid = "AID").let { snapshot ->
            snapshot.copy(applications = listOf(TransitApplication.from(snapshot, snapshot.rawTransactions.mapIndexed { index, raw ->
                TransitApplicationRecord("transaction", 5, index + 1, raw)
            })))
        }
        val legacy = SavedCardRecord.from(read("ISO7816", "Tianfu Tong", 100, records(1..10)))
        val card = mergingBackupCards(listOf(SavedCardRecord.from(modern)), listOf(legacy)).first.single()
        assertEquals(1, card.applications!!.size)
        assertEquals(records(1..15), card.rawTransactions)
        assertEquals("BALANCE 300", card.balanceText)
    }

    /** A later read of the T-Union side alone does not turn a Macau Pass card into a T-Union one. */
    @Test fun oneSidedReadingKeepsTheCardsPrimaryApplication() {
        val macau = read("ISO7816", "Macau Pass", 100, records(1..2), aid = "B0C4C3C5CDA8C7AEB0FC", serial = "12ABCDEF")
        val union = read("ISO7816", "China T-Union", 200, records(3..4), aid = "A000000632010105", serial = "3100000000000000001")
        fun saved(snapshot: TransitCardSnapshot) = SavedCardRecord.from(snapshot.copy(applications = listOf(TransitApplication.from(snapshot))))
        val card = mergingBackupCards(listOf(saved(macau)), listOf(saved(union))).first.single()
        assertEquals("Macau Pass", card.cardFamily)
        assertEquals("BALANCE 100", card.balanceText)
        assertEquals(records(1..4).toSet(), card.rawTransactions.toSet())
        assertEquals(Instant.fromEpochSeconds(200), card.scannedAt)
    }
}
