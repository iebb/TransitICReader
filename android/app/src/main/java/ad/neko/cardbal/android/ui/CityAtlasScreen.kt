package ad.neko.cardbal.android.ui

import ad.neko.cardbal.android.data.AtlasCountry
import ad.neko.cardbal.android.data.AtlasData
import ad.neko.cardbal.android.data.AtlasLevel
import ad.neko.cardbal.android.data.AtlasLines
import ad.neko.cardbal.android.data.AtlasVisit
import ad.neko.cardbal.android.data.CityAtlas
import ad.neko.cardbal.android.data.SavedCardRecord
import ad.neko.cardbal.android.data.TransactionDecoder
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource

private sealed interface AtlasState {
    data object Loading : AtlasState
    data object Failed : AtlasState
    data class Ready(val data: AtlasData) : AtlasState
}

/** The provinces and cities the saved records place someone in, filled in on a plain map. */
@Composable
internal fun CityAtlasScreen(cards: List<SavedCardRecord>, decoder: TransactionDecoder) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val state by produceState<AtlasState>(AtlasState.Loading, cards, configuration) {
        value = try {
            AtlasState.Ready(withContext(Dispatchers.Default) { CityAtlas.load(context, cards, decoder) })
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            AtlasState.Failed
        }
    }
    var level by rememberSaveable { mutableStateOf(AtlasLevel.Province) }
    var country by rememberSaveable { mutableStateOf<AtlasCountry?>(null) }
    var focusedId by rememberSaveable { mutableStateOf<String?>(null) }
    var openedId by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraRequest by remember { mutableIntStateOf(0) }
    val data = (state as? AtlasState.Ready)?.data
    val scope = country?.takeIf { data == null || it in data.countries }
    val visits = remember(data, level, scope) {
        data?.visits?.get(level).orEmpty().filter { scope == null || it.country == scope }
    }
    val lines = remember(data, level, scope) {
        data?.lines?.get(level).orEmpty().filter { scope == null || it.country == scope }
    }
    val focused = visits.firstOrNull { it.id == focusedId }
    BackHandler(enabled = focused != null) { focusedId = null }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(start = 20.dp, end = 8.dp, top = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Cities"), Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge)
            if (visits.isNotEmpty()) {
                IconButton(onClick = { focusedId = null; cameraRequest += 1 }) {
                    Icon(Icons.Filled.CenterFocusStrong, contentDescription = tr("Reset atlas view"))
                }
            }
        }
        if (cards.isEmpty() || data?.countries?.isEmpty() == true) {
            AtlasMessage(tr("Your cities will glow here"), tr("No saved transit records appear here yet."))
            return@Column
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SingleChoiceSegmentedButtonRow {
                AtlasLevel.entries.forEachIndexed { index, option ->
                    SegmentedButton(
                        selected = level == option,
                        onClick = { level = option; focusedId = null },
                        shape = SegmentedButtonDefaults.itemShape(index, AtlasLevel.entries.size),
                        icon = {},
                    ) { Text(tr(option.title), maxLines = 1) }
                }
            }
            val countries = data?.countries.orEmpty()
            if (countries.size > 1) {
                FilterChip(selected = scope == null, onClick = { country = null; focusedId = null }, label = { Text(tr("All")) })
                countries.forEach { option ->
                    FilterChip(selected = scope == option, onClick = { country = option; focusedId = null }, label = { Text(tr(option.title)) })
                }
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when (state) {
                AtlasState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                AtlasState.Failed -> AtlasMessage(tr(if (level == AtlasLevel.Province) "Province map unavailable" else "City map unavailable"), null)
                is AtlasState.Ready -> AtlasMap(visits, lines, focused, cameraRequest, onOpen = { focusedId = it; openedId = it })
            }
        }
        if (data != null) {
            AtlasPanel(level, visits, focusedId) { visit ->
                // The first tap finds the place on the map; the next one opens it.
                if (focusedId == visit.id) openedId = visit.id else focusedId = visit.id
            }
        }
    }
    visits.firstOrNull { it.id == openedId }?.let { AtlasVisitSheet(it, cards) { openedId = null } }
}

