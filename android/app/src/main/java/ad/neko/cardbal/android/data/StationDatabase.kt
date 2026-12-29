package ad.neko.cardbal.android.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

data class StationPoint(
    val code: String,
    val stationCode: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
)

class StationDatabase private constructor(private val context: Context) {
    private val jpDb by lazy { openAssetDatabase("jp_stations.sqlite") }
    private val unifiedDb by lazy { openAssetDatabase("cardbal_transit.sqlite") }
    private val tUnionDb by lazy { openAssetDatabase("tunion_stations.sqlite") }

    /** The shared catalog, which also holds the city and province boundaries for [CityAtlas]. */
    internal val catalog: SQLiteDatabase get() = unifiedDb

    fun findJapaneseStation(code: String?): StationPoint? {
        val normalized = normalizeCode(code) ?: return null
        jpDb.rawQuery(
            """
            SELECT hex_code, station_code, station_name, latitude, longitude
            FROM jp_stations
            WHERE (hex_code = ? OR code_integer = ?)
              AND is_pseudo = 0
              AND station_code != '0'
            LIMIT 1
            """.trimIndent(),
            arrayOf(normalized, normalized.toIntOrNull(16)?.toString() ?: "-1"),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return StationPoint(
                code = cursor.getString(0),
                stationCode = cursor.getString(1),
                name = cursor.getString(2),
                latitude = cursor.getDouble(3),
                longitude = cursor.getDouble(4),
            )
        }
    }

    private val japaneseGraph by lazy { stationGraph("JP") }
    private val tUnionGraph by lazy { stationGraph("CN") }

    private fun stationGraph(country: String): Map<String,List<TransitGeometry.Edge>> {
        val graph=mutableMapOf<String,MutableList<TransitGeometry.Edge>>()
        unifiedDb.rawQuery("SELECT e.from_station_code,e.to_station_code,e.distance_km,p.geohash_path FROM station_graph_edges e LEFT JOIN station_edge_paths p USING(country_code,line_code,from_station_code,to_station_code) WHERE e.country_code=?",arrayOf(country)).use { c ->
            while(c.moveToNext()) {
                val from=c.getString(0);val to=c.getString(1);val distance=c.getDouble(2);val packed=c.getString(3)
                graph.getOrPut(from){mutableListOf()}.add(TransitGeometry.Edge(to,distance,packed))
                graph.getOrPut(to){mutableListOf()}.add(TransitGeometry.Edge(from,distance,packed,true))
            }
        }
        // Parallel line records share a physical route: prefer a detailed alignment among near-equal alternatives, as on iOS.
        return graph.mapValues { (_,edges) ->
            edges.groupBy { it.to }.toSortedMap().values.map { choices ->
                val shortest=choices.minBy { it.km }
                choices.filter { it.packed!=null && it.km<=shortest.km*1.05 }.minByOrNull { it.km } ?: shortest
            }
        }
    }

    fun shortestJapanesePath(from: StationPoint, to: StationPoint): List<StationPoint> =
        shortestPath(from, to, japaneseGraph, ::findJapaneseStationByStationCode)

    /** Stations a T-Union or City Union ride passed through, over the same mainland graph as iOS. */
    fun shortestTUnionPath(from: StationPoint, to: StationPoint): List<StationPoint> =
        shortestPath(from, to, tUnionGraph, ::findTUnionStation)

    private fun shortestPath(
        from: StationPoint,
        to: StationPoint,
        graph: Map<String,List<TransitGeometry.Edge>>,
        station: (String) -> StationPoint?,
    ): List<StationPoint> {
        if(from.stationCode==to.stationCode) return listOf(from)
        val steps=TransitGeometry.shortest(from.stationCode,to.stationCode,graph) ?: return listOf(from,to)
        val result=mutableListOf(from)
        for((_,edge) in steps) {
            val points=edge.packed?.let(TransitGeometry::decodePath)?.let{if(edge.reversed) it.reversed() else it}
            if(points!=null) result+=points.mapIndexed { i,p -> StationPoint("geometry:${edge.to}:$i","", "",p.latitude,p.longitude) }
            else station(edge.to)?.let(result::add)
        }
        result.add(to)
        return result
    }

    private fun localizedTUnionName(code: String, fallback: String): String {
        val locale = context.resources.configuration.locales[0]
        val language = when {
            locale.language == "ja" -> "ja"
            locale.language == "en" -> "en"
            locale.language == "zh" && (locale.script == "Hant" ||
                (locale.script.isEmpty() && locale.country in setOf("TW", "HK", "MO"))) -> "zh-Hant"
            else -> return fallback
        }
        unifiedDb.rawQuery(
            """
            SELECT n.name FROM station_identifiers i
            JOIN station_names n ON n.station_id = i.station_id
            WHERE i.namespace = 'cn.tunion.station_key' AND i.event_kind = 'any'
              AND i.code = ? AND n.language_code = ?
            ORDER BY n.name LIMIT 1
            """.trimIndent(),
            arrayOf(code, language),
        ).use { return if (it.moveToFirst()) it.getString(0) else fallback }
    }

