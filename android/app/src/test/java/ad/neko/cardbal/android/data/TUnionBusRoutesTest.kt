package ad.neko.cardbal.android.data

import kotlinx.datetime.Instant
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

/** Invented events; only the route catalog and transaction pipeline are real. */
class TUnionBusRoutesTest {
    private val routes = TUnionBusRoutes { requireNotNull(javaClass.getResourceAsStream("/routes/raw/tunion_bus_routes.tsv")) }
    private val emptyRoutes = TUnionBusRoutes { "".byteInputStream() }
    private val known = StationDatabase.ChineseLocation("Known stop", "test-key", "bus")
    private val terminal = "0000999900000001"
    private val timestamp = "20250102090000"
    private val base = SavedCardRecord(
        id = "test:bus", cardFamily = "China T-Union", technology = "ISO7816", selectedAID = TripReaderBackup.T_UNION_AID,
        identifierLabel = "", identifierValue = "", rawIdentifierValue = "", color = SavedCardColor.Black,
        scannedAt = Instant.parse("2025-01-03T00:00:00Z"),
    )

    private fun decoder(
        catalog: TUnionBusRoutes = routes,
        travel: (String, String, String) -> StationDatabase.ChineseLocation? = { _, _, _ -> null },
        payment: (String) -> StationDatabase.ChineseLocation? = { null },
    ) = TransactionDecoder(ChineseHistoryLocations(
        city = { when (it) { "1610" -> "太原市"; "2900" -> "上海市"; else -> "Other city" } },
        travel = travel, payment = payment, cityUnion = { _, _ -> null }, busRoutes = catalog,
    )) { error("History should not need other Android services") }

    private fun trip(
        code: String = "0012", city: String = "1610", type: String = "06", mode: String = "02",
        device: String = terminal, fare: String = "000000C8", date: String = timestamp,
    ) = type + device + mode + code + "AABBCCDDEE" + fare + "000003E8" + date + city + "00".repeat(14)

    private fun debit(device: String = terminal.takeLast(12), type: String = "06", counter: String = "01") =
        "00" + counter + "000000" + "000000C8" + type + device + timestamp

    private fun app(trips: List<String> = emptyList(), debits: List<String> = emptyList(), cityUnion: Boolean = false): TransitApplication {
        val card = if (cityUnion) base.copy(cardFamily = "City Union", selectedAID = TripReaderBackup.CITY_UNION_AID) else base
        return TransitApplication.fromSaved(card.copy(rawTransitHistory = trips, rawTransactions = debits))
    }

    private val TransitTransaction.route get() = historyPlace as? HistoryPlace.BusRoute

    @Test fun oldFlattenedHistoryReadsLiteralCityAndFirstTwoLocationBytesForEveryBusKind() {
        val decoder = decoder()
        for ((raw, expected) in listOf(
            trip("001B", type = "03").lowercase() to "1",
            trip("0012", type = "04") to "13",
            trip("4247", "2900", "02") to "浦东104",
            trip("1151", "2900", "06") to "国际旅游度假区1",
            trip("1152", "2900", "06") to "国际旅游度假区2",
        )) {
            val card = base.copy(selectedAID = null, rawTransitHistory = listOf(raw))
            val tx = decoder.transactionsFor(Json.decodeFromString<SavedCardRecord>(Json.encodeToString(card))).single()
            val route = requireNotNull(tx.route)
            assertEquals(expected, route.name)
            assertEquals(if (raw.substring(64, 68) == "1610") "太原市" else "上海市", route.city)
            assertEquals(raw.substring(20, 34).uppercase(), route.locationCode)
            assertEquals(raw, tx.rawData)
            assertEquals("${route.city} • Station ${route.locationCode}", tx.location)
        }
    }

