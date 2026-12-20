package ad.neko.cardbal.android.data

/**
 * T-Union travel records (SFI 0x1E, 48 bytes). Matches iOS `TUnionDecoder.decodeTravelRecord`
 * and `TUnionTravelFare` in TUnionDecoder.swift.
 *
 * Bytes 17–20 are the fare in fen, big-endian, like the balance in bytes 21–24. Some terminals
 * (Dongguan buses) write the fare little-endian: C8000000 is ¥2.00, not ¥33,554,432.00.
 * Only these travel records are corrected; PBOC records (SFI 0x18) are unchanged.
 */
internal object TUnionTravelRecord {
    /**
     * A big-endian fare above [impossibleAboveFen] cannot be one transit fare. Its byte-reversed
     * value is used only when it is within 1..[reversedMaxFen]. Keep identical to iOS
     * `TUnionTravelFare.limits`.
     */
    data class FareLimits(val impossibleAboveFen: Long, val reversedMaxFen: Long)

    /** ¥10,000 and ¥1,000. */
    val FARE_LIMITS = FareLimits(impossibleAboveFen = 1_000_000L, reversedMaxFen = 100_000L)

    /**
     * The fare in fen, or null when it is unknown. [balanceBeforeFen] is the balance after the
     * previous travel record; when it differs from this record's balance, a reversed fare must
     * equal the drop.
     */
    fun fareFen(data: ByteArray, balanceBeforeFen: Long?): Long? = resolveFare(data) { balanceBeforeFen }

    /**
     * The fare in fen using the other travel records of the same card as context. [context] is
     * only called for an impossible big-endian fare; normal fares never decode it.
     */
    fun fareFen(data: ByteArray, context: () -> List<ByteArray>): Long? = resolveFare(data) { balanceBeforeFen(data, context()) }

    private fun resolveFare(data: ByteArray, balanceBefore: () -> Long?): Long? {
        if (data.size < 25) return null
        val bigEndian = uint(data, 17, little = false)
        if (bigEndian <= FARE_LIMITS.impossibleAboveFen) return bigEndian
        val reversed = uint(data, 17, little = true)
        if (reversed !in 1..FARE_LIMITS.reversedMaxFen) return null
        val before = balanceBefore() ?: return reversed
        val after = uint(data, 21, little = false)
        if (before == after) return reversed
        return reversed.takeIf { before - after == it }
    }

    /**
     * The balance after the latest travel record dated strictly before [record], or null when
     * there is none or records at that time disagree. Records at the same time are not used.
     */
    fun balanceBeforeFen(record: ByteArray, context: List<ByteArray>): Long? {
        val time = timestamp(record) ?: return null
        var latest: String? = null
        val balances = mutableSetOf<Long>()
        for (other in context) {
            if (other.size < 48) continue
            val at = timestamp(other) ?: continue
            if (at >= time) continue
            val current = latest
            if (current == null || at > current) {
                latest = at
                balances.clear()
            }
            if (at == latest) balances += uint(other, 21, little = false)
        }
        return balances.singleOrNull()
    }

    fun decode(
        data: ByteArray,
        raw: String,
        index: Int,
        context: () -> List<ByteArray>,
        cityName: (String) -> String?,
        station: (city: String, station: String, terminal: String) -> StationDatabase.ChineseLocation?,
        busRoutes: TUnionBusRoutes? = null,
    ): TransitTransaction? {
        if (data.size < 48) return null
        val typeByte = data[0].toInt() and 0xff
        val subType = data[9].toInt() and 0xff
        val stationId = data.copyOfRange(10, 17).joinToString("") { "%02X".format(it) }
        val fare = fareFen(data, context)
        val balance = uint(data, 21, little = false)
        val cityId = data.copyOfRange(32, 34).joinToString("") { "%02X".format(it) }
        val terminalId = data.copyOfRange(1, 9).joinToString("") { "%02X".format(it) }
        val resolved = station(cityId, stationId, terminalId)
        val city = cityName(cityId)
        val travelType = travelType(typeByte, subType)
        val stationLabel = resolved?.name ?: if (cityId == "5840") "Terminal $terminalId" else "Station $stationId"
        val unresolvedCode = if (cityId == "5840") "TU:5840:1E:$terminalId" else cityId + stationId
        return TransitTransaction(
            date = ChineseHistoryMerge.timestamp(data, dateStart = 25, timeStart = 29, zone = "Asia/Shanghai"),
            time = bcdTime(data, 29),
            amount = fare ?: 0L,
            terminalID = terminalId,
            recordNumber = index + 1,
            type = travelType.label,
            category = travelType.category,
            balanceAfter = balance,
            location = "${city ?: "City $cityId"} • $stationLabel",
            entryStation = if (travelType.isEntry) stationLabel else null,
            exitStation = if (travelType.isExit) stationLabel else null,
            entryStationCode = if (travelType.isEntry) resolved?.key ?: (if (resolved == null) unresolvedCode else null) else null,
            exitStationCode = if (travelType.isExit) resolved?.key ?: (if (resolved == null) unresolvedCode else null) else null,
            currencyCode = "CNY", fractionDigits = 2, issuerTimeZone = "Asia/Shanghai",
            amountKnown = fare != null,
            rawData = raw,
        ).apply {
            // The normal station lookup already includes 1E and padded 18 terminal resolution.
            if (resolved == null && !city.isNullOrBlank()) historyPlace = busRoutes?.lookup(raw, city)
        }
    }

    private data class TravelType(
        val label: String,
        val category: TransactionCategory,
        val isEntry: Boolean = false,
        val isExit: Boolean = false,
    )

    private fun travelType(type: Int, subType: Int): TravelType = when (type) {
        0x03 -> TravelType(
            label = if (subType == 0x02) "Bus Boarding" else "Entry",
            category = if (subType == 0x02) TransactionCategory.busOn else TransactionCategory.trainOn,
            isEntry = true,
        )
        0x04 -> TravelType(
            label = if (subType == 0x02) "Bus Exit" else "Exit",
            category = if (subType == 0x02) TransactionCategory.busOff else TransactionCategory.trainOff,
            isExit = true,
        )
        0x02, 0x06 -> TravelType(
            label = if (subType == 0x02) "Bus Trip" else "Transit Trip",
            category = if (subType == 0x02) TransactionCategory.bus else TransactionCategory.train,
        )
        else -> TravelType("Travel %02X".format(type), TransactionCategory.unknown)
    }

    /** yyyyMMddHHmmss from the BCD timestamp in bytes 25–31, or null when it is not BCD. */
    private fun timestamp(data: ByteArray): String? {
        if (data.size < 32) return null
        val text = data.copyOfRange(25, 32).joinToString("") { "%02X".format(it) }
        return text.takeIf { value -> value.all { it in '0'..'9' } && value.any { it != '0' } }
    }

    private fun uint(data: ByteArray, start: Int, little: Boolean): Long {
        val bytes = data.copyOfRange(start, start + 4)
        return (if (little) bytes.reversedArray() else bytes).fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 0xff) }
    }
}