    fun findTUnionStation(code: String?): StationPoint? {
        val normalized = normalizeCode(code) ?: return null
        tUnionDb.rawQuery(
            """
            SELECT station_key, COALESCE(display_name, station_name), latitude, longitude
            FROM tunion_stations
            WHERE (source_code = ? OR station_key = ?)
              AND latitude IS NOT NULL AND longitude IS NOT NULL
            LIMIT 1
            """.trimIndent(),
            arrayOf(normalized, normalized),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return StationPoint(
                code = cursor.getString(0),
                stationCode = cursor.getString(0),
                name = localizedTUnionName(cursor.getString(0), cursor.getString(1)),
                latitude = cursor.getDouble(2),
                longitude = cursor.getDouble(3),
            )
        }

        tUnionDb.rawQuery(
            """
            SELECT station_key, COALESCE(display_name, station_name), latitude, longitude
            FROM tunion_stations
            WHERE ? LIKE station_key || '%'
              AND latitude IS NOT NULL AND longitude IS NOT NULL
            ORDER BY length(station_key) DESC
            LIMIT 1
            """.trimIndent(),
            arrayOf(normalized),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return StationPoint(
                code = cursor.getString(0),
                stationCode = cursor.getString(0),
                name = localizedTUnionName(cursor.getString(0), cursor.getString(1)),
                latitude = cursor.getDouble(2),
                longitude = cursor.getDouble(3),
            )
        }
    }

    fun locationName(namespace: String, code: String, event: Int? = null): String? {
        val kind = if (event == 0) "entry" else if (event == 1) "exit" else "any"
        unifiedDb.rawQuery("SELECT COALESCE(i.lookup_name,s.name) FROM station_identifiers i JOIN stations s ON s.id=i.station_id WHERE i.namespace=? AND i.code=? AND i.event_kind IN ('any',?) ORDER BY i.event_kind='any' LIMIT 1", arrayOf(namespace,code.uppercase(),kind)).use {
            return if(it.moveToFirst()) it.getString(0) else null
        }
    }

    fun findCatalogStation(namespace: String, code: String?, event: Int? = null): StationPoint? {
        if(code==null) return null
        val kind=if(event==0) "entry" else if(event==1) "exit" else "any"
        unifiedDb.rawQuery("SELECT i.code,s.id,COALESCE(i.lookup_name,s.name),s.latitude,s.longitude FROM station_identifiers i JOIN stations s ON s.id=i.station_id WHERE i.namespace=? AND i.code=? AND i.event_kind IN ('any',?) AND s.latitude IS NOT NULL AND s.longitude IS NOT NULL ORDER BY i.event_kind='any' LIMIT 1",arrayOf(namespace,code.uppercase(),kind)).use {
            return if(it.moveToFirst()) StationPoint(it.getString(0),it.getString(1),it.getString(2),it.getDouble(3),it.getDouble(4)) else null
        }
    }

    data class ChineseLocation(val name:String,val key:String?,val type:String?)
    fun tUnionCityName(code: String): String? {
        unifiedDb.rawQuery("""
            SELECT COALESCE(i.display_name, c.native_name) FROM city_identifiers i
            JOIN cities c ON c.id=i.city_id
            WHERE i.namespace IN ('cn.tunion.city_code','cn.tunion.city_alias') AND i.code=?
            UNION ALL
            SELECT i.display_name FROM province_identifiers i
            WHERE i.namespace='cn.tunion.province_only_city_code' AND i.code=?
        """.trimIndent(), arrayOf(code, code)).use {
            return if(it.moveToFirst()) it.getString(0) else null
        }
    }