    @Test fun invalidLengthHexTypeSubtypeAndOtherFieldsCannotSupplyARoute() {
        val decoder = decoder()
        val raw = trip()
        for (invalid in listOf(
            raw.dropLast(2), raw + "00", raw.dropLast(1), raw + " ", raw.dropLast(1) + "G",
            trip(type = "05"), trip(mode = "01"), trip(mode = "00"), trip(city = "2900"), trip(city = "2000"),
            trip(code = "FFFF", device = "0012000000000000"), trip(code = "FFFF").replace("AABB", "0012"),
        )) {
            assertNull(invalid, routes.lookup(invalid, "太原市"))
            assertTrue(decoder.transactionsFor(base.copy(rawTransitHistory = listOf(invalid))).none { it.route != null })
        }
        val regular = base.copy(rawTransactions = listOf(raw, debit(type = "02"), debit(device = "001200000000")))
        assertTrue(decoder.transactionsFor(regular).none { it.route != null })
    }

    @Test fun theExactApplicationRecordNotTheCoverBrandDeterminesEligibility() {
        val decoder = decoder()
        val tu = app(listOf(trip()))
        val record = tu.records.single()
        val wrongFile = record.copy(sfi = 0x18)
        for (source in listOf(
            app(listOf(trip()), cityUnion = true), tu.copy(selectedAID = TripReaderBackup.CITY_UNION_AID),
            tu.copy(selectedAID = null), tu.copy(cardFamily = "Other China Union"), tu.copy(cardFamily = "City Union"),
            tu.copy(records = listOf(wrongFile)), tu.copy(records = listOf(record.copy(kind = "transaction"))),
        )) {
            val card = base.copy(applications = listOf(source), rawTransitHistory = listOf(trip()))
            assertTrue(decoder.transactionsFor(card).none { it.route != null })
        }
        val mixed = tu.copy(records = listOf(wrongFile, record))
        val transactions = decoder.transactionsFor(base.copy(applications = listOf(mixed), cardFamily = "Other card"))
        assertEquals(2, transactions.size)
        assertNull(transactions.single { it.recordNumber == 1 }.route)
        assertEquals("13", transactions.single { it.recordNumber == 2 }.route?.name)
        val legacyCU = base.copy(selectedAID = TripReaderBackup.CITY_UNION_AID, rawTransitHistory = listOf(trip()))
        assertNull(decoder.transactionsFor(legacyCU).single().route)
        val wrongPayment = app(debits = listOf(debit())).copy(cardFamily = "Other China Union", selectedAID = "ABCD")
        val linked = decoder.transactionsFor(base.withApplications(listOf(wrongPayment, tu))).single()
        assertEquals(debit(), linked.rawData)
        assertNull(linked.route)
    }

    @Test fun resolvedStationOrTerminalWinsAndDoesNotLoadTheCatalog() {
        val unused = TUnionBusRoutes { error("Known stops come first") }
        val card = base.copy(rawTransitHistory = listOf(trip(type = "03")))
        val station = decoder(unused, travel = { city, stop, _ -> known.takeIf { city + stop == "16100012AABBCCDDEE" } })
        val byTerminal = decoder(unused, travel = { _, _, device -> known.copy(key = null).takeIf { device == terminal } })
        for (resolver in listOf(station, byTerminal)) {
            val tx = resolver.transactionsFor(card).single()
            assertNull(tx.route)
            assertEquals(known.name, tx.entryStation)
        }
        val payment = decoder(payment = { known }).transactionsFor(card.copy(rawTransactions = listOf(debit()))).single()
        assertNull(payment.route)
    }

    @Test fun duplicateCatalogKeyFailsClosedAndCatalogIsReadOnce() {
        var reads = 0
        val catalog = TUnionBusRoutes {
            reads++
            "1610\t0012\ta\n1610\t0012\tb\n1610\t0012\tc\n1610\t001B\t1\n".byteInputStream()
        }
        assertNull(catalog.lookup(trip(), "太原市"))
        assertEquals("1", catalog.lookup(trip("001B"), "太原市")?.name)
        assertEquals(1, reads)
    }

