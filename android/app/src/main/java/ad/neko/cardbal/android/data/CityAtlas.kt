package ad.neko.cardbal.android.data

import ad.neko.cardbal.android.nfc.KoreanCardFormat
import ad.neko.cardbal.android.util.hexString
import ad.neko.cardbal.android.util.hexToBytes
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.util.Locale
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

enum class AtlasCountry(val code: String, val title: String, val color: Long, private val languages: Set<String>) {
    China("CN", "China", 0xFFFF6140, setOf("zh")),
    Japan("JP", "Japan", 0xFF1FA2E0, setOf("ja", "zh")),
    Korea("KR", "South Korea", 0xFF8B72F0, setOf("ko")),
    Mongolia("MN", "Mongolia", 0xFFE0992A, setOf("mn"));

    /** Whether readers of [locale] know this country's places by their native names. */
    fun usesNativeNames(locale: Locale) = locale.language in languages

    companion object {
        private val japanese = setOf(
            "suica", "pasmo", "icoca", "manaca", "sugoca", "hayakaken", "kitaca", "nimoca", "toica", "pitapa", "okica",
            "edy", "rakuten edy", "waon", "nanaco", "japan transit ic",
            "ayuca", "ci-ca", "desuca / ic e-card", "ex-ic", "fcf", "felica lite", "hanica", "hareca", "himawari bus", "ica",
            "icsca", "iruca", "itappy", "kitami bus / luluca", "kumamoto ic", "nagasaki smart", "nicepass", "nicopa", "noruca",
            "ntasu t-card", "ohmi railway bus", "paspy", "passca / ecomyca", "quicpay", "randen", "rapica", "ryuto", "sapica",
            "univ coop",
        )
        private val korean = setOf("t-money", "tmoney", "ezl", "cashbee", "namane", "climate card", "moiba", "k-cash", "kcash")
        private val chinese = setOf("octopus", "macau pass") + CityAtlas.localPurses

        /** The country whose map a card family opens, as on iPhone. */
        fun of(family: String): AtlasCountry? {
            val name = family.trim().lowercase()
            return when {
                name in japanese || listOf("suica", "pasmo", "icoca", "rakuten edy", "waon", "nanaco", "okica").any(name::startsWith) ||
                    name.endsWith("transit ic") -> Japan
                name.startsWith("u-money") || name.startsWith("umoney") -> Mongolia
                name in korean || listOf("t-money", "ezl", "cashbee", "namane", "climate").any(name::startsWith) -> Korea
                name in chinese || name.startsWith("octopus") || name.startsWith("china") || "t-union" in name || "city union" in name -> China
                else -> null
            }
        }
    }
}

enum class AtlasLevel(val title: String) { Province("Province"), City("City") }

/** What the records say about one place, before its name and shape are looked up. */
internal class AtlasEvidence {
    val records = mutableSetOf<String>()
    val cards = linkedMapOf<String, Int>()
    var lastVisited: Instant? = null
        private set
    private val seen = mutableSetOf<String>()

    fun add(evidence: String, cardId: String, date: Instant?, countsAsRecord: Boolean) {
        if (!seen.add(evidence)) return
        cards[cardId] = (cards[cardId] ?: 0) + if (countsAsRecord) 1 else 0
        if (countsAsRecord) records.add(evidence)
        if (date != null && lastVisited.let { it == null || date > it }) lastVisited = date
    }
}

/** The catalog lookups the resolver needs, so its rules can be tested without a database. */
internal interface AtlasLookup {
    fun city(namespace: String, code: String): String?
    fun provinceOnly(code: String): String?
    fun provinceOf(cityId: String): String?
    /** The city code of a T-Union payment terminal, if exactly one terminal has this ID. */
    fun terminalCity(terminal: String): String?
    val hongKong: String?
    val ulaanbaatar: String?
}

data class AtlasVisit(
    val id: String,
    val country: AtlasCountry,
    val name: String,
    val alternateName: String?,
    /** West, south, east, north. */
    val bounds: List<Double>,
    /** The place's shape as GeoJSON MultiPolygon coordinates. */
    val coordinates: String,
    val records: Set<String>,
    /** Card IDs with the number of records each has here, most first. */
    val cards: List<Pair<String, Int>>,
    val lastVisited: Instant?,
)

