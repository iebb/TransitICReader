package ad.neko.cardbal.android.ui

import ad.neko.cardbal.android.data.SavedCardRecord
import ad.neko.cardbal.android.data.TransactionDecoder
import ad.neko.cardbal.android.data.TransitTransaction
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.outlined.Wallet
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val StackedSpacing = 52.dp
private val StackGap = 12.dp
private val ReorderSpacing = 8.dp
private val MaximumCardWidth = 460.dp

/** The wallet: a stack of cards that opens one at a time, beside its history on a wide screen. */
@Composable
internal fun CardsScreen(
    cards: List<SavedCardRecord>,
    decoder: TransactionDecoder,
    onOpenCard: (SavedCardRecord) -> Unit,
    onBringToFront: (String) -> Unit,
    onMove: (String, Int) -> Unit,
    onDeleteRecord: (SavedCardRecord, TransitTransaction) -> Unit,
) {
    if (cards.isEmpty()) {
        EmptyWallet()
        return
    }
    var reordering by rememberSaveable { mutableStateOf(false) }
    if (reordering) {
        ReorderCardsScreen(cards, onBack = { reordering = false }, onMove = onMove)
        return
    }
    var previewCardId by rememberSaveable { mutableStateOf<String?>(null) }
    var historyCardId by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedCard = cards.firstOrNull { it.id == previewCardId }
    BackHandler(enabled = selectedCard != null) { previewCardId = null }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 720.dp && maxWidth > maxHeight
        val select = { card: SavedCardRecord ->
            if (previewCardId == card.id) {
                previewCardId = null
            } else {
                previewCardId = card.id
                onBringToFront(card.id)
            }
        }
        if (wide) {
            Row(Modifier.fillMaxSize()) {
                CardStack(cards, selectedCard, Modifier.weight(1f).fillMaxHeight(), select, onOpenCard,
                    onShowHistory = null, onReorder = { reordering = true })
                val shown = selectedCard ?: cards.first()
                Column(Modifier.weight(1f).fillMaxHeight().padding(top = 18.dp, end = 20.dp)) {
                    Text(cardTitle(shown), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(12.dp))
                    key(shown.id) {
                        CardHistory(shown, decoder, Modifier.weight(1f), onDelete = { onDeleteRecord(shown, it) })
                    }
                }
            }
        } else {
            CardStack(cards, selectedCard, Modifier.fillMaxSize(), select, onOpenCard,
                onShowHistory = { historyCardId = it.id }, onReorder = { reordering = true })
        }
    }

    cards.firstOrNull { it.id == historyCardId }?.let { card ->
        HistorySheet(card, decoder, onDismiss = { historyCardId = null }, onDelete = { onDeleteRecord(card, it) })
    }
}

@Composable
private fun CardStack(
    cards: List<SavedCardRecord>,
    selected: SavedCardRecord?,
    modifier: Modifier,
    onSelect: (SavedCardRecord) -> Unit,
    onOpenCard: (SavedCardRecord) -> Unit,
    onShowHistory: ((SavedCardRecord) -> Unit)?,
    onReorder: () -> Unit,
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(selected?.id) { if (selected != null) scrollState.animateScrollTo(0) }
    Column(
        modifier.verticalScroll(scrollState).padding(horizontal = 20.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Cards"), Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge)
            if (cards.size > 1) {
                IconButton(onClick = onReorder) { Icon(Icons.Filled.SwapVert, contentDescription = tr("Reorder Cards")) }
            }
        }
        BoxWithConstraints(Modifier.widthIn(max = MaximumCardWidth).fillMaxWidth()) {
            val density = LocalDensity.current
            val cardHeight = maxWidth * 17f / 27f
            var actionsHeight by remember { mutableStateOf(56.dp) }
            val stack = if (selected == null) cards else cards.filter { it.id != selected.id }
            val stackTop = if (selected == null) 0.dp else cardHeight + StackGap + actionsHeight + StackGap
            val height = if (stack.isEmpty()) cardHeight + StackGap + actionsHeight else stackTop + cardHeight + StackedSpacing * (stack.size - 1)
            Box(Modifier.fillMaxWidth().height(height)) {
                cards.forEach { card ->
                    // Keyed, so a card keeps its place in the animation when the order changes.
                    key(card.id) {
                        val index = stack.indexOf(card)
                        val top = animatedTop(if (index < 0) 0.dp else stackTop + StackedSpacing * index)
                        WalletCard(card, Modifier.offset(y = top).zIndex(index + 1f)
                            // A light edge keeps neighbouring cards of one colour apart.
                            .border(0.5.dp, Color.White.copy(alpha = 0.35f), MaterialTheme.shapes.large)
                            .clickable { onSelect(card) })
                    }
                }
                if (selected != null) {
                    Row(
                        Modifier.fillMaxWidth().offset(y = cardHeight + StackGap)
                            .onSizeChanged { actionsHeight = with(density) { it.height.toDp() } },
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (onShowHistory != null) {
                            FilledTonalButton(onClick = { onShowHistory(selected) }, Modifier.weight(1f)) { Text(tr("History")) }
                        }
                        FilledTonalButton(onClick = { onOpenCard(selected) }, Modifier.weight(1f)) { Text(tr("Details")) }
                    }
                }
            }
        }
    }
}