    @Test fun sameApplicationPairSurvivesBothPassesWithoutChangingRecordedValuesOrBackups() {
        val rawPayment = debit(device = "888800000002", type = "09")
        val rawTrip = trip(type = "03")
        val saved = base.copy(rawTransactions = listOf(rawPayment), rawTransitHistory = listOf(rawTrip))
        val tu = TransitApplication.fromSaved(saved)
        val combined = saved.withApplications(listOf(tu))
        val backup = Json.encodeToString(combined)
        val decoder = decoder()
        val direct = decoder.transactionsFor(saved, tu).single()
        val tx = decoder.transactionsFor(combined).single()
        assertEquals("13", direct.route?.name)
        assertEquals(direct.route, tx.route)
        assertEquals(tu.id, tx.sourceApplicationID)
        assertEquals(rawPayment, tx.rawData)
        assertEquals("888800000002", tx.terminalID)
        assertEquals(terminal, tx.route?.terminal)
        assertEquals("16100012AABBCCDDEE", StationReports.prefilledStationCode(tx))
        assertEquals(200L, tx.amount)
        assertEquals(1000L, tx.balanceAfter)
        val original = this.decoder(emptyRoutes).transactionsFor(combined).single()
        assertEquals(original, tx)
        assertEquals(original.hashCode(), tx.hashCode())
        assertEquals(Json.encodeToString(original), Json.encodeToString(tx))
        assertEquals(decoder.rawExplanationFor(combined, original), decoder.rawExplanationFor(combined, tx))
        assertEquals(backup, Json.encodeToString(combined))
        assertNull(Json.decodeFromString<TransitTransaction>(Json.encodeToString(tx)).route)
    }

    @Test fun crossApplicationPaymentUsesOnlyTheOneTripChosenByReconciliation() {
        val cu = app(debits = listOf(debit()), cityUnion = true)
        val matching = trip("4247", "2900")
        val other = trip("1151", "2900", device = "0000999900000002")
        val tu = app(listOf(other, matching))
        val card = base.withApplications(listOf(cu, tu))
        val transactions = decoder().transactionsFor(card)
        assertEquals(2, transactions.size)
        val payment = transactions.single { it.rawData == debit() }
        assertEquals(cu.id, payment.sourceApplicationID)
        assertEquals("浦东104", payment.route?.name)
        assertEquals("国际旅游度假区1", transactions.single { it.rawData == other }.route?.name)
        assertEquals(decoder(emptyRoutes).transactionsFor(card), transactions)
    }

    @Test fun noSecondMatchForAmbiguousUnrelatedOrMissingTrips() {
        val decoder = decoder()
        val cu = app(debits = listOf(debit()), cityUnion = true)
        for (trips in listOf(
            emptyList(), listOf(trip(device = "0000999900000002")), listOf(trip(fare = "00000064")),
            listOf(trip(date = "00000000000000")), listOf(trip(), trip("001B")), listOf(trip(mode = "01")),
        )) {
            val card = base.withApplications(listOf(cu, app(trips)))
            assertNull(decoder.transactionsFor(card).single { it.rawData == debit() }.route)
        }
        val ambiguous = app(listOf(trip()), listOf(debit(), debit(counter = "02")))
        val rows = decoder.transactionsFor(base.withApplications(listOf(ambiguous)))
        assertEquals(3, rows.size)
        assertTrue(rows.filter { it.rawData != trip() }.all { it.route == null })
        val zero = app(debits = listOf(debit("0".repeat(12))), cityUnion = true)
        val unrelated = base.withApplications(listOf(zero, app(listOf(trip(device = "0".repeat(16))))))
        assertNull(decoder.transactionsFor(unrelated).single { it.sourceApplicationID == zero.id }.route)
    }

    @Test fun mirroredPaymentsRetainTheExistingWinnerAndItsSingleLinkedRoute() {
        val cu = app(debits = listOf(debit()), cityUnion = true)
        val tu = app(listOf(trip()), listOf(debit(counter = "02")))
        val card = base.withApplications(listOf(cu, tu))
        val tx = decoder().transactionsFor(card).single()
        assertEquals(decoder(emptyRoutes).transactionsFor(card).single(), tx)
        assertEquals(cu.id, tx.sourceApplicationID)
        assertEquals(debit(), tx.rawData)
        assertEquals("13", tx.route?.name)
    }
}