/** Boundary lines of one country, as GeoJSON MultiLineString coordinates. */
class AtlasLines(val country: AtlasCountry, val coordinates: String)

class AtlasData(
    val countries: List<AtlasCountry>,
    val visits: Map<AtlasLevel, List<AtlasVisit>>,
    val lines: Map<AtlasLevel, List<AtlasLines>>,
)

/**
 * The cities and provinces a wallet's records place someone in, following the iPhone app's rules:
 * only codes that identify a city count, and an issuer alone is never a visit.
 */
object CityAtlas {
    /** Their terminals do not carry T-Union city codes. */
    internal val localPurses = setOf(
        "天府通", "tianfu tong", "tianfutong", "shenzhen tong", "wuhan tong", "beijing yikatong", "lingnan pass", "suzhou citizen card",
        "mainland transit card",
    )
    private val japaneseSystems = setOf("0003", "80DE", "8592", "865E")
    private val sameNameChinesePlaces = setOf("beijing", "chongqing", "hong kong", "macau", "shanghai", "tianjin")

    /** One application of a card, or the whole card when its applications are not saved apart. */
    private class Source(val id: String?, val family: String, val technology: String, val systemCode: String?,
        val transactions: List<String>, val transit: List<String>)

    private fun sources(card: SavedCardRecord): List<Source> {
        val apps = card.applications.orEmpty()
        if (apps.size < 2) return listOf(Source(null, card.cardFamily, card.technology, card.systemCode, card.rawTransactions, card.rawTransitHistory))
        return apps.map { app ->
            Source(app.id, app.cardFamily, app.technology, app.systemCode,
                app.records.filter { it.kind == "transaction" }.map { it.hex }, app.records.filter { it.kind == "transit" }.map { it.hex })
        }
    }

    fun countries(cards: List<SavedCardRecord>): List<AtlasCountry> =
        cards.flatMap(::sources).mapNotNull { AtlasCountry.of(it.family) }.distinct().sorted()

    internal fun evidence(
        cards: List<SavedCardRecord>,
        lookup: AtlasLookup,
        history: (SavedCardRecord) -> List<TransitTransaction>,
    ): Map<AtlasLevel, Map<String, AtlasEvidence>> {
        val cities = linkedMapOf<String, AtlasEvidence>()
        val provinces = linkedMapOf<String, AtlasEvidence>()
        fun addCity(id: String, evidence: String, card: SavedCardRecord, date: Instant?, countsAsRecord: Boolean = true) {
            cities.getOrPut(id, ::AtlasEvidence).add(evidence, card.id, date, countsAsRecord)
            lookup.provinceOf(id)?.let { provinces.getOrPut(it, ::AtlasEvidence).add(evidence, card.id, date, countsAsRecord) }
        }
        fun addChineseCity(code: String, cityUnion: Boolean, card: SavedCardRecord, moment: String, amount: String, date: Instant?) {
            if (!cityUnion) lookup.provinceOnly(code)?.let { province ->
                provinces.getOrPut(province, ::AtlasEvidence).add("${card.id}|china|$code|$moment|$amount", card.id, date, true)
                return
            }
            val city = if (cityUnion) lookup.city("cn.city_union.city_code", code)
                else lookup.city("cn.tunion.city_alias", code) ?: lookup.city("cn.tunion.city_code", code)
            // Keyed by place, so a ride both City Union and T-Union recorded counts once.
            if (city != null) addCity(city, "${card.id}|china|$city|$moment|$amount", card, date)
        }

        for (card in cards) for (source in sources(card)) {
            val family = source.family.trim().lowercase()
            val country = AtlasCountry.of(family)
            val cityUnion = "city union" in family
            if (country == AtlasCountry.Japan || source.technology.equals("FeliCa", true) && source.systemCode?.uppercase() in japaneseSystems) {
                for (tx in history(card)) {
                    if (source.id != null && tx.sourceApplicationID != source.id) continue
                    val record = tx.rawData?.uppercase() ?: "${tx.date}|${tx.recordNumber}|${tx.type}"
                    listOfNotNull(tx.entryStationCode, tx.exitStationCode)
                        .mapNotNull { lookup.city("jp.felica.station_hex", japaneseStationCode(it)) }
                        .distinct().forEach { addCity(it, "${card.id}|$record", card, tx.date) }
                }
            }
            if (family.startsWith("octopus")) lookup.hongKong?.let { addCity(it, "${card.id}|octopus-card", card, null, false) }
            if (country == AtlasCountry.Mongolia) lookup.ulaanbaatar?.let { addCity(it, "${card.id}|umoney-card", card, null, false) }
            if (country == AtlasCountry.China && family !in localPurses && !family.startsWith("octopus") && family != "macau pass") {
                for (raw in source.transit.map(String::uppercase).distinct()) {
                    val data = raw.hexToBytes()
                    if (data.size < 48) continue
                    addChineseCity(data.hex(32, 34), cityUnion, card, data.hex(25, 32), data.hex(17, 21),
                        ChineseHistoryMerge.timestamp(data, 25, 29, "Asia/Shanghai"))
                }
                for (raw in source.transactions.map(String::uppercase).distinct()) {
                    val data = raw.hexToBytes()
                    if (data.size < 23 || data[9] != 6.toByte() && data[9] != 9.toByte()) continue
                    val terminal = data.hex(10, 16)
                    val code = (if (cityUnion) null else lookup.terminalCity(terminal)) ?: terminal.take(4)
                    addChineseCity(code, cityUnion, card, data.hex(16, 23), data.hex(5, 9),
                        ChineseHistoryMerge.timestamp(data, 16, 20, "Asia/Shanghai"))
                }
            }
            if (country == AtlasCountry.Korea) {
                for (raw in source.transit.map(String::uppercase).distinct()) {
                    val data = raw.hexToBytes()
                    if (data.size != 52 || data[2] !in 0..1) continue
                    val mode = (data[9].toInt() and 255 shl 8) or (data[10].toInt() and 255)
                    val city = lookup.city("kr.ksx.location", data.hex(5, 11)) ?: lookup.city("kr.kotris.mode", mode.toString()) ?: continue
                    addCity(city, "${card.id}|$raw", card, KoreanCardFormat.transitTimestamp(data, "Asia/Seoul", card.scannedAt))
                }
            }
        }
        return mapOf(AtlasLevel.City to cities, AtlasLevel.Province to provinces)
    }

