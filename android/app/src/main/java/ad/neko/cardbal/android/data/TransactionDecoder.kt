package ad.neko.cardbal.android.data

import android.content.Context
import ad.neko.cardbal.android.R
import ad.neko.cardbal.android.nfc.HanicaCardFormat
import ad.neko.cardbal.android.nfc.JapaneseCardFormats
import ad.neko.cardbal.android.nfc.KoreanCardFormat
import ad.neko.cardbal.android.nfc.ClipperDecoder
import ad.neko.cardbal.android.nfc.ClipperUltralightDecoder
import ad.neko.cardbal.android.nfc.MacauPassDecoder
import ad.neko.cardbal.android.nfc.CharlieCardProtocol
import ad.neko.cardbal.android.nfc.ChineseLocalDecoder
import ad.neko.cardbal.android.nfc.ChineseLocalProtocol
import org.json.JSONObject
import ad.neko.cardbal.android.util.beInt
import ad.neko.cardbal.android.util.hexToBytes
import ad.neko.cardbal.android.util.leInt
import kotlinx.datetime.Instant
import java.time.LocalDateTime
import java.time.ZoneId

private const val KOREAN_RECORD_LENGTH = 52

data class CardMapData(
    val transactions: List<TransitTransaction>,
    val pins: List<StationPoint>,
    val routes: List<StationRoute>,
)

/** Keep the actual history pipeline usable with in-memory lookups as well as Android's catalogs. */
internal class ChineseHistoryLocations(
    val city: (String) -> String?,
    val travel: (String, String, String) -> StationDatabase.ChineseLocation?,
    val payment: (String) -> StationDatabase.ChineseLocation?,
    val cityUnion: (String, Instant?) -> StationDatabase.ChineseLocation?,
    val busRoutes: TUnionBusRoutes,
) {
    constructor(context: Context, db: StationDatabase = StationDatabase.get(context)) : this(
        db::tUnionCityName, db::tUnionTravel, { db.tUnionTerminal("18", it) }, db::cityUnionTerminal,
        TUnionBusRoutes { context.resources.openRawResource(R.raw.tunion_bus_routes) },
    )
}

