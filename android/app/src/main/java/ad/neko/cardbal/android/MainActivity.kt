package ad.neko.cardbal.android

import ad.neko.cardbal.android.data.AirCrashReports
import ad.neko.cardbal.android.data.CardWalletRepository
import ad.neko.cardbal.android.data.DebugLog
import ad.neko.cardbal.android.data.DualCurrencyBalance
import ad.neko.cardbal.android.data.KoreanTripCrowdsourcingUploader
import ad.neko.cardbal.android.data.RemoteCardFaces
import ad.neko.cardbal.android.data.SavedCardRecord
import ad.neko.cardbal.android.data.TransactionDecoder
import ad.neko.cardbal.android.data.identityAliases
import ad.neko.cardbal.android.nfc.CardBalNfcReader
import ad.neko.cardbal.android.nfc.NfcScanType
import ad.neko.cardbal.android.ui.CardBalTheme
import ad.neko.cardbal.android.ui.CardDetailScreen
import ad.neko.cardbal.android.ui.CardsScreen
import ad.neko.cardbal.android.ui.CityAtlasScreen
import ad.neko.cardbal.android.ui.DisplaySettings
import ad.neko.cardbal.android.ui.DualBalanceRows
import ad.neko.cardbal.android.ui.GeneralSettings
import ad.neko.cardbal.android.ui.MapViewportBounds
import ad.neko.cardbal.android.ui.NfcTypeSelector
import ad.neko.cardbal.android.ui.RideMapSurface
import ad.neko.cardbal.android.ui.SettingsScreen
import ad.neko.cardbal.android.ui.WalletCard
import ad.neko.cardbal.android.ui.WalletCardMode
import ad.neko.cardbal.android.ui.cardTitle
import ad.neko.cardbal.android.ui.nfcTypeLabel
import ad.neko.cardbal.android.ui.swipeUpAction
import ad.neko.cardbal.android.ui.tr
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Feedback
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Nfc
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Wallet
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val reader: CardBalNfcReader by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // Draw behind the bars on every API level; the bar icons follow the system dark theme.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        DebugLog.install(noBackupFilesDir)
        // AirFeedback crash reports: a crash is saved and sent on the next launch.
        AirCrashReports.start(this)
        DisplaySettings.load(this)
        GeneralSettings.load(this)
        val sampleWallet = BuildConfig.DEBUG && Build.HARDWARE in setOf("goldfish", "ranchu") &&
            intent.getBooleanExtra("cardbal.developmentSamples", false)
        setContent {
            val repository = remember {
                CardWalletRepository(applicationContext, sampleWallet = sampleWallet).also {
                    if (sampleWallet) {
                        runCatching { it.loadDevelopmentSamples(File(filesDir, "development/sample-wallet.json").readBytes()) }
                            .onFailure { Toast.makeText(this, this.tr("Unable to load development samples"), Toast.LENGTH_LONG).show() }
                    }
                }
            }
            CardBalTheme {
                CardBalApp(activity = this, reader = reader, repository = repository)
            }
        }
    }

    // Quick Settings can turn NFC off without pausing this Activity. Only trust the
    // actual adapter state, not extras, and never auto-start a previously idle reader.
    private val nfcChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != NfcAdapter.ACTION_ADAPTER_STATE_CHANGED) return
            if (NfcAdapter.getDefaultAdapter(context)?.isEnabled == true) {
                if (GeneralSettings.scanOnLaunch || reader.hasStarted) reader.start(this@MainActivity)
                else reader.pause()
            } else if (reader.isScanning.value) {
                reader.stop(this@MainActivity)
                reader.unavailable()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ContextCompat.registerReceiver(this, nfcChanges,
            IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        // With Scan on Launch off, NFC stays idle until the person taps Scan.
        if (GeneralSettings.scanOnLaunch || reader.hasStarted) reader.start(this)
    }

    override fun onPause() {
        unregisterReceiver(nfcChanges)
        reader.stop(this)
        super.onPause()
    }
}

private enum class Tab(val label: String) {
    Scan("Scan"), Cards("Cards"), Map("Map"), Cities("Cities"), Settings("Settings")
}

