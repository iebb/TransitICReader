package ad.neko.cardbal.android.data

import ad.neko.cardbal.android.util.hexString
import ad.neko.cardbal.android.util.hexToBytes
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

/** Same vectors as tests/runtime/test_tunion_station_runtime.py on iOS. */
class TUnionTravelRecordTest {
    /** A Dongguan bus trip whose terminal wrote the fare C8000000 little-endian (¥2.00); balance 00001388 is ¥50.00. */
    private val dongguan = "06000041310086165202210501016020" + "09C80000000000138820261205174521" + "602011616020FFFFFFFF008449000100"

    private fun record(fare: String? = null, balance: String? = null, time: String? = null, type: Int? = null, base: String = dongguan): ByteArray =
        base.hexToBytes().also { data ->
            fare?.hexToBytes()?.copyInto(data, 17)
            balance?.hexToBytes()?.copyInto(data, 21)
            time?.hexToBytes()?.copyInto(data, 25)
            type?.let { data[0] = it.toByte() }
        }

    private fun decode(data: ByteArray, context: List<ByteArray> = emptyList()) = TUnionTravelRecord.decode(
        data, data.hexString(), 0, { context },
        cityName = { if (it == "6020") "东莞市" else null },
        station = { _, _, _ -> null },
    )!!

    /** The 14:22 bus exit before the trip and the next day's entry, both at ¥50.00. */
    private val neighbours = listOf(
        record(fare = "00000000", time = "20261205142200", type = 0x04),
        record(fare = "00000000", time = "20261206140200", type = 0x03),
    )

    @Test fun dongguanLittleEndianBusFareDecodesToTwoYuan() {
        for (context in listOf(emptyList(), neighbours, neighbours + record())) {
            val tx = decode(record(), context)
            assertTrue(tx.amountKnown)
            assertEquals(200L, tx.amount)
            assertEquals(5000L, tx.balanceAfter)
            assertEquals("-CN¥2.00", formatTransactionAmount(tx, Locale.US))
            assertEquals("CN¥50.00", formatCardMoney(tx.balanceAfter!!, tx.currencyCode, tx.fractionDigits, Locale.US))
            assertEquals("Bus Trip", tx.type)
            assertEquals(TransactionCategory.bus, tx.category)
            assertEquals("东莞市 • Station 21050101602009", tx.location)
            assertEquals("2026-12-05T09:45:21Z", tx.date.toString())
        }
    }

    @Test fun normalBigEndianFaresAreUnchanged() {
        assertEquals(200L, decode(record(fare = "000000C8")).amount)
        assertEquals(0L, decode(record(fare = "00000000")).amount)
        assertTrue(decode(record(fare = "00000000")).amountKnown)
        // Up to ¥10,000 is read big-endian as before, even when the balance does not match.
        assertEquals(1_000_000L, decode(record(fare = "000F4240")).amount)
        val previous = record(fare = "00000000", balance = "00002710", time = "20261205142200")
        val tx = decode(record(fare = "000000C8"), listOf(previous))
        assertTrue(tx.amountKnown); assertEquals(200L, tx.amount)
    }

    @Test fun normalFaresNeverDecodeTheContext() {
        var calls = 0
        val context = { calls++; listOf(record(fare = "00000000", balance = "00001450", time = "20261205142200")) }
        for (fare in listOf("000000C8", "00000000", "000F4240")) {
            TUnionTravelRecord.decode(record(fare = fare), "", 0, context, { null }, { _, _, _ -> null })
            assertNotNull(TUnionTravelRecord.fareFen(record(fare = fare), context))
        }
        assertEquals(0, calls)
        // Only an impossible big-endian fare asks for its neighbours.
        assertEquals(200L, TUnionTravelRecord.fareFen(record(), context))
        assertEquals(1, calls)
    }

    @Test fun impossibleFareWithoutPlausibleReversalIsUnknown() {
        for (fare in listOf("FFFFFFFF", "000F4241", "A1860100")) {
            val tx = decode(record(fare = fare))
            assertFalse(fare, tx.amountKnown)
            assertEquals(fare, 0L, tx.amount)
            assertEquals(5000L, tx.balanceAfter)
        }
        assertNull(TUnionTravelRecord.fareFen(record(fare = "FFFFFFFF"), balanceBeforeFen = null))
        // ¥1,000 reversed is still a plausible fare.
        assertEquals(100_000L, TUnionTravelRecord.fareFen(record(fare = "A0860100"), balanceBeforeFen = null))
    }

    @Test fun changedBalanceMustEqualTheReversedFare() {
        val matching = record(fare = "00000000", balance = "00001450", time = "20261205142200")
        val mismatching = record(fare = "00000000", balance = "0000157C", time = "20261205142200")
        assertEquals(5200L, TUnionTravelRecord.balanceBeforeFen(record(), listOf(matching)))
        decode(record(), listOf(matching)).let { assertTrue(it.amountKnown); assertEquals(200L, it.amount) }
        decode(record(), listOf(mismatching)).let { assertFalse(it.amountKnown); assertEquals(0L, it.amount) }
        // Only the latest earlier record counts; later and same-time records are ignored.
        val older = record(fare = "00000000", balance = "0000157C", time = "20261204080000")
        val later = record(fare = "00000000", balance = "0000157C", time = "20261206140200")
        decode(record(), listOf(older, matching, later, record(balance = "0000157C"))).let { assertTrue(it.amountKnown); assertEquals(200L, it.amount) }
        // Disagreeing records at the latest earlier time leave the balance before unknown: rule 2 alone decides.
        assertNull(TUnionTravelRecord.balanceBeforeFen(record(), listOf(matching, mismatching)))
        assertEquals(200L, decode(record(), listOf(matching, mismatching)).amount)
        assertNull(TUnionTravelRecord.fareFen(record(), balanceBeforeFen = 5500L))
        assertEquals(200L, TUnionTravelRecord.fareFen(record(), balanceBeforeFen = 5200L))
        assertEquals(200L, TUnionTravelRecord.fareFen(record(), balanceBeforeFen = 5000L))
    }

    @Test fun unknownTravelFareDoesNotJoinAZeroPayment() {
        val trip = decode(record(fare = "FFFFFFFF")).copy(sourceApplicationID = "TU")
        val payment = TransitTransaction(date = trip.date, amount = 0, type = "Payment", category = TransactionCategory.purchase,
            terminalID = "413100861652", rawData = ByteArray(23).also { it[9] = 6 }.hexString(), currencyCode = "CNY",
            fractionDigits = 2, sourceApplicationID = "TU")
        val result = ChineseHistoryMerge.reconcile(listOf(payment, trip))
        assertEquals(2, result.size)
        assertFalse(result.single { it.rawData == trip.rawData }.amountKnown)
    }
}
