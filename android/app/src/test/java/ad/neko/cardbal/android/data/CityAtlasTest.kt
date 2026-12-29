package ad.neko.cardbal.android.data

import ad.neko.cardbal.android.util.hexString
import ad.neko.cardbal.android.util.hexToBytes
import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CityAtlasTest {
    private object Lookup : AtlasLookup {
        private val codes = mapOf(
            "jp.felica.station_hex|00102" to "tokyo", "jp.felica.station_hex|00103" to "osaka",
            "cn.tunion.city_code|1000" to "beijing", "cn.city_union.city_code|1000" to "beijing",
            "cn.city_union.city_code|2000" to "shanghai", "cn.tunion.city_code|3000" to "hangzhou",
            "kr.ksx.location|010203040506" to "seoul", "kr.kotris.mode|258" to "busan",
        )
        override fun city(namespace: String, code: String) = codes["$namespace|$code"]
        override fun provinceOnly(code: String) = if (code == "9000") "hebei" else null
        override fun provinceOf(cityId: String) = "$cityId-province"
        override fun terminalCity(terminal: String) = if (terminal == "300000000001") "3000" else null
        override val hongKong = "hong-kong"
        override val ulaanbaatar = "ulaanbaatar"
    }

    private fun card(family: String, transactions: List<String> = emptyList(), transit: List<String> = emptyList(),
        technology: String = "ISO7816", id: String = "card") = SavedCardRecord(
        id = id, cardFamily = family, technology = technology, identifierLabel = "ID", rawIdentifierValue = "1", identifierValue = "1",
        scannedAt = Instant.parse("2026-06-01T00:00:00Z"), color = SavedCardColor.Black,
        rawTransactions = transactions, rawTransitHistory = transit,
    )

    private fun purchase(terminal: String, moment: String = "20260501080000", type: Int = 9) = ByteArray(23).also {
        it[8] = 100
        it[9] = type.toByte()
        terminal.hexToBytes().copyInto(it, 10)
        moment.hexToBytes().copyInto(it, 16)
    }.hexString()

    private fun trip(city: String, moment: String = "20260501080000") = ByteArray(48).also {
        it[20] = 100
        moment.hexToBytes().copyInto(it, 25)
        city.hexToBytes().copyInto(it, 32)
    }.hexString()

    private fun cities(vararg cards: SavedCardRecord, history: List<TransitTransaction> = emptyList()) =
        CityAtlas.evidence(cards.toList(), Lookup) { history }

    @Test fun aPaymentAndItsTripAreOneVisit() {
        val found = cities(card("China T-Union", listOf(purchase("100000000001")), listOf(trip("1000"))))
        assertEquals(1, found.getValue(AtlasLevel.City).getValue("beijing").records.size)
        assertEquals("2026-05-01T00:00:00Z", found.getValue(AtlasLevel.City).getValue("beijing").lastVisited.toString())
        assertEquals(setOf("beijing-province"), found.getValue(AtlasLevel.Province).keys)
    }

    @Test fun aKnownTerminalOverridesTheIssuerPrefix() {
        assertEquals(setOf("hangzhou"), cities(card("China T-Union", listOf(purchase("300000000001")))).getValue(AtlasLevel.City).keys)
    }

    @Test fun topUpsAndLocalPursesAreNotVisits() {
        assertTrue(cities(card("China T-Union", listOf(purchase("100000000001", type = 2)))).getValue(AtlasLevel.City).isEmpty())
        assertTrue(cities(card("Shenzhen Tong", listOf(purchase("100000000001")))).getValue(AtlasLevel.City).isEmpty())
    }

    @Test fun cityUnionUsesItsOwnCityCodes() {
        assertEquals(setOf("shanghai"), cities(card("China City Union", transit = listOf(trip("2000")))).getValue(AtlasLevel.City).keys)
        assertTrue(cities(card("China T-Union", transit = listOf(trip("2000")))).getValue(AtlasLevel.City).isEmpty())
    }

    @Test fun aProvinceCodeDoesNotInventACity() {
        val found = cities(card("China T-Union", transit = listOf(trip("9000"))))
        assertTrue(found.getValue(AtlasLevel.City).isEmpty())
        assertEquals(setOf("hebei"), found.getValue(AtlasLevel.Province).keys)
    }

    @Test fun japaneseTripsVisitBothEnds() {
        val ride = TransitTransaction(type = "Train", rawData = "AA", entryStationCode = "0x0102", exitStationCode = "103")
        val found = cities(card("Suica", technology = "FeliCa"), history = listOf(ride)).getValue(AtlasLevel.City)
        assertEquals(setOf("tokyo", "osaka"), found.keys)
    }

    @Test fun koreanLocationsFallBackToTheMode() {
        fun tap(location: String) = ByteArray(52).also { location.hexToBytes().copyInto(it, 5) }.hexString()
        val found = cities(card("T-money", transit = listOf(tap("010203040506"), tap("FFFFFFFF0102")))).getValue(AtlasLevel.City)
        assertEquals(setOf("seoul", "busan"), found.keys)
    }

    @Test fun octopusPlacesItsCardInHongKongWithoutARecord() {
        val found = cities(card("Octopus", technology = "FeliCa")).getValue(AtlasLevel.City).getValue("hong-kong")
        assertTrue(found.records.isEmpty())
        assertEquals(mapOf("card" to 0), found.cards)
    }

    @Test fun placeNamesFollowTheIPhoneRules() {
        assertEquals("Fukuoka City", CityAtlas.cityName("Fukuoka", "Fukuoka Prefecture", AtlasCountry.Japan))
        assertEquals("Jilin City", CityAtlas.cityName("Jilin", "Jilin Province", AtlasCountry.China))
        assertEquals("Beijing", CityAtlas.cityName("Beijing", "Beijing Municipality", AtlasCountry.China))
        assertEquals("Yokohama", CityAtlas.cityName("Yokohama City", "Kanagawa Prefecture", AtlasCountry.Japan))
        assertNull(AtlasCountry.of("Clipper"))
    }

    @Test fun boundariesBecomeGeoJson() {
        assertEquals("[[[[1,2],[3,4],[1,2]],[[5,6]]],[[[7,8]]]]",
            CityAtlas.multiPolygon("""[{"outer":[[1,2],[3,4],[1,2]],"holes":[[[5,6]]]},{"outer":[[7,8]],"holes":[]}]"""))
    }
}