@Composable
private fun CardBalApp(
    activity: ComponentActivity,
    reader: CardBalNfcReader,
    repository: CardWalletRepository,
) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var selectedCardId by rememberSaveable { mutableStateOf<String?>(null) }
    val cards by repository.cards.collectAsState()
    val status by reader.status.collectAsState()
    val isScanning by reader.isScanning.collectAsState()
    val isReading by reader.isReading.collectAsState()
    val scanType by reader.scanType.collectAsState()
    val latestSnapshot by reader.latestSnapshot.collectAsState()
    val transactionDecoder = remember { TransactionDecoder(activity.applicationContext) }
    // Keeps each tab as it was left while another tab or a card's details are open.
    val tabStates = rememberSaveableStateHolder()
    val selectedCard = selectedCardId?.let { id -> cards.firstOrNull { it.id == id } }

    BackHandler(enabled = selectedTab != Tab.Scan.ordinal) {
        selectedTab = Tab.Scan.ordinal
    }

    LaunchedEffect(latestSnapshot?.storageIdentifier, latestSnapshot?.scannedAt) {
        latestSnapshot?.let { snapshot ->
            repository.upsert(snapshot)
            // Eligible Korean scans share their trip records in the background unless turned off.
            KoreanTripCrowdsourcingUploader.get(activity).launch(snapshot)
        }
    }
    LaunchedEffect(Unit) {
        RemoteCardFaces.get(activity).refreshIfNeeded()
    }

    if (selectedCard != null) {
        val transactions = remember(selectedCard) { transactionDecoder.transactionsFor(selectedCard) }
        val routes = remember(selectedCard) { transactionDecoder.routesFor(selectedCard) }
        val routePoints = remember(selectedCard) { transactionDecoder.stationPinsFor(selectedCard) }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            CardDetailScreen(
                // Its top app bars take the status bar; keep content clear of the navigation bar and cutouts.
                modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
                card = selectedCard,
                transactions = transactions,
                routePoints = routePoints,
                routes = routes,
                rawExplanationFor = { tx -> transactionDecoder.rawExplanationFor(selectedCard, tx) },
                onBack = { selectedCardId = null },
                onCustomize = { change -> repository.customize(selectedCard.id, change) },
                onDelete = {
                    selectedCardId = null
                    repository.delete(selectedCard.id)
                },
                onDeleteRecord = { repository.deleteRecord(selectedCard.id, it, transactionDecoder) },
            )
        }
        return
    }

    val latestCard = latestSnapshot?.storageIdentifier?.let { id -> cards.firstOrNull { it.id == id } ?: cards.firstOrNull { id in it.identityAliases } }
    // A wide window has room beside the content; a phone keeps the bar in reach of a thumb.
    val usesRail = LocalConfiguration.current.screenWidthDp >= 600
    Scaffold(
        bottomBar = {
            if (!usesRail) NavigationBar {
                Tab.entries.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        label = { Text(tr(tab.label), maxLines = 1) },
                    )
                }
            }
        },
    ) { padding ->
        Row(Modifier.fillMaxSize()) {
            if (usesRail) NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                Spacer(Modifier.weight(1f))
                Tab.entries.forEachIndexed { index, tab ->
                    NavigationRailItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        label = { Text(tr(tab.label), maxLines = 1) },
                    )
                }
                Spacer(Modifier.weight(1f))
            }
            // Consumed so top app bars inside a tab (Feedback, card faces) don't add the status bar again.
            val insets = if (Tab.entries[selectedTab] == Tab.Map) PaddingValues(bottom = padding.calculateBottomPadding()) else padding
            Surface(Modifier.weight(1f).fillMaxHeight().padding(insets).consumeWindowInsets(insets), color = MaterialTheme.colorScheme.background) {
                tabStates.SaveableStateProvider(Tab.entries[selectedTab].name) {
                    when (Tab.entries[selectedTab]) {
                        Tab.Scan -> ScanScreen(
                            latestCard = latestCard ?: cards.maxByOrNull { it.scannedAt },
                            status = status,
                            isScanning = isScanning,
                            isReading = isReading,
                            scanType = scanType,
                            onSelectType = { reader.selectType(activity, it) },
                            onScan = { reader.start(activity) },
                            pinCardInfo = latestSnapshot?.takeIf { snapshot ->
                                snapshot.cardFamily == "Suzhou Citizen Card" &&
                                    snapshot.resultFields.any { it.title == "Balance" && it.value in setOf("Wallet PIN required", "Wallet PIN verification failed") }
                            }?.rawSections?.firstOrNull { it.title == "SFI 15" }?.fields?.firstOrNull { it.title == "Payload" }?.value,
                            onScanWithPIN = { info, pin -> reader.readSuzhouWithPIN(activity, info, pin) },
                            onOpenCard = { selectedCardId = it.id },
                        )
                        Tab.Cards -> CardsScreen(
                            cards = cards,
                            decoder = transactionDecoder,
                            onOpenCard = { selectedCardId = it.id },
                            onBringToFront = repository::bringToFront,
                            onMove = repository::move,
                            onDeleteRecord = { card, tx -> repository.deleteRecord(card.id, tx, transactionDecoder) },
                        )
                        Tab.Map -> MapScreen(cards = cards, decoder = transactionDecoder, onOpenCard = { selectedCardId = it.id })
                        Tab.Cities -> CityAtlasScreen(cards = cards, decoder = transactionDecoder)
                        Tab.Settings -> SettingsScreen(cards = cards, repository = repository)
                    }
                }
            }
        }
    }
}

