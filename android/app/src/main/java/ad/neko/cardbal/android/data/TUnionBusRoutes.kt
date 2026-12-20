package ad.neko.cardbal.android.data

import java.io.InputStream

/** Presentation evidence, never a station, map point, or part of record identity. */
internal sealed interface HistoryPlace {
    data class BusRoute(
        val city: String,
        val name: String,
        val cityCode: String,
        val locationCode: String,
        val terminal: String,
    ) : HistoryPlace

    /** A known terminal or another linked trip rules out a route fallback. */
    data object NoFallback : HistoryPlace
}

/** The catalog's codes are literal hex, not numbers or station/terminal prefixes. */
internal class TUnionBusRoutes(open: () -> InputStream) {
    private val names by lazy {
        val result = mutableMapOf<String, String?>()
        open().bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                val fields = line.split('\t')
                if (fields.size != 3 || fields[0].length != 4 || fields[1].length != 4) continue
                val key = fields[0] + fields[1]
                // Never pick one of several entries for the same city and route code.
                result[key] = fields[2].takeIf { key !in result && it.isNotBlank() }
            }
        }
        result
    }

    /** Only called for unresolved SFI 1E records belonging to the T-Union application. */
    fun lookup(raw: String, city: String): HistoryPlace.BusRoute? {
        if (raw.length != 96 || raw.any { it !in "0123456789abcdefABCDEF" }) return null
        if (raw.substring(0, 2) !in busTypes || raw.substring(18, 20) != "02") return null
        val cityCode = raw.substring(64, 68).uppercase()
        val locationCode = raw.substring(20, 34).uppercase()
        val name = names[cityCode + locationCode.take(4)] ?: return null
        return HistoryPlace.BusRoute(city, name, cityCode, locationCode, raw.substring(2, 18).uppercase())
    }

    private companion object {
        val busTypes = setOf("03", "04", "02", "06")
    }
}
