package ad.neko.cardbal.android.nfc

import ad.neko.cardbal.android.data.SavedCardColor
import ad.neko.cardbal.android.data.SavedCardRecord
import ad.neko.cardbal.android.data.TransactionDecoder
import ad.neko.cardbal.android.util.hexString
import ad.neko.cardbal.android.util.hexToBytes
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invented card dumps (tests/runtime/fixtures and the JVM tests' vectors, no captures) read by the
 * app's own decoders inside the installed APK, with its bundled station data. Run against the R8
 * build with -Pcardbal.minifiedAndroidTest=true, this proves card reading survives shrinking and
 * obfuscation; only the NFC radio (android.nfc.Tag) is replaced by scripted card replies.
 */
class InstalledDecodersTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val decoder by lazy { TransactionDecoder(context) }
    private val scannedAt = Instant.parse("2026-11-05T12:00:00Z")
    private val octopusPreferences = "r8-test-octopus"

    @After fun removeOctopusPreferences() {
        context.deleteSharedPreferences(octopusPreferences)
    }

    private fun fixture(name: String): JsonObject = Json.parseToJsonElement(
        javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().use { it.readText() }).jsonObject

    private fun card(family: String, technology: String, transactions: List<String> = emptyList(),
                     transit: List<String> = emptyList()) = SavedCardRecord(
        id = "test:r8:$family", cardFamily = family, technology = technology, identifierLabel = "IDm",
        identifierValue = "0000000000000000", rawIdentifierValue = "0000000000000000",
        rawTransactions = transactions, rawTransitHistory = transit, scannedAt = scannedAt, color = SavedCardColor.Black,
    )

    @Test fun suicaFeliCaExchangeAndMainHistory() {
        val idm = "0102030405060708".hexToBytes()
        val balance = "000000000000000000000000E8030000".hexToBytes()
        val commands = mutableListOf<ByteArray>()
        val felica = FeliCaProtocol(idm) { command ->
            commands.add(command)
            when (command[1].toInt()) {
                0 -> byteArrayOf(20, 1, *idm, *ByteArray(8), 0, 3)
                6 -> byteArrayOf(29, 7, *idm, 0, 0, 1, *balance)
                else -> byteArrayOf(2, 0xFF.toByte())
            }
        }
        assertTrue(felica.polling("0003"))
        assertArrayEquals(balance, felica.readWithoutEncryption("8B00", 0))
        assertArrayEquals("060000030100".hexToBytes(), commands.first())
        assertEquals("PASMO", JapanTransitIssuer.brand(List(11) { 0xFFFF }.toMutableList().also { it[2] = 1 }))

        val history = fixture("japanese-main-history.json")
        val blocks = history.getValue("blocks").jsonArray.map { it.jsonPrimitive.content }
        val rows = history.getValue("rows").jsonArray.map { it.jsonObject }
        val shown = decoder.transactionsFor(card("Suica", "FeliCa", transactions = blocks))
        assertEquals(blocks.size, shown.size)
        for ((tx, row) in shown.zip(rows)) {
            assertEquals(row.toString(), row.getValue("label").jsonPrimitive.content, tx.type)
            assertEquals(row.toString(), row.getValue("category").jsonPrimitive.content, tx.category.name)
            assertEquals(row.toString(), row.getValue("amount").jsonPrimitive.long, tx.amount)
            assertEquals(row.toString(), row.getValue("balance").jsonPrimitive.long, tx.balanceAfter)
        }

        val gates = fixture("nimoca-gate-history.json")
        val transit = gates.getValue("transit").jsonArray.map { it.jsonPrimitive.content.hexToBytes() }
        val events = gates.getValue("rows").jsonArray.map { it.jsonObject.getValue("event").jsonPrimitive.int }
        assertEquals(events, transit.mapNotNull { JapaneseCardFormats.gateEvent(it) })
    }

    /** A 48-byte T-Union travel record at a Beijing line 1 station (TransitRouteTest's layout). */
    private fun travelRecord(type: Int, station: String, time: String): String =
        "%02X".format(type) + "0000000000000000" + "00" + station.padEnd(14, '0') +
            "000000C8" + "00000FA0" + "20261105" + time + "1000" + "0".repeat(28)

    @Test fun tUnionCardReadsBalanceHistoryAndStationRoute() {
        val aid = "A000000632010105"
        val metadata = ByteArray(30).also { it[2] = 0x10; it[3] = 0x00 }
        val records = listOf(travelRecord(0x04, "01000A", "083000"), travelRecord(0x03, "010006", "080000"))
        val exchange: (ByteArray) -> ByteArray = { command ->
            val hex = command.hexString().uppercase()
            when {
                command.contentEquals(Iso7816Protocol.selectCommand(aid)) -> "9000".hexToBytes()
                hex == "805C000204" -> "000030399000".hexToBytes()
                hex == "00B095001E" -> metadata + "9000".hexToBytes()
                hex.startsWith("00B2") && hex.substring(6, 8) == "F4" ->
                    records.getOrNull(command[2] - 1)?.let { (it + "9000").hexToBytes() } ?: "6A83".hexToBytes()
                else -> "6A83".hexToBytes()
            }
        }
        val selection = Iso7816Protocol.select(aid, exchange)!!
        val snapshot = Iso7816Decoder().readApplication("04A1B2C3", selection, scannedAt, exchange)!!
        assertEquals("China T-Union", snapshot.cardFamily)
        assertNotNull(snapshot.balanceText)
        assertTrue(snapshot.balanceText!!, snapshot.balanceText!!.contains("123.45"))
        assertEquals(records, snapshot.rawTransitHistory.map { it.uppercase() })

        val saved = SavedCardRecord.from(snapshot)
        val routes = decoder.routesFor(saved)
        assertEquals(1, routes.size)
        val names = routes.single().points.map { it.name }
        assertEquals("八宝山", names.first())
        assertTrue(names.toString(), "玉泉路" in names && "五棵松" in names)
    }

    @Test fun tMoneyCardReadsBalanceAndKoreanRecords() {
        val aid = "D4100000030001"
        val compact = "0100000004D2FFFFFFFF00000127"
        val ride = ByteArray(52).also { it[2] = 1; it[5] = 1; it[22] = 0x05; it[23] = 0xDC.toByte() }.hexString().uppercase()
        val exchange: (ByteArray) -> ByteArray = { command ->
            val hex = command.hexString().uppercase()
            when {
                command.contentEquals(Iso7816Protocol.selectCommand(aid)) -> "9000".hexToBytes()
                hex == "904C000004" -> "000027109000".hexToBytes()
                hex == "00B2011C00" -> (ride + "9000").hexToBytes()
                hex == "00B2012400" -> (compact + "9000").hexToBytes()
                else -> "6A83".hexToBytes()
            }
        }
        val selection = Iso7816Protocol.select(aid, exchange)!!
        assertEquals("T-money", selection.application.family)
        val snapshot = Iso7816Decoder().readApplication("01020304", selection, scannedAt, exchange)!!
        assertEquals("T-money", snapshot.cardFamily)
        assertTrue(snapshot.balanceText!!, snapshot.balanceText!!.contains("10,000"))
        assertEquals(listOf(ride), snapshot.rawTransitHistory.map { it.uppercase() })
        assertEquals(listOf(compact), snapshot.rawTransactions.map { it.uppercase() })

        val shown = decoder.transactionsFor(SavedCardRecord.from(snapshot))
        assertTrue(shown.toString(), shown.any { it.amount == -295L && it.balanceAfter == 1234L })
        assertTrue(shown.toString(), shown.any { it.amount == -1500L && it.type == "Tap-off" })
    }

    @Test fun octopusEnquiryFramesCalibrationAndSavedOffset() {
        val octopus = fixture("octopus-online.json")
        val frames = octopus.getValue("frames").jsonArray.map { it.jsonPrimitive.content.hexToBytes() }
        assertEquals(octopus.getValue("device_info").jsonPrimitive.content, OctopusOcap.deviceInfo().hexString().lowercase())
        assertTrue(frames.all { OctopusOcap.parse(it).isNotEmpty() })
        val result = octopus.getValue("result").toString().toByteArray()
        val calibrated = OctopusCardMetadata.calibrated(result, 900, setOf(0x10, 0x12, 0x14))!!
        assertEquals(350, calibrated.offset)
        assertEquals("123456789", calibrated.cardNumber)

        // The purse holds raw 900; with the saved offset 350 the card shows HK$55.0, offline.
        val store = OctopusMetadataStore(context.getSharedPreferences(octopusPreferences, Context.MODE_PRIVATE))
        val idm = "E102030405060708".hexToBytes()
        store.save(idm.hexString(), calibrated)
        val block = byteArrayOf(0, 0, 3, 0x84.toByte()) + ByteArray(12)
        val felica = FeliCaProtocol(idm) { request ->
            when {
                request.size == 6 && request[1] == 0.toByte() -> byteArrayOf(20, 1) + idm + ByteArray(8) + byteArrayOf(0x80.toByte(), 8)
                request[1] == 0x0C.toByte() -> byteArrayOf(13, 0x0D) + idm + byteArrayOf(1, 0x80.toByte(), 8)
                else -> byteArrayOf(2, 0xFF.toByte())
            }
        }
        assertTrue(felica.polling("8008"))
        val snapshot = OctopusOnlineDecoder.decode(felica, block, scannedAt, store, null)
        assertEquals("Octopus", snapshot.cardFamily)
        assertTrue(snapshot.balanceText!!, snapshot.balanceText!!.contains("55"))
        assertEquals("123456789", snapshot.realSerialNumber)
        assertNull(snapshot.rawSections.flatMap { it.fields }.firstOrNull { it.title == "Online Enquiry" })
    }
}