private val Tab.icon: ImageVector
    get() = when (this) {
        Tab.Scan -> Icons.Filled.Nfc
        Tab.Cards -> Icons.Filled.Wallet
        Tab.Map -> Icons.Filled.Map
        Tab.Cities -> Icons.Filled.Public
        Tab.Settings -> Icons.Filled.Settings
    }

@Composable
private fun ScanScreen(
    latestCard: SavedCardRecord?,
    status: String,
    isScanning: Boolean,
    isReading: Boolean,
    scanType: NfcScanType,
    onSelectType: (NfcScanType) -> Unit,
    onScan: () -> Unit,
    pinCardInfo: String?,
    onScanWithPIN: (String, String) -> Unit,
    onOpenCard: (SavedCardRecord) -> Unit,
) {
    LazyColumn(
        // On a wide window the card keeps a readable size, centred.
        modifier = Modifier.fillMaxSize().wrapContentWidth().widthIn(max = 560.dp),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        item {
            ScreenHeader(title = "Scan", subtitle = status, subtitleMaxLines = Int.MAX_VALUE)
        }
        item {
            NfcTypeSelector(type = scanType, enabled = !isReading, onSelect = onSelectType)
        }
        item {
            ScanCardHero(
                latestCard = latestCard,
                isScanning = isScanning,
                scanType = scanType,
                onScan = onScan,
                onOpenCard = onOpenCard,
            )
        }
        if (latestCard != null) {
            if (pinCardInfo != null && scanType != NfcScanType.FeliCa) {
                item(key = pinCardInfo) { SuzhouPINButton { pin -> onScanWithPIN(pinCardInfo, pin) } }
            }
            item {
                Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    CardDetails(latestCard, modifier = Modifier.padding(18.dp))
                }
            }
        }
    }
}

@Composable
private fun SuzhouPINButton(scan: (String) -> Unit) {
    var showing by remember { mutableStateOf(false) }
    TextButton(onClick = { showing = true }) { Text(tr("Read with wallet PIN")) }
    if (showing) {
        var pin by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showing = false },
            title = { Text(tr("Read with wallet PIN")) },
            text = {
                Column {
                    Text(tr("Enter your six-digit wallet PIN and scan the same card. An incorrect PIN can use a remaining attempt."))
                    OutlinedTextField(
                        value = pin, onValueChange = { if (it.length <= 6 && it.all { digit -> digit in '0'..'9' }) pin = it },
                        label = { Text(tr("Wallet PIN")) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        visualTransformation = PasswordVisualTransformation(),
                    )
                }
            },
            confirmButton = { TextButton(enabled = pin.length == 6, onClick = { scan(pin); showing = false }) { Text(tr("Scan")) } },
            dismissButton = { TextButton(onClick = { showing = false }) { Text(tr("Cancel")) } },
        )
    }
}

