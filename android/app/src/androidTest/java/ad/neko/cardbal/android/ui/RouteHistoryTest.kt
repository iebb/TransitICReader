package ad.neko.cardbal.android.ui

import android.graphics.Bitmap
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.platform.app.InstrumentationRegistry
import ad.neko.cardbal.android.BuildConfig
import ad.neko.cardbal.android.data.SavedCardColor
import ad.neko.cardbal.android.data.SavedCardRecord
import ad.neko.cardbal.android.data.TransactionCategory
import ad.neko.cardbal.android.data.TransactionDecoder
import ad.neko.cardbal.android.data.TransitApplication
import ad.neko.cardbal.android.data.TransitTransaction
import ad.neko.cardbal.android.data.formatTransactionAmount
import ad.neko.cardbal.android.data.withApplications
import java.io.File
import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** QA only: a clean English debug emulator. No wallet, sample import, scan or network. */
class RouteHistoryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    // Fictional SFI 1E buses: line at 10, fare and balance at 17, BCD time at 25, city at 32.
    private fun bus(type: String, city: String, line: String, stamp: String, fare: String, balance: String) =
        type + "00".repeat(8) + "02" + line + "00".repeat(5) + fare + balance + stamp + city + "00".repeat(14)

    private val taiyuan = listOf(
        bus("06", "1610", "0012", "20260106120000", "00000064", "000007D0"),
        bus("03", "1610", "001B", "20260105110000", "00000064", "00000834"),
    )
    private val shanghai = listOf(
        bus("02", "2900", "1151", "20260104100000", "000000C8", "00000834"),
        bus("04", "2900", "1152", "20260103090000", "0000012C", "000008FC"),
    )
    // Same SFI 18 debit in both the positive and negative cases. Only the ride supplies a route.
    private val debit = "0001000000" + "00000064" + "06" + "00".repeat(6) + "20260106120000"

    private fun show(rides: List<String>, payments: List<String>): List<TransitTransaction> {
        check(BuildConfig.DEBUG && Build.HARDWARE in setOf("goldfish", "ranchu"))
        val saved = SavedCardRecord(
            id = "test:routes", cardFamily = "China T-Union", technology = "ISO7816", selectedAID = "A000000632010105",
            identifierLabel = "", identifierValue = "", rawIdentifierValue = "", isUsingImage = false,
            color = SavedCardColor.Black, scannedAt = Instant.parse("2026-01-07T00:00:00Z"),
            rawTransitHistory = rides, rawTransactions = payments,
        )
        // Decode the application first, then reconcile the combined history (including any enriched debit).
        val card = saved.withApplications(listOf(TransitApplication.fromSaved(saved)))
        val activity = compose.activity
        val decoder = TransactionDecoder(activity)
        val data = decoder.mapDataFor(card)
        assertTrue(data.pins.isEmpty() && data.routes.isEmpty())
        compose.runOnUiThread { activity.enableEdgeToEdge() }
        compose.setContent {
            CardBalTheme {
                Surface(Modifier.fillMaxSize()) {
                    CardDetailScreen(
                        card = card, transactions = data.transactions, routePoints = data.pins, routes = data.routes,
                        rawExplanationFor = { decoder.rawExplanationFor(card, it) },
                        onBack = {}, onCustomize = {}, onDelete = {},
                        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)),
                    )
                }
            }
        }
        // The Transit records heading follows the card, customize action, counts and empty map.
        compose.onNode(hasScrollAction()).performScrollToIndex(4)
        compose.onNodeWithText("Transit records").assertIsDisplayed()
        return data.transactions
    }

    // Accessibility text alone can include characters lost to ellipsis or clipped below the row.
    private fun readable(node: SemanticsNodeInteraction): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        val layout = results.single()
        val bounds = node.fetchSemanticsNode().boundsInRoot
        assertEquals(layout.layoutInput.text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        for (line in 0 until layout.lineCount) {
            assertFalse(layout.isLineEllipsized(line))
            assertTrue(layout.getLineLeft(line) >= -1f && layout.getLineRight(line) <= bounds.width + 1f)
            assertTrue(layout.getLineBottom(line) <= bounds.height + 1f)
        }
        return layout
    }

    private fun row(tx: TransitTransaction, city: String, name: String, wraps: Boolean = false): SemanticsNodeInteraction {
        val wrapped = "$city\nRoute $name"
        val caption = hasText("$city · Route $name") or hasText(wrapped)
        val row = hasClickAction() and hasAnyDescendant(caption)
        val label = compose.onNode(caption, useUnmergedTree = true)
        val layout = readable(label)
        val event = readable(compose.onNode(hasAnyAncestor(row) and hasText(tx.type), useUnmergedTree = true))
        for (line in 0 until event.lineCount) {
            val lineText = tx.type.substring(event.getLineStart(line), event.getLineEnd(line, visibleEnd = true))
            assertTrue(lineText.trim().length > 1)
        }
        if (wraps) {
            assertEquals(wrapped, layout.layoutInput.text.text)
            assertTrue(layout.lineCount > 1)
            assertTrue(layout.getBoundingBox(wrapped.lastIndex).width > 0f)
        }
        val fare = compose.onNode(hasAnyAncestor(row) and hasText(formatTransactionAmount(tx)), useUnmergedTree = true)
        assertEquals(1, readable(fare).lineCount)
        val captionBounds = label.fetchSemanticsNode().boundsInRoot
        val fareBounds = fare.fetchSemanticsNode().boundsInRoot
        assertTrue(captionBounds.top >= fareBounds.bottom || captionBounds.right <= fareBounds.left)
        return compose.onNode(row, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun detail(city: String, name: String, code: String) {
        // Scope to the opened sheet, not the still-visible row behind it.
        val location = hasText("Location Code: $code")
        compose.onNode(location).assertIsDisplayed()
        val sheet = hasScrollAction() and hasAnyDescendant(location)
        for (text in listOf("City", city, "Route", name)) {
            readable(compose.onNode(hasAnyAncestor(sheet) and hasText(text), useUnmergedTree = true))
        }
    }

    @Test
    fun mergedTaiyuanDebitKeepsRouteInHistoryAndDetail() {
        val transactions = show(taiyuan, listOf(debit))
        assertEquals(listOf(debit, taiyuan[1]), transactions.map { it.rawData })
        val merged = transactions.first()
        assertEquals(TransactionCategory.bus, merged.category)
        assertEquals(2000L, merged.balanceAfter)
        val trip = row(merged, "太原市", "13")
        row(transactions[1], "太原市", "1")
        capture("01-taiyuan-history.png")
        trip.performClick()
        detail("太原市", "13", "1610 00120000000000")
        capture("02-merged-detail.png")
    }

    @Test
    fun shanghaiSuffixesAndFaresFitAtLargeText() {
        val config = compose.activity.resources.configuration
        assertEquals(320, config.screenWidthDp)
        assertEquals(1.5f, config.fontScale, 0.001f)
        val transactions = show(shanghai, emptyList())
        assertEquals(shanghai, transactions.map { it.rawData })
        row(transactions[0], "上海市", "国际旅游度假区1", wraps = true)
        val second = row(transactions[1], "上海市", "国际旅游度假区2", wraps = true)
        capture("03-shanghai-large.png")
        second.performClick()
        detail("上海市", "国际旅游度假区2", "2900 11520000000000")
    }

    @Test
    fun debitAloneHasNoRoute() {
        val purchase = show(emptyList(), listOf(debit)).single()
        assertEquals(TransactionCategory.purchase, purchase.category)
        assertEquals(debit, purchase.rawData)
        val row = compose.onNode(hasClickAction() and hasText("Single Purchase")).assertIsDisplayed()
        compose.onNodeWithText("Route", substring = true).assertDoesNotExist()
        row.performClick()
        compose.onNodeWithText("Check any prefilled code", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Route", substring = true).assertDoesNotExist()
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val automation = instrumentation.uiAutomation
        automation.waitForIdle(500, 5_000)
        val directory = File(instrumentation.targetContext.filesDir, "route-check").apply { mkdirs() }
        val image = checkNotNull(automation.takeScreenshot())
        try {
            File(directory, name).outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
    }
}