    fun tUnionLocation(code:String):ChineseLocation? {
        val normalized=normalizeCode(code) ?: return null
        tUnionDb.rawQuery("SELECT COALESCE(display_name,station_name),station_key,source_type FROM tunion_stations WHERE station_key=? OR ? LIKE station_key || '%' ORDER BY length(station_key) DESC LIMIT 1",arrayOf(normalized,normalized)).use {
            return if(it.moveToFirst()) ChineseLocation(it.getString(0),it.getString(1),it.getString(2)) else null
        }
    }
    fun tUnionTerminal(kind:String,terminal:String,city:String?=null):ChineseLocation? {
        if(kind=="1e" && city==null) return null
        val rows=mutableListOf<ChineseLocation>()
        val sql="SELECT station_name,station_key,station_type FROM tunion_terminal_stations WHERE record_kind=? AND terminal_code=?"+(if(city!=null) " AND city_id=?" else "")
        val args=if(city!=null) arrayOf(kind,terminal,city) else arrayOf(kind,terminal)
        unifiedDb.rawQuery(sql,args).use { c -> while(c.moveToNext()) rows.add(ChineseLocation(c.getString(0),c.getString(1),c.getString(2))) }
        return rows.distinct().singleOrNull()
    }

    fun cityUnionTerminal(terminal: String, date: kotlinx.datetime.Instant?): ChineseLocation? {
        val normalized = terminal.uppercase()
        if(normalized.length!=12 || normalized.any { it !in "0123456789ABCDEF" }) return null
        val city = normalized.take(4)
        if(ChineseCityCodes.cityUnionName(city)==null) return null
        // Before 2017 some Shanghai buses reused metro terminal numbers.
        if(city=="2000" && (date==null || date.epochSeconds<1483200000)) return null
        unifiedDb.rawQuery("SELECT station_name,station_key,station_type FROM cityunion_terminal_prefixes WHERE city_id=? AND ? LIKE terminal_prefix || '%' ORDER BY length(terminal_prefix) DESC LIMIT 1",arrayOf(city,normalized)).use {
            return if(it.moveToFirst()) ChineseLocation(it.getString(0),it.getString(1),it.getString(2)) else null
        }
    }

    /** A Lingnan Pass metro terminal ("0100…") resolves to its station by exact terminal. */
    fun lingnanTerminal(terminal: String): ChineseLocation? {
        val normalized = terminal.uppercase()
        if(normalized.length!=12 || !normalized.startsWith("0100")) return null
        unifiedDb.rawQuery("SELECT station_name,station_key,station_type FROM cityunion_terminal_prefixes WHERE city_id='0100' AND terminal_prefix=?",arrayOf(normalized)).use {
            return if(it.moveToFirst()) ChineseLocation(it.getString(0),it.getString(1),it.getString(2)) else null
        }
    }

    fun tUnionTravel(city: String, station: String, terminal: String): ChineseLocation? {
        tUnionLocation(city + station)?.let { return it }
        tUnionTerminal("1e", terminal, city)?.let { return it }
        if(terminal.length==16 && terminal.startsWith("0000")) {
            tUnionTerminal("18", terminal.takeLast(12), city)?.let { return it }
        }
        val shenzhenTerminal = ChineseCityCodes.shenzhenTravelTerminal(city, terminal) ?: return null
        return cityUnionTerminal(shenzhenTerminal, null)
    }

    private fun findJapaneseStationByStationCode(stationCode: String): StationPoint? {
        jpDb.rawQuery(
            """
            SELECT hex_code, station_code, station_name, latitude, longitude
            FROM jp_stations
            WHERE station_code = ?
              AND is_pseudo = 0
              AND station_code != '0'
            LIMIT 1
            """.trimIndent(),
            arrayOf(stationCode),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return StationPoint(
                code = cursor.getString(0),
                stationCode = cursor.getString(1),
                name = cursor.getString(2),
                latitude = cursor.getDouble(3),
                longitude = cursor.getDouble(4),
            )
        }
    }

    private fun normalizeCode(code: String?): String? {
        val clean = code?.uppercase()?.removePrefix("0X")?.filter { it.isLetterOrDigit() }.orEmpty()
        return clean.ifBlank { null }
    }

    private fun openAssetDatabase(assetName: String): SQLiteDatabase {
        val file = File(context.filesDir, "assets-db/$assetName")
        val marker = File(context.filesDir, "assets-db/$assetName.version")
        val version = assetVersion()
        if (!file.exists() || runCatching { marker.readText() }.getOrNull() != version) {
            file.parentFile?.mkdirs()
            val temporary = File(context.filesDir, "assets-db/$assetName.tmp")
            context.assets.open(assetName).use { input ->
                temporary.outputStream().use { output -> input.copyTo(output) }
            }
            if (!temporary.renameTo(file)) {
                temporary.copyTo(file, overwrite = true)
                temporary.delete()
            }
            marker.writeText(version)
        }
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
    }

    private fun assetVersion(): String = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
    }.getOrDefault("unknown")

    companion object {
        @Volatile private var instance: StationDatabase? = null
        fun get(context: Context): StationDatabase = instance ?: synchronized(this) {
            instance ?: StationDatabase(context.applicationContext).also { instance = it }
        }
    }
}