class TransactionDecoder internal constructor(
    private val chinese: ChineseHistoryLocations,
    private val busResolver: BusResolver? = null,
    context: () -> Context,
) {
    constructor(context: Context) : this(ChineseHistoryLocations(context), BusResolver.get(context), { context })

    private val stationDb by lazy { StationDatabase.get(context()) }
    private val clipperCatalog by lazy { ClipperTransitCatalog.get(context()) }
    private val mapDataCache = object : LinkedHashMap<SavedCardRecord, CardMapData>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SavedCardRecord, CardMapData>?): Boolean = size > 64
    }
    private val modeClasses by lazy {
        val json=JSONObject(context().assets.open("KOTRISTransportModes.json").bufferedReader().use{it.readText()})
        val result=mutableMapOf<Int,String>()
        for(key in listOf("modes","supplementaryModes")) {
            val rows=json.optJSONArray(key) ?: continue
            for(i in 0 until rows.length()) { val row=rows.getJSONObject(i);result[row.getInt("code")]=row.getString("transportClass") }
        }
        result
    }

    fun transactionsFor(card: SavedCardRecord, application: TransitApplication? = null): List<TransitTransaction> {
        if (application==null && !card.applications.isNullOrEmpty()) {
            return ChineseHistoryMerge.reconcile(card.applications.flatMap { app ->
                transactionsFor(card.copy(technology=app.technology,cardFamily=app.cardFamily,applications=null,
                    rawTransactions=app.records.filter{it.kind=="transaction"}.map{it.hex},
                    rawTransitHistory=app.records.filter{it.kind=="transit"}.map{it.hex}),app).map { tx ->
                    // A first-pass purchase can already carry its unique trip; the second pass
                    // may see only the purchase. Preserve its evidence across the source copy.
                    tx.copy(sourceApplicationID = app.id).also { it.historyPlace = tx.historyPlace }
                }
            })
        }
        val records = mergeCardHistory(card.cardFamily, emptyList(), card.rawTransactions)
        // Decoded at most once per call, and only if a T-Union travel fare needs its neighbours.
        val regularBytes = lazy(LazyThreadSafetyMode.NONE) { records.map { it.hexToBytes() } }
        val transitBytes = lazy(LazyThreadSafetyMode.NONE) { card.rawTransitHistory.map { it.hexToBytes() } }
        // Flattened wallets have no record-level SFI. Otherwise require the actual source
        // of each row, never the combined card's brand or AID.
        fun fromUnion(aid: String): Boolean {
            if (card.technology != "ISO7816") return false
            if (application == null) return card.selectedAID == null || card.selectedAID.equals(aid, true)
            return application.technology == card.technology && application.cardFamily == card.cardFamily &&
                application.selectedAID.equals(aid, true)
        }
        val tUnion = (card.cardFamily.equals("China T-Union", true) || card.cardFamily.equals("T-Union", true)) &&
            fromUnion(TripReaderBackup.T_UNION_AID)
        val cityUnion = card.cardFamily.equals("City Union", true) && fromUnion(TripReaderBackup.CITY_UNION_AID)
        val regular = records.mapIndexedNotNull { index, raw ->
            decode(raw, card, records, index, RawHistoryKind.Transactions, relatedContext = emptyList(),
                auxiliary = application?.records.orEmpty(), contextBytes = regularBytes)?.apply {
                if (currencyCode == "CNY" && !tUnion && !cityUnion) historyPlace = HistoryPlace.NoFallback
            }
        }
        val travelRecords = if (tUnion) application?.records?.filter { it.kind == "transit" } else null
        val transit = card.rawTransitHistory.mapIndexedNotNull { index, raw ->
            val source = travelRecords?.getOrNull(index)
            val is1E = tUnion && (application == null || source?.sfi == 0x1e && source.hex == raw)
            decode(raw, card, card.rawTransitHistory, index, RawHistoryKind.Transit, relatedContext = card.rawTransactions,
                auxiliary = application?.records.orEmpty(), contextBytes = transitBytes, busRoutes = if (is1E) chinese.busRoutes else null)?.apply {
                if (currencyCode == "CNY" && !is1E) historyPlace = HistoryPlace.NoFallback
            }
        }
        return ChineseHistoryMerge.reconcile(regular + transit).sortedWith(
            compareByDescending<TransitTransaction> { it.date?.toEpochMilliseconds() ?: Long.MIN_VALUE }
                .thenByDescending { it.recordCounter ?: it.recordNumber?.toLong() ?: Long.MIN_VALUE },
        )
    }

    /** [card] without the record behind one history row. */
    fun removingRecord(card: SavedCardRecord, transaction: TransitTransaction): SavedCardRecord =
        card.removingRecord(transaction) { transactionsFor(it) }

    fun routePointsFor(card: SavedCardRecord): List<StationPoint> {
        return stationPinsFor(card)
    }

    fun stationPinsFor(card: SavedCardRecord): List<StationPoint> {
        return stationPins(card, transactionsFor(card))
    }

    fun routesFor(card: SavedCardRecord): List<StationRoute> {
        return stationRoutes(card, transactionsFor(card))
    }

    fun cachedMapDataFor(card: SavedCardRecord): CardMapData? = synchronized(mapDataCache) { mapDataCache[card] }

    fun mapDataFor(card: SavedCardRecord): CardMapData {
        cachedMapDataFor(card)?.let { return it }
        val transactions = transactionsFor(card)
        val data = CardMapData(transactions, stationPins(card, transactions), stationRoutes(card, transactions))
        synchronized(mapDataCache) { mapDataCache[card] = data }
        return data
    }

    private fun stationPins(card: SavedCardRecord, transactions: List<TransitTransaction>): List<StationPoint> {
        val pins = mutableListOf<StationPoint>()
        for (tx in transactions) {
            val family = familyFor(card, tx)
            if (!shouldMapStationCodes(family, tx)) continue
            val entry = resolvePoint(family, tx.entryStationCode, event = 0)
            val exit = resolvePoint(family, tx.exitStationCode, event = 1)
            if (entry != null) pins.add(entry)
            if (exit != null && exit.code != entry?.code) pins.add(exit)
        }
        return pins.distinctBy { it.code }
    }

    private data class RouteCandidate(
        val transaction: TransitTransaction,
        val family: String,
        val startCode: String,
        val endCode: String,
        val startEvent: Int? = null,
        val endEvent: Int? = null,
    )

    private fun stationRoutes(card: SavedCardRecord, transactions: List<TransitTransaction>): List<StationRoute> {
        return routeCandidates(card, transactions).mapNotNull { candidate ->
            val tx = candidate.transaction
            val entry = resolvePoint(candidate.family, candidate.startCode, candidate.startEvent) ?: return@mapNotNull null
            val exit = resolvePoint(candidate.family, candidate.endCode, candidate.endEvent) ?: return@mapNotNull null
            if (entry.code == exit.code) return@mapNotNull null

            val path = routePath(candidate.family, entry, exit)
            if (path.size < 2) return@mapNotNull null
            StationRoute(
                id = "${tx.rawData ?: tx.recordNumber ?: ""}|${candidate.startCode}|${candidate.endCode}",
                title = "${entry.name} → ${exit.name}",
                points = path,
                rawData = tx.rawData,
            )
        }
    }

    /** The iOS ride-map candidates: mainland and Korean cards record boarding and alighting as separate taps. */
    private fun routeCandidates(card: SavedCardRecord, transactions: List<TransitTransaction>): List<RouteCandidate> = when {
        card.applications?.any { it.isTUnion || it.isCityUnion } == true || isTUnionFamily(card.cardFamily) ->
            tUnionRouteCandidates(card, transactions)
        isKoreanFamily(card.cardFamily) -> koreanRouteCandidates(card, transactions)
        else -> transactions.mapNotNull { tx ->
            val family = familyFor(card, tx)
            if (!shouldMapStationCodes(family, tx) || tx.category in busCategories) return@mapNotNull null
            RouteCandidate(tx, family, tx.entryStationCode ?: return@mapNotNull null, tx.exitStationCode ?: return@mapNotNull null)
        }
    }

    private fun tUnionRouteCandidates(card: SavedCardRecord, transactions: List<TransitTransaction>): List<RouteCandidate> {
        val chronological = transactions.sortedWith(
            compareBy<TransitTransaction> { it.date?.toEpochMilliseconds() ?: Long.MIN_VALUE }
                .thenBy { it.recordCounter ?: it.recordNumber?.toLong() ?: 0L },
        )
        var openEntry: TransitTransaction? = null
        val candidates = mutableListOf<RouteCandidate>()
        for (tx in chronological) {
            when (tx.category) {
                TransactionCategory.trainOn, TransactionCategory.busOn -> openEntry = tx
                TransactionCategory.trainOff, TransactionCategory.busOff -> {
                    val entry = openEntry ?: continue
                    val startCode = entry.entryStationCode ?: continue
                    val endCode = tx.exitStationCode ?: continue
                    if (routeNetwork(card, entry) != routeNetwork(card, tx)) continue
                    candidates += RouteCandidate(tx, familyFor(card, tx), startCode, endCode)
                    openEntry = null
                }
                else -> Unit
            }
        }
        return candidates.reversed()
    }

    private fun koreanRouteCandidates(card: SavedCardRecord, transactions: List<TransitTransaction>): List<RouteCandidate> {
        class Event(val transaction: TransitTransaction, val raw: String, val event: Int, val trip: Int, val location: String, val at: Long)
        val seen = mutableSetOf<String>()
        val events = transactions.mapNotNull { tx ->
            val raw = tx.rawData?.uppercase()?.filter { it in "0123456789ABCDEF" } ?: return@mapNotNull null
            if (!seen.add(raw)) return@mapNotNull null
            val record = raw.hexToBytes().takeIf { it.size >= KOREAN_RECORD_LENGTH } ?: return@mapNotNull null
            val event = record[2].toInt() and 0xFF
            if (event != 0 && event != 1) return@mapNotNull null
            val at = tx.date?.toEpochMilliseconds() ?: return@mapNotNull null
            val location = record.copyOfRange(5, 11).joinToString("") { "%02X".format(it) }
            Event(tx, raw.take(KOREAN_RECORD_LENGTH * 2), event, record[4].toInt() and 0xFF, location, at)
        }.sortedWith(compareBy<Event> { it.at }.thenBy { it.raw })
        val usedAlightings = mutableSetOf<Int>()
        val candidates = mutableListOf<RouteCandidate>()
        for ((index, boarding) in events.withIndex()) {
            if (boarding.event != 0) continue
            for (candidateIndex in index + 1 until events.size) {
                if (candidateIndex in usedAlightings) continue
                val alighting = events[candidateIndex]
                if (alighting.event != 1) continue
                val interval = alighting.at - boarding.at
                if (interval < 0) continue
                if (interval > 8 * 60 * 60 * 1000L) break
                if (alighting.trip != boarding.trip) continue
                usedAlightings += candidateIndex
                candidates += RouteCandidate(alighting.transaction, card.cardFamily, boarding.location, alighting.location, startEvent = 0, endEvent = 1)
                break
            }
        }
        return candidates.reversed()
    }

    /** A combined card's records resolve with their own application, so an Octopus – China T-Union ride maps on the mainland graph. */
    private fun familyFor(card: SavedCardRecord, tx: TransitTransaction): String =
        card.applications?.firstOrNull { it.id == tx.sourceApplicationID }?.cardFamily ?: card.cardFamily

    /** City Union and T-Union stations share the mainland station keys, so as on iPhone a Shanghai ride
     *  can start in one application and end in the other. Other applications pair only with themselves. */
    private fun routeNetwork(card: SavedCardRecord, tx: TransitTransaction): String? {
        val application = card.applications?.firstOrNull { it.id == tx.sourceApplicationID } ?: return tx.sourceApplicationID
        return if (application.isTUnion || application.isCityUnion) "mainland" else application.id
    }

    private fun isTUnionFamily(family: String) = family.lowercase().let { "union" in it || "china" in it }

    private fun isKoreanFamily(family: String) = family.lowercase().let {
        it.contains("t-money") || it.contains("ezl") || it.contains("cashbee") || it in setOf("namane", "moiba", "k-cash")
    }

    private val busCategories = setOf(TransactionCategory.bus, TransactionCategory.busOn, TransactionCategory.busOff)

    private fun shouldMapStationCodes(cardFamily: String, tx: TransitTransaction): Boolean {
        val isTUnion = isTUnionFamily(cardFamily)
        return when (tx.category) {
            TransactionCategory.train, TransactionCategory.trainOn, TransactionCategory.trainOff,
            TransactionCategory.tapOn, TransactionCategory.tapOff, TransactionCategory.ferry -> true
            TransactionCategory.bus, TransactionCategory.busOn, TransactionCategory.busOff -> isTUnion
            else -> false
        }
    }

    fun rawExplanationFor(card: SavedCardRecord, tx: TransitTransaction): RawRecordExplanation? {
        val raw = tx.rawData ?: return null
        val data = raw.hexToBytes()
        if (data.isEmpty()) return null
        val family = card.cardFamily.lowercase()
        return when {
            AdditionalCardHistory.handles(family) -> RawRecordExplanation(
                title = "$family on-card record", summary = "Versioned card-specific record; unverified identifiers are not station locations.",
                values = listOf(RawRecordValue("Currency",tx.currencyCode ?: "Unknown","Original purse units"),RawRecordValue("Record",raw,"Exact persisted envelope")))
            family == "snapper+" || family == "snapper plus" -> RawRecordExplanation(
                title = "Snapper+ raw record",
                summary = "SFI 4 transaction with its original optional SFI 3 companion; operator IDs are not station codes.",
                values = listOf(
                    RawRecordValue("Amount", formatCardMoney(tx.amount, "NZD", 2), "SFI 4 bytes 10–13"),
                    RawRecordValue("Currency", "NZD", "Snapper+ stored-value units are cents"),
                ),
            )
            family == "kmt" || family == "kartu multi trip" -> null
            "waon" in family -> explainWaon(data)
            "nanaco" in family -> explainNanaco(data)
            "edy" in family -> explainEdy(data)
            card.technology == "FeliCa" && tx.category in setOf(TransactionCategory.trainOn, TransactionCategory.trainOff, TransactionCategory.train) -> explainJapaneseTransit(data)
            card.technology == "FeliCa" -> explainJapaneseUse(data)
            card.technology == "ISO7816" -> explainIso(data)
            else -> null
        }
    }

    private fun resolvePoint(cardFamily: String, code: String?, event: Int? = null): StationPoint? {
        val family = cardFamily.lowercase()
        return if (family == "clipper" || family == "clipper ticket") {
            clipperCatalog.point(code)
        } else if (family == "u-money") {
            stationDb.findCatalogStation("mn.ubsmartbus.station_id",code)
        } else if (isKoreanFamily(family)) {
            stationDb.findCatalogStation("kr.ksx.location",code,event)
        } else if (isTUnionFamily(family)) {
            stationDb.findTUnionStation(code)
        } else {
            stationDb.findJapaneseStation(code)
        }
    }

    private fun routePath(cardFamily: String, entry: StationPoint, exit: StationPoint): List<StationPoint> {
        val family = cardFamily.lowercase()
        return when {
            isTUnionFamily(family) -> stationDb.shortestTUnionPath(entry, exit)
            family == "clipper" || family == "clipper ticket" || family == "u-money" || isKoreanFamily(family) -> listOf(entry, exit)
            else -> stationDb.shortestJapanesePath(entry, exit)
        }
    }

    private fun decode(
        raw: String,
        card: SavedCardRecord,
        context: List<String>,
        index: Int,
        kind: RawHistoryKind,
        relatedContext: List<String>,
        auxiliary: List<TransitApplicationRecord> = emptyList(),
        contextBytes: Lazy<List<ByteArray>> = lazy(LazyThreadSafetyMode.NONE) { context.map { it.hexToBytes() } },
        busRoutes: TUnionBusRoutes? = null,
    ): TransitTransaction? {
        val data = raw.hexToBytes()
        if (data.isEmpty() || data.all { it == 0.toByte() }) return null
        val family = card.cardFamily.lowercase()
        return when {
            (family == "clipper" || family == "clipper ticket") && card.technology == "MIFARE Ultralight" ->
                if (kind == RawHistoryKind.Transit && raw in card.rawTransactions) null
                else ClipperUltralightDecoder.decodeTransaction(data, clipperCatalog)
            family == "clipper" && data.size == 33 ->
                if (kind == RawHistoryKind.Transit && raw in card.rawTransactions) null
                else ClipperDecoder.decodeTransaction(data, context.map { it.hexToBytes() }, index, clipperCatalog)
            family == "macau pass" && card.technology == "ISO7816" ->
                if (kind == RawHistoryKind.Transactions) MacauPassDecoder.decodeTransaction(data) else null
            family == "charliecard" && card.technology == "MIFARE Classic" ->
                CharlieCardProtocol.decodeTransaction(data)
            ChineseLocalProtocol.Kind.from(family) != null ->
                if (card.technology == "ISO7816" && kind == RawHistoryKind.Transactions)
                    ChineseLocalDecoder.decodeRecord(data, ChineseLocalProtocol.Kind.from(family)) { stationDb.cityUnionTerminal(it, null) ?: stationDb.lingnanTerminal(it) } else null
            AdditionalCardHistory.handles(family) -> if(kind==RawHistoryKind.Transactions) AdditionalCardHistory.decode(raw,family,context) else null
            family == "snapper+" || family == "snapper plus" ->
                if (card.technology == "ISO7816" && kind == RawHistoryKind.Transactions) decodeSnapperHistory(data, raw) else null
            family == "kmt" || family == "kartu multi trip" -> null
            card.technology == "FeliCa" && family == "ryuto" -> if(kind==RawHistoryKind.Transactions) JapaneseCardFormats.ryuto(data,raw) else null
            card.technology == "FeliCa" && family == "hanica" -> if(kind==RawHistoryKind.Transactions) HanicaCardFormat.transaction(data,raw,context.map { it.hexToBytes() },index) else null
            card.technology == "FeliCa" && family == "okica" -> if(kind==RawHistoryKind.Transactions) JapaneseCardFormats.okica(data,raw,context.getOrNull(index+1)?.hexToBytes())?.let { tx ->
                tx.copy(entryStation=tx.entryStationCode?.let{stationDb.findJapaneseStation(it)?.name} ?: tx.entryStation,
                    exitStation=tx.exitStationCode?.let{stationDb.findJapaneseStation(it)?.name} ?: tx.exitStation)
            } else null
            card.technology == "FeliCa" && "edy" in family -> if(kind==RawHistoryKind.Transactions) JapaneseCardFormats.edy(data,raw) else null
            card.technology == "FeliCa" && "nanaco" in family -> if(kind==RawHistoryKind.Transactions) JapaneseCardFormats.nanaco(data,raw) else null
            card.technology == "FeliCa" && kind == RawHistoryKind.Transit -> decodeJapaneseTransitActivity(data, raw, relatedContext)
            card.technology == "FeliCa" && "octopus" in family -> decodeOctopus(data, raw, context, index)
            card.technology == "FeliCa" && "waon" in family -> decodeWaonHistory(data, raw)
            card.technology == "FeliCa" && data.size >= 16 -> decodeJapaneseUse(data, raw, context, index)
            card.technology == "ISO7816" && "city union" in family -> decodeTUnionPboc(data,raw,index)?.let { tx ->
                val isPurchase=data.size==23 && (data[9]==6.toByte() || data[9]==9.toByte())
                val station=if(isPurchase) chinese.cityUnion(tx.terminalID.orEmpty(),tx.date) else null
                val direction=if(station!=null) ChineseHistoryMerge.cityUnionDirection(data,auxiliary) else null
                val cityName=ChineseCityCodes.cityUnionName(tx.terminalID.orEmpty().take(4))
                val place=station?.name ?: "Terminal ${tx.terminalID.orEmpty()}"
                val bus=station?.type in setOf("BRT","公交","bus")
                val category=when {
                    direction==true -> if(bus) TransactionCategory.busOn else TransactionCategory.trainOn
                    direction==false -> if(bus) TransactionCategory.busOff else TransactionCategory.trainOff
                    station!=null -> if(bus) TransactionCategory.bus else TransactionCategory.train
                    else -> tx.category
                }
                tx.copy(type=if(direction==true) "Entry" else if(direction==false) "Exit" else "City Union ${tx.type}",category=category,
                    location=cityName?.let { "$it • $place" } ?: place,entryStation=station?.name.takeIf{direction==true},exitStation=station?.name.takeIf{direction==false},
                    entryStationCode=station?.key.takeIf{direction==true},exitStationCode=station?.key.takeIf{direction==false}).apply {
                    if (station != null) historyPlace = HistoryPlace.NoFallback
                }
            }
            card.technology == "ISO7816" && ("union" in family || "china" in family) -> decodeTUnion(data, raw, index, kind, contextBytes, busRoutes)
            card.technology == "ISO7816" && (family.contains("t-money") || family.contains("cashbee") || family.contains("ezl") || family=="u-money" || family in setOf("namane","moiba","k-cash","climate card")) -> {
                val mode=if(data.size==52) JapaneseCardFormats.uint(data,9,2).toInt() else null
                val location=if(data.size==52) data.copyOfRange(5,11).joinToString(""){"%02X".format(it)} else null
                val event=if(data.size==52) data[2].toInt() and 255 else null
                val station=if(family=="u-money") null else location?.let{stationDb.locationName("kr.ksx.location",it,event)}
                KoreanCardFormat.decode(data,raw,family,index,card.scannedAt,mode?.let{modeClasses[it]},station,kind==RawHistoryKind.Transit)
            }
            else -> null
        }
    }

    private fun decodeJapaneseUse(data: ByteArray, raw: String, context: List<String>, index: Int): TransitTransaction? {
        if (data.size < 16) return null
        val balance = data.leInt(10, 2).toLong()
        val previousBalance = context.getOrNull(index + 1)?.hexToBytes()?.takeIf { it.size >= 12 }?.leInt(10, 2)
        val diff = previousBalance?.let { balance - it } ?: 0
        val rawDate = data.beInt(4, 2)
        // A record without a real date, such as an uninitialised block, is not shown.
        val date = packedJapaneseDate(rawDate) ?: return null
        val consoleType = data[0].toInt() and 0xff
        val processType = data[1].toInt() and 0xff
        val area = ((data[15].toInt() and 0xff) shr 6) and 0x03
        val entryLow = data.beInt(6, 2)
        val exitLow = data.beInt(8, 2)
        val stationFieldMode = japaneseStationFieldMode(data)
        val entryCode = if (stationFieldMode == JapaneseStationFieldMode.Rail && entryLow != 0) (area shl 16) or entryLow else null
        val exitCode = if (stationFieldMode == JapaneseStationFieldMode.Rail && exitLow != 0) (area shl 16) or exitLow else null
        val entry = entryCode?.let { stationDb.findJapaneseStation("%05X".format(it)) }
        val exit = exitCode?.let { stationDb.findJapaneseStation("%05X".format(it)) }
        val busOperator = if (stationFieldMode == JapaneseStationFieldMode.Bus) busResolver?.resolve(entryLow) else null
        val category = when {
            isJapanesePurchaseLike(consoleType, processType) -> TransactionCategory.purchase
            stationFieldMode == JapaneseStationFieldMode.Bus -> TransactionCategory.bus
            stationFieldMode == JapaneseStationFieldMode.Rail -> TransactionCategory.train
            diff > 0 -> TransactionCategory.topUp
            diff < 0 -> TransactionCategory.payment
            else -> TransactionCategory.unknown
        }
        val terminalName = japaneseTerminalName(consoleType)
        val processName = japaneseProcessName(processType)
        val type = when (category) {
            TransactionCategory.topUp -> "Top-up"
            TransactionCategory.bus -> processName
            TransactionCategory.purchase -> processName
            TransactionCategory.payment -> "Spending"
            else -> processName
        }
        return TransitTransaction(
            date = date,
            amount = kotlin.math.abs(diff),
            terminalID = "$terminalName (0x%02X)".format(consoleType),
            recordNumber = data.beInt(13, 2),
            type = type,
            category = category,
            balanceAfter = balance,
            location = when {
                busOperator != null -> busOperator
                entry != null && exit != null -> "${entry.name} -> ${exit.name}"
                entry != null -> entry.name
                else -> null
            },
            entryStation = busOperator ?: entry?.name,
            exitStation = exit?.name,
            entryStationCode = entryCode?.let { "0x%05X".format(it) },
            exitStationCode = exitCode?.let { "0x%05X".format(it) },
            issuerTimeZone = "Asia/Tokyo",
            rawData = raw,
        )
    }

    private enum class JapaneseStationFieldMode {
        Rail, Bus
    }

    private fun japaneseStationFieldMode(data: ByteArray): JapaneseStationFieldMode? {
        if (data.size < 16) return null
        val consoleType = data[0].toInt() and 0xff
        val processType = data[1].toInt() and 0xff
        if (isJapanesePurchaseLike(consoleType, processType)) return null
        return when {
            processType == 13 || processType == 15 -> JapaneseStationFieldMode.Bus
            processType in japaneseRailProcessTypes -> JapaneseStationFieldMode.Rail
            else -> null
        }
    }

    private fun isJapanesePurchaseLike(consoleType: Int, processType: Int): Boolean {
        return consoleType == 199 || consoleType == 200 || processType in japanesePurchaseProcessTypes
    }

    private fun decodeJapaneseTransitActivity(data: ByteArray, raw: String, relatedContext: List<String>): TransitTransaction? {
        if (data.size < 16) return null
        val activityCode = JapaneseCardFormats.gateEvent(data) ?: return null
        val stationCode = data.beInt(2, 2)
        val deviceNumber = data.beInt(4, 2)
        val rawDate = data.beInt(6, 2)
        val hour = bcd(data[8])
        val minute = bcd(data[9])
        val amount = data.leInt(10, 2).toLong()
        val date = packedJapaneseDate(rawDate, hour, minute) ?: return null
        val inferredStation = inferTransitStation(stationCode, date, relatedContext)
        val resolvedStationCode = inferredStation?.fullCode ?: stationCode
        val station = inferredStation?.station
        val type = when (activityCode) {
            0xA0 -> "Entry"
            0xA2 -> "Discount Entry"
            else -> "Exit"
        }
        val category = if (activityCode == 0x20) TransactionCategory.trainOff else TransactionCategory.trainOn
        return TransitTransaction(
            date = date,
            time = if (hour in 0..23 && minute in 0..59) "%02d:%02d".format(hour, minute) else null,
            amount = amount,
            terminalID = "Gate Device %04d".format(deviceNumber),
            recordNumber = deviceNumber,
            type = type,
            category = category,
            location = station?.name ?: "Station %04X".format(stationCode),
            entryStation = if (category == TransactionCategory.trainOn) station?.name else null,
            exitStation = if (category == TransactionCategory.trainOff) station?.name else null,
            entryStationCode = if (category == TransactionCategory.trainOn && station != null) "0x%05X".format(resolvedStationCode) else null,
            exitStationCode = if (category == TransactionCategory.trainOff && station != null) "0x%05X".format(resolvedStationCode) else null,
            issuerTimeZone = "Asia/Tokyo",
            rawData = raw,
        )
    }

    private fun decodeOctopus(data: ByteArray, raw: String, context: List<String>, index: Int): TransitTransaction? {
        if (data.size < 14) return null
        val balance = JapaneseCardFormats.uint(data,10,4)
        val previous = context.getOrNull(index + 1)?.hexToBytes()?.takeIf { it.size >= 14 }?.let { JapaneseCardFormats.uint(it,10,4) }
        val diff = previous?.let { balance - it } ?: 0
        return TransitTransaction(
            amount = kotlin.math.abs(diff),
            type = if (diff > 0) "Transaction / Top-up" else "Transaction",
            category = if (diff > 0) TransactionCategory.topUp else TransactionCategory.payment,
            balanceAfter = balance,
            currencyCode = "HKD", fractionDigits = 1, issuerTimeZone = "Asia/Hong_Kong",
            rawData = raw,
        )
    }

    private fun decodeWaonHistory(data: ByteArray, raw: String): TransitTransaction? {
        if (data.size < 29) return null
        val sequence = data.leInt(13, 2)
        val type = data[17].toInt() and 0xff
        val packed = data.copyOfRange(18, 29)
        val year = 2005 + readMsbPackedBits(packed, 0, 5)
        val month = readMsbPackedBits(packed, 5, 4)
        val day = readMsbPackedBits(packed, 9, 5)
        val hour = readMsbPackedBits(packed, 14, 5)
        val minute = readMsbPackedBits(packed, 19, 6)
        val balance = readMsbPackedBits(packed, 25, 18).toLong()
        val usageAmount = readMsbPackedBits(packed, 43, 18).toLong()
        val chargeAmount = readMsbPackedBits(packed, 61, 17).toLong()
        val (label, category, amount) = JapaneseCardFormats.waonType(type, usageAmount, chargeAmount)
        return TransitTransaction(
            date = localInstant(year, month, day, hour, minute),
            amount = amount,
            terminalID = formatUtf8OrHex(data.copyOfRange(0, 13)),
            recordNumber = sequence,
            type = label,
            category = category,
            balanceAfter = balance,
            issuerTimeZone = "Asia/Tokyo",
            rawData = raw,
        )
    }

    private fun decodeTUnion(data: ByteArray, raw: String, index: Int, kind: RawHistoryKind, context: Lazy<List<ByteArray>>, busRoutes: TUnionBusRoutes?): TransitTransaction? {
        return if (kind == RawHistoryKind.Transit || data.size >= 48) {
            TUnionTravelRecord.decode(data, raw, index, { context.value }, chinese.city, chinese.travel, busRoutes)
        } else {
            decodeTUnionPboc(data, raw, index)
        }
    }

    private fun decodeTUnionPboc(data: ByteArray, raw: String, index: Int): TransitTransaction? {
        if (data.size < 23) return null
        val amount = JapaneseCardFormats.uint(data,5,4)
        val typeByte = data[9].toInt() and 0xff
        val date = bcdDateTime(data, dateStart = 16, timeStart = 20, zoneId = "Asia/Shanghai")
        val type = tUnionPbocType(typeByte)
        val terminal=data.copyOfRange(10,16).joinToString(""){"%02X".format(it)}
        val station=if(typeByte==6 || typeByte==9) chinese.payment(terminal) else null
        return TransitTransaction(
            date = date,
            time = bcdTime(data, 20),
            amount = amount,
            terminalID = data.copyOfRange(10, 16).joinToString("") { "%02X".format(it) },
            recordNumber = index + 1,
            type = type.label,
            category = type.category,
            currencyCode = "CNY", fractionDigits = 2, issuerTimeZone = "Asia/Shanghai",
            location = station?.name,
            rawData = raw,
        ).apply {
            if (station != null) historyPlace = HistoryPlace.NoFallback
        }
    }

    private fun packedJapaneseDate(rawDate: Int, hour: Int? = null, minute: Int? = null): Instant? {
        val year = 2000 + ((rawDate shr 9) and 0x7f)
        val month = (rawDate shr 5) and 0x0f
        val day = rawDate and 0x1f
        if (month !in 1..12 || day !in 1..31) return null
        val local = runCatching { LocalDateTime.of(year, month, day, hour?.takeIf { it in 0..23 } ?: 0, minute?.takeIf { it in 0..59 } ?: 0) }.getOrNull() ?: return null
        return Instant.fromEpochMilliseconds(local.atZone(ZoneId.of("Asia/Tokyo")).toInstant().toEpochMilli())
    }

    private data class InferredTransitStation(
        val fullCode: Int,
        val station: StationPoint,
    )

    private fun inferTransitStation(code: Int, date: Instant?, relatedContext: List<String>): InferredTransitStation? {
        stationDb.findJapaneseStation("%04X".format(code))?.let { direct ->
            return InferredTransitStation(code, direct)
        }

        var best: Pair<Long, InferredTransitStation>? = null
        for (raw in relatedContext) {
            val block = raw.hexToBytes()
            val candidate = inferCandidateStation(block, targetLowCode = code, targetDate = date) ?: continue
            if (best == null || candidate.first < best!!.first) {
                best = candidate
            }
        }
        return best?.second
    }

    private fun inferCandidateStation(block: ByteArray, targetLowCode: Int, targetDate: Instant?): Pair<Long, InferredTransitStation>? {
        if (block.size < 16) return null
        if (japaneseStationFieldMode(block) != JapaneseStationFieldMode.Rail) return null
        val rawDate = block.beInt(4, 2)
        val candidateDate = packedJapaneseDate(rawDate)
        if (targetDate != null && candidateDate != null) {
            val delta = kotlin.math.abs(candidateDate.toEpochMilliseconds() - targetDate.toEpochMilliseconds())
            if (delta > 3L * 24L * 60L * 60L * 1000L) return null
        }

        val area = ((block[15].toInt() and 0xff) shr 6) and 0x03
        val entryLow = block.beInt(6, 2)
        val exitLow = block.beInt(8, 2)
        if (entryLow != targetLowCode && exitLow != targetLowCode) return null

        val fullCode = (area shl 16) or targetLowCode
        val station = stationDb.findJapaneseStation("%05X".format(fullCode)) ?: return null
        val distance = if (targetDate != null && candidateDate != null) {
            kotlin.math.abs(candidateDate.toEpochMilliseconds() - targetDate.toEpochMilliseconds())
        } else {
            0L
        }
        return distance to InferredTransitStation(fullCode, station)
    }

    private fun bcdDateTime(data: ByteArray, dateStart: Int, timeStart: Int, zoneId: String): Instant? =
        ChineseHistoryMerge.timestamp(data,dateStart,timeStart,zoneId)

    private data class TUnionType(
        val label: String,
        val category: TransactionCategory,
    )

    private fun tUnionPbocType(type: Int): TUnionType = when (type) {
        0x02 -> TUnionType("Top-up", TransactionCategory.topUp)
        0x06 -> TUnionType("Single Purchase", TransactionCategory.purchase)
        0x09 -> TUnionType("Compound Purchase", TransactionCategory.purchase)
        0x04 -> TUnionType("Adjustment", TransactionCategory.adjustment)
        0x05 -> TUnionType("Cash Withdrawal", TransactionCategory.refund)
        else -> TUnionType("Transaction %02X".format(type), TransactionCategory.unknown)
    }

    private fun explainWaon(data: ByteArray): RawRecordExplanation? {
        if (data.size < 29) return null
        val terminal = data.copyOfRange(0, 13)
        val sequence = data.leInt(13, 2)
        val type = data[17].toInt() and 0xff
        val packed = data.copyOfRange(18, 29)
        val year = 2005 + readMsbPackedBits(packed, 0, 5)
        val month = readMsbPackedBits(packed, 5, 4)
        val day = readMsbPackedBits(packed, 9, 5)
        val hour = readMsbPackedBits(packed, 14, 5)
        val minute = readMsbPackedBits(packed, 19, 6)
        val balance = readMsbPackedBits(packed, 25, 18)
        val usageAmount = readMsbPackedBits(packed, 43, 18)
        val chargeAmount = readMsbPackedBits(packed, 61, 17)
        return RawRecordExplanation(
            title = "WAON raw record",
            summary = "WAON history comes from service 680B. Each record is two 16-byte blocks; bytes 18-28 are MSB-first packed fields.",
            values = listOf(
                RawRecordValue("Terminal", formatUtf8OrHex(terminal), terminal.hex(), byteRange = 0..12),
                RawRecordValue("Sequence", sequence.toString(), data.copyOfRange(13, 15).hex(), byteRange = 13..14),
                RawRecordValue("Transaction Type", JapaneseCardFormats.waonTypeName(type), "0x%02X".format(type), byteRange = 17..17),
                RawRecordValue("Packed DateTime", "%04d-%02d-%02d %02d:%02d".format(year, month, day, hour, minute), packed.hex(), byteRange = 18..28),
                RawRecordValue("Balance After", "¥%,d".format(balance), "bits 25-42", byteRange = 21..23, bitRange = 25..42),
                RawRecordValue("Usage Amount", "¥%,d".format(usageAmount), "bits 43-60", byteRange = 23..25, bitRange = 43..60),
                RawRecordValue("Charge Amount", "¥%,d".format(chargeAmount), "bits 61-77", byteRange = 25..27, bitRange = 61..77),
            ),
        )
    }

    private fun explainJapaneseUse(data: ByteArray): RawRecordExplanation? {
        if (data.size < 16) return null
        val rawDate = data.beInt(4, 2)
        val year = 2000 + ((rawDate shr 9) and 0x7f)
        val month = (rawDate shr 5) and 0x0f
        val day = rawDate and 0x1f
        val area = ((data[15].toInt() and 0xff) shr 6) and 0x03
        return RawRecordExplanation(
            title = "Japanese IC raw record",
            summary = "Standard transit history service 090F stores one 16-byte record. Station codes are combined with the area bits in byte 15.",
            values = listOf(
                RawRecordValue("Terminal", "${japaneseTerminalName(data[0].toInt() and 0xff)} (0x%02X)".format(data[0]), data.copyOfRange(0, 1).hex(), byteRange = 0..0),
                RawRecordValue("Process", "${japaneseProcessName(data[1].toInt() and 0xff)} (0x%02X)".format(data[1]), data.copyOfRange(1, 2).hex(), byteRange = 1..1),
                RawRecordValue("Date", "%04d-%02d-%02d".format(year, month, day), data.copyOfRange(4, 6).hex(), byteRange = 4..5),
                RawRecordValue("Entry Code", "0x%05X".format((area shl 16) or data.beInt(6, 2)), data.copyOfRange(6, 8).hex(), byteRange = 6..7),
                RawRecordValue("Exit Code", "0x%05X".format((area shl 16) or data.beInt(8, 2)), data.copyOfRange(8, 10).hex(), byteRange = 8..9),
                RawRecordValue("Balance After", "¥%,d".format(data.leInt(10, 2)), data.copyOfRange(10, 12).hex(), byteRange = 10..11),
                RawRecordValue("Record Number", data.beInt(13, 2).toString(), data.copyOfRange(13, 15).hex(), byteRange = 13..14),
            ),
        )
    }

    private fun explainJapaneseTransit(data: ByteArray): RawRecordExplanation? {
        if (data.size < 16) return null
        return RawRecordExplanation(
            title = "Transit activity raw record",
            summary = "Gate activity services 108F/10CB store station, device, date, BCD time, fare/pass fields, and pass station hints.",
            values = listOf(
                RawRecordValue("Activity", "0x%02X".format(data[0]), data.copyOfRange(0, 1).hex(), byteRange = 0..0),
                RawRecordValue("Subtype", "0x%02X".format(data[1]), data.copyOfRange(1, 2).hex(), byteRange = 1..1),
                RawRecordValue("Station Code", "0x%04X".format(data.beInt(2, 2)), data.copyOfRange(2, 4).hex(), byteRange = 2..3),
                RawRecordValue("Device", data.beInt(4, 2).toString(), data.copyOfRange(4, 6).hex(), byteRange = 4..5),
                RawRecordValue("Date", data.copyOfRange(6, 8).hex(), data.copyOfRange(6, 8).hex(), byteRange = 6..7),
                RawRecordValue("BCD Time", "%02d:%02d".format(bcd(data[8]), bcd(data[9])), data.copyOfRange(8, 10).hex(), byteRange = 8..9),
                RawRecordValue("Amount", "¥%,d".format(data.leInt(10, 2)), data.copyOfRange(10, 12).hex(), byteRange = 10..11),
            ),
        )
    }

    private fun explainEdy(data: ByteArray): RawRecordExplanation? {
        if (data.size < 16) return null
        return RawRecordExplanation(
            title = "Edy raw record",
            summary = "Edy history records store type, sequence, packed elapsed date/time, amount, and balance in a 16-byte block.",
            values = listOf(
                RawRecordValue("Type", "0x%02X".format(data[0]), data.copyOfRange(0, 1).hex(), byteRange = 0..0),
                RawRecordValue("Sequence", data.beInt(2, 2).toString(), data.copyOfRange(2, 4).hex(), byteRange = 2..3),
                RawRecordValue("Packed DateTime", data.beInt(4, 4).toString(), data.copyOfRange(4, 8).hex(), byteRange = 4..7),
                RawRecordValue("Amount", "¥%,d".format(data.beInt(8, 4)), data.copyOfRange(8, 12).hex(), byteRange = 8..11),
                RawRecordValue("Balance After", "¥%,d".format(data.beInt(12, 4)), data.copyOfRange(12, 16).hex(), byteRange = 12..15),
            ),
        )
    }

    private fun explainNanaco(data: ByteArray): RawRecordExplanation? {
        if (data.size < 16) return null
        return RawRecordExplanation(
            title = "nanaco raw record",
            summary = "nanaco history service 564F stores transaction type, amount, balance, packed date/time, and sequence.",
            values = listOf(
                RawRecordValue("Type", "0x%02X".format(data[0]), data.copyOfRange(0, 1).hex(), byteRange = 0..0),
                RawRecordValue("Amount", "¥%,d".format(data.beInt(1, 4)), data.copyOfRange(1, 5).hex(), byteRange = 1..4),
                RawRecordValue("Balance After", "¥%,d".format(data.beInt(5, 4)), data.copyOfRange(5, 9).hex(), byteRange = 5..8),
                RawRecordValue("Packed DateTime", data.beInt(9, 4).toString(), data.copyOfRange(9, 13).hex(), byteRange = 9..12),
                RawRecordValue("Sequence", data.beInt(13, 2).toString(), data.copyOfRange(13, 15).hex(), byteRange = 13..14),
            ),
        )
    }

    private fun explainIso(data: ByteArray): RawRecordExplanation = RawRecordExplanation(
        title = "ISO7816 raw record",
        summary = "This payload is the APDU record body returned by READ RECORD after status word 9000 was removed.",
        values = listOf(
            RawRecordValue("Length", "${data.size} bytes", data.hex(), byteRange = data.indices),
            RawRecordValue("Leading Bytes", data.take(8).toByteArray().hex(), "bytes 0-7", byteRange = 0..minOf(7, data.lastIndex)),
            RawRecordValue("Trailing Bytes", data.takeLast(8).toByteArray().hex(), "last 8 bytes", byteRange = maxOf(0, data.size - 8)..data.lastIndex),
        ),
    )

    private fun readMsbPackedBits(data: ByteArray, offset: Int, length: Int): Int {
        var value = 0
        for (bitIndex in offset until offset + length) {
            val byte = data[bitIndex / 8].toInt() and 0xff
            val bit = (byte shr (7 - (bitIndex % 8))) and 0x01
            value = (value shl 1) or bit
        }
        return value
    }

    private fun localInstant(year: Int, month: Int, day: Int, hour: Int, minute: Int): Instant? {
        if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59) return null
        return Instant.fromEpochMilliseconds(LocalDateTime.of(year, month, day, hour, minute).atZone(ZoneId.of("Asia/Tokyo")).toInstant().toEpochMilli())
    }

    private fun japaneseTerminalName(code: Int): String = when (code) {
        3 -> "Fare Adjustment Machine"
        4 -> "Portable Terminal"
        5 -> "On-board Terminal"
        7, 8, 18 -> "Vending Machine"
        9 -> "Deposit Machine"
        20, 21 -> "Vending Machine etc."
        22 -> "Ticket Gate"
        23 -> "Simplified Ticket Gate"
        24, 25 -> "Counter Terminal"
        26 -> "Gate Terminal"
        27 -> "Mobile Phone"
        28 -> "Transfer Adjustment Machine"
        29 -> "Interconnecting Gate"
        31 -> "Simplified Deposit Machine"
        70, 72 -> "VIEW ALTTE"
        199 -> "Sales Terminal"
        200 -> "Vending Machine"
        else -> "Terminal $code"
    }

    private fun japaneseProcessName(code: Int): String = when (code) {
        1 -> "Fare Payment"
        2 -> "Top-up / Charge"
        3 -> "Magnetic Ticket Purchase"
        4 -> "Fare Adjustment"
        5 -> "Entry Fare Adjustment"
        6 -> "Window Processing"
        7 -> "New Card Issuance"
        8 -> "Window Deduction"
        13, 15 -> "Bus"
        17 -> "Card Re-issuance"
        19 -> "Shinkansen Payment"
        20 -> "Auto-charge (Entry Gate)"
        21 -> "Auto-charge (Exit Gate)"
        31 -> "Bus Charge"
        35 -> "Bus/Tram Special Ticket"
        70 -> "Goods Purchase"
        72 -> "Reward/Points Redemption"
        73 -> "Cash Deposit (POS)"
        74 -> "Transaction Cancellation"
        75 -> "Station Goods Purchase"
        132 -> "Other Co. Adjustment"
        133 -> "Other Co. Entry Adjustment"
        198 -> "Purchase (Cash Combined)"
        203 -> "Purchase (Cash Combined - Inside Gate)"
        else -> "Process $code"
    }

    private companion object {
        val japaneseRailProcessTypes = setOf(1, 4, 5, 19, 132, 133)
        val japanesePurchaseProcessTypes = setOf(70, 72, 73, 74, 75, 198, 203)
    }

    private fun formatUtf8OrHex(data: ByteArray): String = runCatching {
        data.toString(Charsets.UTF_8).trim('\u0000', ' ')
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: data.hex()

    private fun ByteArray.hex(): String = joinToString("") { "%02X".format(it) }
}