    private fun ByteArray.hex(from: Int, to: Int) = copyOfRange(from, to).hexString()

    internal fun japaneseStationCode(code: String): String =
        code.uppercase().removePrefix("0X").filter { it in "0123456789ABCDEF" }.padStart(5, '0')

    /** "Fukuoka" the city beside "Fukuoka" the prefecture reads "Fukuoka City"; Beijing stays Beijing. */
    internal fun cityName(name: String, province: String?, country: AtlasCountry): String {
        val city = name.removeSuffixIgnoringCase(" City")
        val sameName = province != null && city.equals(provinceName(province), true)
        val qualified = sameName && (country == AtlasCountry.Japan || country == AtlasCountry.China && city.lowercase() !in sameNameChinesePlaces)
        return if (qualified) "$city City" else city
    }

    internal fun provinceName(name: String): String =
        listOf(" Special Administrative Region", " Autonomous Region", " Municipality", " Prefecture", " Province")
            .firstOrNull { name.endsWith(it, true) }?.let { name.removeSuffixIgnoringCase(it) } ?: name

    private fun String.removeSuffixIgnoringCase(suffix: String) = if (endsWith(suffix, true)) dropLast(suffix.length).trim() else this

    /** Reads the bundled catalog and decodes every card's history: call it off the main thread. */
    fun load(context: Context, cards: List<SavedCardRecord>, decoder: TransactionDecoder): AtlasData {
        val countries = countries(cards)
        if (countries.isEmpty()) return AtlasData(emptyList(), emptyMap(), emptyMap())
        val db = StationDatabase.get(context).catalog
        val evidence = evidence(cards, CatalogLookup(db)) { decoder.mapDataFor(it).transactions }
        val locale = context.resources.configuration.locales[0]
        return AtlasData(
            countries = countries,
            visits = AtlasLevel.entries.associateWith { level -> visits(db, level, evidence.getValue(level), countries, locale) },
            lines = AtlasLevel.entries.associateWith { level -> lines(db, level, countries) },
        )
    }