@Composable
private fun animatedTop(target: Dp): Dp {
    val top by animateDpAsState(target, spring(dampingRatio = 0.82f, stiffness = 380f), label = "card position")
    return top
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistorySheet(
    card: SavedCardRecord,
    decoder: TransactionDecoder,
    onDismiss: () -> Unit,
    onDelete: (TransitTransaction) -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(),
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        Text(cardTitle(card), Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(12.dp))
        CardHistory(card, decoder, Modifier.padding(horizontal = 20.dp), onDelete)
    }
}

/** A card's records, newest first. Tapping one shows its details. */
@Composable
private fun CardHistory(
    card: SavedCardRecord,
    decoder: TransactionDecoder,
    modifier: Modifier = Modifier,
    onDelete: (TransitTransaction) -> Unit,
) {
    val transactions by produceState(decoder.cachedMapDataFor(card)?.transactions, card) {
        value = withContext(Dispatchers.Default) { decoder.transactionsFor(card) }
    }
    var opened by remember { mutableStateOf<TransitTransaction?>(null) }
    val rows = transactions
    LazyColumn(
        modifier.fillMaxWidth(),
        contentPadding = PaddingValues(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (rows == null) {
            item { Text(tr("Reading transactions…"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        } else if (rows.isEmpty()) {
            item {
                Text(tr("No readable transaction or transit records are stored for this card yet."),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            itemsIndexed(rows, key = { index, tx -> "$index-${tx.rawData}" }) { _, tx ->
                TransactionRow(tx, Modifier.clickable { opened = tx })
            }
        }
    }
    opened?.let { tx ->
        RecordDetailSheet(
            tx = tx,
            explanation = remember(tx) { decoder.rawExplanationFor(card, tx) },
            onDismiss = { opened = null },
            onReportStation = null,
            onDelete = {
                opened = null
                onDelete(tx)
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReorderCardsScreen(cards: List<SavedCardRecord>, onBack: () -> Unit, onMove: (String, Int) -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val currentCards by rememberUpdatedState(cards)
    var draggedId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val spacing = with(LocalDensity.current) { ReorderSpacing.roundToPx() }
    // From one row to the next, the distance a dragged card has to travel to change places.
    var rowHeight by remember { mutableIntStateOf(1) }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(tr("Reorder Cards")) },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("Back")) }
            },
        )
        LazyColumn(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 560.dp).fillMaxSize(), state = listState,
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(ReorderSpacing)) {
            itemsIndexed(cards, key = { _, card -> card.id }) { index, card ->
                val dragged = card.id == draggedId
                Surface(
                    modifier = Modifier
                        .then(if (dragged) Modifier else Modifier.animateItem())
                        .zIndex(if (dragged) 1f else 0f)
                        .graphicsLayer { translationY = if (dragged) dragOffset else 0f }
                        .onSizeChanged { rowHeight = it.height + spacing }
                        .semantics(mergeDescendants = true) {
                            customActions = listOfNotNull(
                                CustomAccessibilityAction(context.tr("Move Up")) { onMove(card.id, index - 1); true }.takeIf { index > 0 },
                                CustomAccessibilityAction(context.tr("Move Down")) { onMove(card.id, index + 1); true }.takeIf { index < cards.lastIndex },
                            )
                        },
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.medium,
                    shadowElevation = if (dragged) 6.dp else 0.dp,
                ) {
                    Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CardThumbnail(card)
                        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                            Text(cardTitle(card), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            // Enough to tell two of the same card apart, unless numbers are hidden.
                            val number = card.privacyFormattedSerialNumber(DisplaySettings.serialNumberMode.coerceAtLeast(1))
                            if (number.isNotEmpty() && !card.finalHideSerialNumber) {
                                Text(number, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Box(
                            Modifier.size(56.dp).pointerInput(card.id) {
                                detectDragGestures(
                                    onDragStart = { draggedId = card.id; dragOffset = 0f },
                                    onDragEnd = { draggedId = null },
                                    onDragCancel = { draggedId = null },
                                ) { change, amount ->
                                    change.consume()
                                    dragOffset += amount.y
                                    val from = currentCards.indexOfFirst { it.id == card.id }
                                    val step = if (dragOffset > rowHeight / 2f) 1 else if (dragOffset < -rowHeight / 2f) -1 else 0
                                    if (step != 0 && from + step in currentCards.indices) {
                                        // Hold the scroll position: the list would otherwise follow its first row.
                                        listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
                                        onMove(card.id, from + step)
                                        dragOffset -= step * rowHeight
                                    }
                                }
                            },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Filled.DragHandle, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyWallet() {
    Column(
        Modifier.fillMaxSize().padding(40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Icon(Icons.Outlined.Wallet, contentDescription = null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(tr("No Cards Yet"), style = MaterialTheme.typography.headlineSmall)
        Text(tr("Scan a physical card once and it will appear here."), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}