internal fun bcd(byte: Byte): Int {
    val value = byte.toInt() and 0xff
    val high = (value shr 4) and 0x0f
    val low = value and 0x0f
    return if (high <= 9 && low <= 9) high * 10 + low else -1
}

internal fun bcdTime(data: ByteArray, start: Int): String? {
    if (data.size < start + 3) return null
    val hour = bcd(data[start])
    val minute = bcd(data[start + 1])
    val second = bcd(data[start + 2])
    if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
    return "%02d:%02d".format(hour, minute)
}

/**
 * This card without the record behind one row of its [history]. A row can stand for several saved
 * records: a payment and its trip, or the same payment in two applications. Removing only the
 * shown one would reveal the others in its place, so they go too.
 */
internal fun SavedCardRecord.removingRecord(
    transaction: TransitTransaction,
    history: (SavedCardRecord) -> List<TransitTransaction>,
): SavedCardRecord {
    val raw = transaction.rawData ?: return this
    fun key(tx: TransitTransaction) = tx.sourceApplicationID to tx.rawData?.uppercase()
    val shown = history(this).mapTo(mutableSetOf(), ::key)
    var result = removingRaw(transaction.sourceApplicationID, raw)
    if (result == this) return this
    while (true) {
        val revealed = history(result).filter { key(it) !in shown && it.date == transaction.date }
        val next = revealed.fold(result) { card, tx -> tx.rawData?.let { card.removingRaw(tx.sourceApplicationID, it) } ?: card }
        if (next == result) return result
        result = next
    }
}

/** Drops the saved records that are [raw], or that history shows as [raw] after normalizing them. */
private fun SavedCardRecord.removingRaw(applicationID: String?, raw: String): SavedCardRecord {
    fun matches(family: String, hex: String) = hex.equals(raw, true) ||
        mergeCardHistory(family, emptyList(), listOf(hex)).singleOrNull().equals(raw, true)
    val apps = applications
    if (apps.isNullOrEmpty()) {
        return copy(
            rawTransactions = rawTransactions.filterNot { matches(cardFamily, it) },
            rawTransitHistory = rawTransitHistory.filterNot { matches(cardFamily, it) },
        )
    }
    val kept = apps.map { app ->
        if (applicationID != null && app.id != applicationID) app
        else app.copy(records = app.records.filterNot { matches(app.cardFamily, it.hex) })
    }
    if (kept == apps) return this
    return copy(
        applications = kept,
        rawTransactions = kept.flatMap { app -> app.records.filter { it.kind == "transaction" }.map { it.hex } },
        rawTransitHistory = kept.flatMap { app -> app.records.filter { it.kind == "transit" }.map { it.hex } },
    )
}