    private fun visits(db: SQLiteDatabase, level: AtlasLevel, evidence: Map<String, AtlasEvidence>,
        countries: List<AtlasCountry>, locale: Locale): List<AtlasVisit> = evidence.mapNotNull { (id, found) ->
        val sql = if (level == AtlasLevel.City) "SELECT c.*, p.name AS province_name FROM cities c LEFT JOIN provinces p ON p.id=c.province_id WHERE c.id=?"
            else "SELECT p.*, NULL AS province_name FROM provinces p WHERE p.id=?"
        db.rawQuery(sql, arrayOf(id)).use { row ->
            if (!row.moveToFirst()) return@mapNotNull null
            fun text(column: String) = row.getString(row.getColumnIndexOrThrow(column))?.trim()?.takeIf { it.isNotEmpty() && !it.equals("none", true) }
            val country = countries.firstOrNull { it.code == text("country_code") } ?: return@mapNotNull null
            val native = text("native_name")
            val english = text("name")?.let {
                if (level == AtlasLevel.City) cityName(it, text("province_name"), country) else provinceName(it)
            }
            val name = (if (country.usesNativeNames(locale)) native ?: english else english ?: native) ?: return@mapNotNull null
            AtlasVisit(
                id = id, country = country, name = name,
                alternateName = listOfNotNull(native, english).firstOrNull { it != name },
                bounds = listOf("bbox_min_longitude", "bbox_min_latitude", "bbox_max_longitude", "bbox_max_latitude")
                    .map { row.getDouble(row.getColumnIndexOrThrow(it)) },
                coordinates = multiPolygon(text("components_json") ?: return@mapNotNull null),
                records = found.records,
                cards = found.cards.toList().sortedByDescending { it.second },
                lastVisited = found.lastVisited,
            )
        }
    }.sortedWith(compareByDescending<AtlasVisit> { it.records.size }.thenBy { it.name })

    /** The catalog's `[{"outer": ring, "holes": [ring]}]` as GeoJSON MultiPolygon coordinates. */
    internal fun multiPolygon(components: String): String = JsonArray(
        Json.parseToJsonElement(components).jsonArray.map { component ->
            JsonArray(listOf(component.jsonObject.getValue("outer")) + component.jsonObject["holes"]?.jsonArray.orEmpty())
        },
    ).toString()

    private fun lines(db: SQLiteDatabase, level: AtlasLevel, countries: List<AtlasCountry>): List<AtlasLines> = buildList {
        for (country in countries) {
            db.rawQuery("SELECT lines_json FROM reference_line_batches WHERE boundary_level=? AND country_code=? ORDER BY bucket",
                arrayOf(level.name.lowercase(), country.code)).use { while (it.moveToNext()) add(AtlasLines(country, it.getString(0))) }
        }
    }

    private class CatalogLookup(private val db: SQLiteDatabase) : AtlasLookup {
        private val cities = HashMap<Pair<String, String>, String?>()
        private val parents = HashMap<String, String?>()
        private val terminals = HashMap<String, String?>()

        private fun rows(sql: String, vararg arguments: String): List<String> = db.rawQuery(sql, arguments).use { row ->
            buildList { while (row.moveToNext()) row.getString(0)?.let(::add) }
        }

        override fun city(namespace: String, code: String) = cities.getOrPut(namespace to code) {
            rows("SELECT city_id FROM city_identifiers WHERE namespace=? AND code=?", namespace, code).firstOrNull()
        }
        override fun provinceOnly(code: String) =
            rows("SELECT province_id FROM province_identifiers WHERE namespace='cn.tunion.province_only_city_code' AND code=?", code).firstOrNull()
        override fun provinceOf(cityId: String) = parents.getOrPut(cityId) {
            rows("SELECT province_id FROM cities WHERE id=?", cityId).firstOrNull()
        }
        override fun terminalCity(terminal: String) = terminals.getOrPut(terminal) {
            rows("SELECT city_id FROM tunion_terminal_stations WHERE record_kind='18' AND terminal_code=?", terminal).singleOrNull()
        }
        override val hongKong by lazy { rows("SELECT id FROM cities WHERE country_code='CN' AND name='Hong Kong' COLLATE NOCASE").firstOrNull() }
        override val ulaanbaatar by lazy { rows("SELECT id FROM cities WHERE country_code='MN' AND name='Ulaanbaatar' COLLATE NOCASE").firstOrNull() }
    }
}