@Composable
private fun AtlasMessage(title: String, detail: String?) {
    Column(
        Modifier.fillMaxSize().padding(40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Icon(Icons.Outlined.Public, contentDescription = null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        if (detail != null) {
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun recordCount(count: Int) = tr(if (count == 1) "1 record" else "$count records")

@Composable
private fun AtlasPanel(level: AtlasLevel, visits: List<AtlasVisit>, focusedId: String?, onSelect: (AtlasVisit) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        if (visits.isEmpty()) {
            Text(tr("No saved transit records appear here yet."), Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Surface
        }
        Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth()) {
                AtlasStat(visits.size, if (level == AtlasLevel.Province) "Provinces" else "Cities", Modifier.weight(1f))
                AtlasStat(visits.flatMapTo(mutableSetOf()) { it.records }.size, "Records", Modifier.weight(1f))
                AtlasStat(visits.flatMapTo(mutableSetOf()) { visit -> visit.cards.map { it.first } }.size, "Cards", Modifier.weight(1f))
            }
            LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(visits, key = { it.id }) { visit ->
                    val isFocused = visit.id == focusedId
                    Row(
                        Modifier
                            .clip(MaterialTheme.shapes.medium)
                            .background(if (isFocused) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh)
                            .clickable(role = Role.Button) { onSelect(visit) }
                            .semantics { selected = isFocused }
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(Modifier.size(10.dp).background(Color(visit.country.color), CircleShape))
                        Column {
                            Text(visit.name, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                            Text(recordCount(visit.records.size), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AtlasStat(value: Int, label: String, modifier: Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value.toString(), style = MaterialTheme.typography.titleLarge)
        Text(tr(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AtlasVisitSheet(visit: AtlasVisit, cards: List<SavedCardRecord>, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text(visit.name, style = MaterialTheme.typography.headlineSmall)
                Text(listOfNotNull(visit.alternateName, tr(visit.country.title)).joinToString(" · "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                AtlasDetailRow(tr("Records"), visit.records.size.toString())
                // Places are known by their local date, whatever zone the phone is in.
                visit.lastVisited?.let {
                    val zone = when (visit.country) {
                        AtlasCountry.China -> "Asia/Shanghai"
                        AtlasCountry.Japan -> "Asia/Tokyo"
                        AtlasCountry.Korea -> "Asia/Seoul"
                        AtlasCountry.Mongolia -> "Asia/Ulaanbaatar"
                    }
                    AtlasDetailRow(tr("Latest record"), DisplaySettings.formatDateTime(it, zone))
                }
            }
            item { Text(tr("Cards"), style = MaterialTheme.typography.titleMedium) }
            items(visit.cards, key = { it.first }) { (id, count) ->
                val card = cards.firstOrNull { it.id == id } ?: return@items
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CardThumbnail(card)
                    Text(cardTitle(card), Modifier.weight(1f))
                    Text(count.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun AtlasDetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontWeight = FontWeight.SemiBold)
    }
}

/** Boundaries only: the map draws from the bundled catalog and loads nothing online. */
@Composable
private fun AtlasMap(visits: List<AtlasVisit>, lines: List<AtlasLines>, focused: AtlasVisit?, cameraRequest: Int, onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val background = MaterialTheme.colorScheme.background.toArgb()
    val boundary = MaterialTheme.colorScheme.outline.toArgb()
    val outline = MaterialTheme.colorScheme.onBackground.toArgb()
    val currentOnOpen by rememberUpdatedState(onOpen)
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var style by remember { mutableStateOf<Style?>(null) }
    var laidOut by remember { mutableStateOf(false) }
    val mapView = remember {
        MapLibre.getInstance(context)
        MapView(context).apply {
            onCreate(null)
            onStart()
            onResume()
            addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ -> laidOut = right > left && bottom > top }
            getMapAsync { ready ->
                ready.uiSettings.apply {
                    isLogoEnabled = false
                    isAttributionEnabled = false
                    isRotateGesturesEnabled = false
                    isTiltGesturesEnabled = false
                }
                ready.addOnMapClickListener { point ->
                    val id = ready.queryRenderedFeatures(ready.projection.toScreenLocation(point), VISITS)
                        .firstOrNull()?.getStringProperty("id")
                    if (id != null) currentOnOpen(id)
                    id != null
                }
                map = ready
            }
        }
    }
    DisposableEffect(mapView) {
        onDispose {
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }
    LaunchedEffect(map, background, boundary, outline) {
        style = null
        map?.setStyle(Style.Builder().fromJson("""{"version":8,"sources":{},"layers":[]}""")) { loaded ->
            loaded.addLayer(org.maplibre.android.style.layers.BackgroundLayer("background")
                .withProperties(PropertyFactory.backgroundColor(background)))
            loaded.addSource(GeoJsonSource(LINES))
            loaded.addSource(GeoJsonSource(VISITS))
            loaded.addLayer(LineLayer(LINES, LINES).withProperties(
                PropertyFactory.lineColor(boundary), PropertyFactory.lineOpacity(0.45f), PropertyFactory.lineWidth(0.6f)))
            loaded.addLayer(FillLayer(VISITS, VISITS).withProperties(
                PropertyFactory.fillColor(Expression.toColor(Expression.get("color"))), PropertyFactory.fillOpacity(0.55f)))
            loaded.addLayer(LineLayer("$VISITS-line", VISITS).withProperties(
                PropertyFactory.lineColor(Expression.toColor(Expression.get("color"))), PropertyFactory.lineWidth(1.4f)))
            loaded.addLayer(LineLayer(FOCUS, VISITS).withFilter(Expression.eq(Expression.get("id"), ""))
                .withProperties(PropertyFactory.lineColor(outline), PropertyFactory.lineWidth(2.5f)))
            style = loaded
        }
    }
    LaunchedEffect(style, visits, lines) {
        val loaded = style ?: return@LaunchedEffect
        val (boundaries, places) = withContext(Dispatchers.Default) { linesJson(lines) to visitsJson(visits) }
        if (!loaded.isFullyLoaded) return@LaunchedEffect
        loaded.getSourceAs<GeoJsonSource>(LINES)?.setGeoJson(boundaries)
        loaded.getSourceAs<GeoJsonSource>(VISITS)?.setGeoJson(places)
    }
    LaunchedEffect(style, focused?.id) {
        val loaded = style?.takeIf { it.isFullyLoaded } ?: return@LaunchedEffect
        loaded.getLayerAs<LineLayer>(FOCUS)?.setFilter(Expression.eq(Expression.get("id"), focused?.id.orEmpty()))
    }
    var framed by remember { mutableStateOf(false) }
    LaunchedEffect(map, laidOut, visits, focused?.id, cameraRequest) {
        val ready = map ?: return@LaunchedEffect
        if (!laidOut) return@LaunchedEffect
        val bounds = atlasBounds(if (focused != null) listOf(focused) else visits) ?: return@LaunchedEffect
        val padding = (32 * context.resources.displayMetrics.density).toInt()
        val update = CameraUpdateFactory.newLatLngBounds(bounds, padding)
        if (framed) ready.animateCamera(update, 500) else ready.moveCamera(update)
        framed = true
    }
    AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())
}

private const val LINES = "atlas-lines"
private const val VISITS = "atlas-visits"
private const val FOCUS = "atlas-focus"

private fun atlasBounds(visits: List<AtlasVisit>): LatLngBounds? {
    if (visits.isEmpty()) return null
    val builder = LatLngBounds.Builder()
    visits.forEach { (_, _, _, _, bounds) ->
        builder.include(LatLng(bounds[1], bounds[0]))
        builder.include(LatLng(bounds[3], bounds[2]))
    }
    return builder.build()
}

private fun linesJson(lines: List<AtlasLines>): String = lines.joinToString(",", """{"type":"FeatureCollection","features":[""", "]}") {
    """{"type":"Feature","properties":{},"geometry":{"type":"MultiLineString","coordinates":${it.coordinates}}}"""
}

private fun visitsJson(visits: List<AtlasVisit>): String = visits.joinToString(",", """{"type":"FeatureCollection","features":[""", "]}") {
    val color = "#%06X".format(java.util.Locale.ROOT, it.country.color and 0xFFFFFF)
    """{"type":"Feature","properties":{"id":"${it.id}","color":"$color"},"geometry":{"type":"MultiPolygon","coordinates":${it.coordinates}}}"""
}