@Composable
private fun MapScreen(cards: List<SavedCardRecord>, decoder: TransactionDecoder, onOpenCard: (SavedCardRecord) -> Unit) {
    val context = LocalContext.current
    var selectedMapCardId by rememberSaveable { mutableStateOf<String?>(null) }
    var mapViewport by remember { mutableStateOf<MapViewportBounds?>(null) }
    BackHandler(enabled = selectedMapCardId != null) {
        selectedMapCardId = null
    }
    val scopedCards = remember(cards, selectedMapCardId) {
        selectedMapCardId?.let { id -> cards.filter { it.id == id } } ?: cards
    }
    val cachedMapData = remember(cards) {
        cards.mapNotNull { card -> decoder.cachedMapDataFor(card)?.let { card.id to it } }.toMap()
    }
    val mapData by produceState(initialValue = cachedMapData, cards) {
        value = withContext(Dispatchers.Default) {
            cards.associate { card -> card.id to decoder.mapDataFor(card) }
        }
    }
    val cardStationPoints = remember(cards, mapData) {
        cards.associate { card -> card.id to mapData[card.id]?.pins.orEmpty() }
    }
    val viewportCards = remember(cards, cardStationPoints, mapViewport, selectedMapCardId) {
        val cardsWithMappedTransactions = cards.filter { card ->
            cardStationPoints[card.id].orEmpty().isNotEmpty()
        }
        val inViewport = mapViewport?.let { bounds ->
            cardsWithMappedTransactions.filter { card ->
                cardStationPoints[card.id].orEmpty().any(bounds::contains)
            }
        } ?: cardsWithMappedTransactions
        val selectedCard = selectedMapCardId?.let { id -> cards.firstOrNull { it.id == id } }
        if (selectedCard != null && inViewport.none { it.id == selectedCard.id }) {
            listOf(selectedCard) + inViewport
        } else {
            inViewport
        }
    }
    val stationRoutes = remember(scopedCards, mapData) { scopedCards.flatMap { mapData[it.id]?.routes.orEmpty() } }
    val allPoints = remember(scopedCards, mapData) { scopedCards.flatMap { mapData[it.id]?.pins.orEmpty() }.distinctBy { it.code } }
    val markerCardsByPointCode = remember(scopedCards, mapData) {
        buildMap {
            scopedCards.forEach { card ->
                mapData[card.id]?.pins.orEmpty().forEach { point ->
                    putIfAbsent(point.code, card)
                }
            }
        }
    }
    val transactions = remember(scopedCards, mapData) {
        scopedCards.flatMap { card -> mapData[card.id]?.transactions.orEmpty().map { card to it } }
    }
    val recordRows = remember(transactions) {
        transactions.map { (card, tx) ->
            "${context.cardTitle(card)}: ${context.tr(tx.type)}${tx.location?.let { " · ${context.tr(it)}" } ?: ""}"
        }
    }
    val routeRows = remember(stationRoutes) {
        stationRoutes.map { it.title }
    }
    RideMapSurface(
        cards = cards,
        filterCards = viewportCards,
        selectedCardId = selectedMapCardId,
        onSelectCard = { selectedMapCardId = it },
        points = allPoints,
        stationRoutes = stationRoutes,
        markerCardsByPointCode = markerCardsByPointCode,
        records = recordRows,
        routes = routeRows,
        onOpenCard = onOpenCard,
        onViewportChanged = { mapViewport = it },
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun CardDetails(card: SavedCardRecord, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("Card details"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        DetailRow("Technology", card.technology)
        DetailRow("Family", card.cardFamily)
        DetailRow(card.identifierLabel, card.identifierValue)
        card.systemCode?.let { DetailRow("System Code", it) }
        card.selectedAID?.let { DetailRow("Selected AID", it) }
        // An Octopus – China T-Union card with a reported rate shows both balances and the rate.
        val dual = remember(card.applications) { DualCurrencyBalance.from(card.applications) }
        if (dual != null && card.visibleBalance.isNotEmpty()) DualBalanceRows(card.visibleBalance, dual)
        card.balanceScopeNote?.let {
            Text(tr(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ScreenHeader(title: String, subtitle: String? = null, subtitleMaxLines: Int = 1) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(tr(title), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
            if (subtitle != null) {
                Text(
                    tr(subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = subtitleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ScanCardHero(
    latestCard: SavedCardRecord?,
    isScanning: Boolean,
    scanType: NfcScanType,
    onScan: () -> Unit,
    onOpenCard: (SavedCardRecord) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("scan-card")
                .clickable { onScan() },
        ) {
            if (latestCard != null) {
                WalletCard(
                    card = latestCard,
                    mode = WalletCardMode.Hero,
                    modifier = Modifier.swipeUpAction { onOpenCard(latestCard) },
                )
            } else {
                EmptyWalletCard(isScanning = isScanning, scanType = scanType)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistChip(
                onClick = onScan,
                modifier = Modifier.testTag("scan-nfc"),
                label = { Text(tr(if (isScanning) "NFC active" else "NFC idle")) },
                leadingIcon = { Icon(Icons.Filled.Nfc, contentDescription = null) },
            )
            latestCard?.let {
                AssistChip(
                    onClick = { onOpenCard(it) },
                    label = { Text(tr("Details")) },
                    leadingIcon = { Icon(Icons.Filled.CreditCard, contentDescription = null) },
                )
            }
        }
    }
}

@Composable
private fun EmptyWalletCard(isScanning: Boolean, scanType: NfcScanType) {
    Surface(
        Modifier.fillMaxWidth().heightIn(min = 240.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
        ) {
            Box(
                Modifier.size(72.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Nfc, contentDescription = null, Modifier.size(34.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Text(tr(if (isScanning) "Hold card at the back top of the phone" else "Ready to Read a Card"),
                style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(
                nfcTypeLabel(scanType),
                modifier = Modifier.testTag("scan-type-caption"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(tr(label), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(tr(value), Modifier.padding(start = 16.dp), fontWeight = FontWeight.SemiBold, textAlign = TextAlign.End)
    }
}
