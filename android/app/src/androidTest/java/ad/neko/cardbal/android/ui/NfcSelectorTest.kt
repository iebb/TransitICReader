package ad.neko.cardbal.android.ui

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import ad.neko.cardbal.android.BuildConfig
import ad.neko.cardbal.android.MainActivity
import ad.neko.cardbal.android.R
import ad.neko.cardbal.android.data.CardBackupData
import ad.neko.cardbal.android.data.SavedCardColor
import ad.neko.cardbal.android.data.SavedCardRecord
import ad.neko.cardbal.android.nfc.DeveloperModePreferences
import ad.neko.cardbal.android.nfc.NfcScanType
import ad.neko.cardbal.android.nfc.NfcScanType.All
import ad.neko.cardbal.android.nfc.NfcScanType.FeliCa
import ad.neko.cardbal.android.nfc.NfcScanType.Iso14443
import java.io.File
import kotlinx.datetime.Instant
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class NfcSelectorTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val selector get() = compose.onNodeWithTag("nfc-type")
    private val hero get() = compose.onNodeWithTag("scan-card")
    private val caption get() = compose.onNodeWithTag("scan-type-caption", useUnmergedTree = true)
    private val chip get() = compose.onNodeWithTag("scan-nfc")

    private fun tab(key: String) = compose.onNode(hasText(context.tr(key)) and isSelectable())
    private fun option(type: NfcScanType) = compose.onNodeWithTag("nfc-type-${type.name}")
    private fun label(type: NfcScanType) = when (type) {
        All -> context.tr("All Protocols")
        FeliCa -> context.getString(R.string.nfc_felica_only)
        Iso14443 -> context.getString(R.string.nfc_iso14443_only)
    }

    // Match MainActivity's sample-mode gate. Never launch a build that ignores the extra.
    private fun withSamples(vararg cards: SavedCardRecord, test: () -> Unit) {
        assumeTrue("Requires a Debug emulator", BuildConfig.DEBUG && Build.HARDWARE in setOf("goldfish", "ranchu"))
        val file = File(context.filesDir, "development/sample-wallet.json")
        val previous = file.takeIf { it.isFile }?.readBytes()
        val prefs = context.getSharedPreferences(DeveloperModePreferences.PREFERENCES, Context.MODE_PRIVATE)
        val hadScanSetting = prefs.contains("scanOnLaunch")
        GeneralSettings.load(context)
        val scanOnLaunch = GeneralSettings.scanOnLaunch
        try {
            GeneralSettings.updateScanOnLaunch(false)
            file.parentFile!!.mkdirs()
            file.writeText(Json.encodeToString(CardBackupData(cards = cards.toList())))
            test()
        } finally {
            GeneralSettings.updateScanOnLaunch(scanOnLaunch)
            if (!hadScanSetting) prefs.edit().remove("scanOnLaunch").apply()
            if (previous != null) file.writeBytes(previous) else file.delete()
        }
    }

    private fun launch() = ActivityScenario.launch<MainActivity>(
        // MainActivity is singleTop and chooses its wallet in onCreate, not onNewIntent.
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("cardbal.developmentSamples", true),
    )

    private fun capture(name: String) {
        compose.waitForIdle()
        // Include the popup window and allow window transitions to finish, not just recomposition.
        val automation = instrumentation.uiAutomation
        automation.waitForIdle(500, 5_000)
        val directory = File(context.filesDir, "nfc-check").apply { mkdirs() }
        val image = checkNotNull(automation.takeScreenshot())
        try {
            File(directory, name).outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
    }

    private fun openMenu(selected: NfcScanType) {
        selector.performClick()
        NfcScanType.entries.forEach { type ->
            val row = option(type).assertIsDisplayed().assertHasClickAction().assertTextEquals(label(type))
            if (type == selected) row.assertIsSelected() else row.assertIsNotSelected()
        }
    }

    private fun assertSelector(type: NfcScanType) {
        tab("Scan").assertIsSelected()
        option(All).assertDoesNotExist()
        selector.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            .assertTextEquals(context.getString(R.string.nfc_type), label(type))
    }

    private fun assertIdle(type: NfcScanType, status: String = "Ready to scan.") {
        assertSelector(type)
        // On an emulator even an unwanted start() leaves the chip idle, but changes the status.
        compose.onNodeWithText(context.tr(status)).assertIsDisplayed()
        hero.assertIsDisplayed().assertHasClickAction()
        chip.assertIsDisplayed().assertHasClickAction().assertTextEquals(context.tr("NFC idle"))
    }

    private fun assertEmpty(type: NfcScanType) {
        assertIdle(type)
        caption.assertIsDisplayed().assertTextEquals(label(type))
    }

    @Test
    fun choosingProtocolsAndDismissingWithBackLeaveScanningIdle() = withSamples {
        launch().use {
            assertEmpty(All)
            capture("01-scan.png")
            openMenu(All)
            option(FeliCa).performClick()
            assertEmpty(FeliCa)

            openMenu(FeliCa)
            capture("02-menu.png")
            pressBack()
            assertEmpty(FeliCa)
            capture("03-felica.png")

            // Inject through Android, not Compose: the popup lives in a separate window.
            // A tap on the exposed bottom of the card should dismiss without scanning.
            val card = hero.fetchSemanticsNode().boundsInWindow
            openMenu(FeliCa)
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    card.center.x, card.bottom - card.height * .15f, 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
                } finally {
                    event.recycle()
                }
            }
            assertEmpty(FeliCa)
            openMenu(FeliCa)
            option(FeliCa).performClick()
            assertEmpty(FeliCa)

            openMenu(FeliCa)
            option(Iso14443).performClick()
            assertEmpty(Iso14443)
            openMenu(Iso14443)
            option(All).performClick()
            assertEmpty(All)
        }
    }

    @Test
    fun selectionSurvivesTabsPauseAndRecreationButNotANewActivity() = withSamples {
        launch().use { scenario ->
            openMenu(All)
            option(Iso14443).performClick()
            assertEmpty(Iso14443)
            tab("Cards").performClick()
            tab("Cards").assertIsSelected()
            selector.assertDoesNotExist()
            tab("Scan").performClick()
            assertEmpty(Iso14443)

            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertEmpty(Iso14443)
            scenario.recreate()
            assertEmpty(Iso14443)
        }
        launch().use { assertEmpty(All) }
    }

    @Test
    fun heroAndChipAttemptScanningButStayIdleWithoutNfc() = withSamples {
        launch().use { scenario ->
            openMenu(All)
            option(FeliCa).performClick()
            assertEmpty(FeliCa)
            hero.performTouchInput { click() }
            assertIdle(FeliCa, "NFC is not available.")

            // Reset the status so a no-op chip would fail the second assertion.
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertEmpty(FeliCa)
            chip.performTouchInput { click() }
            assertIdle(FeliCa, "NFC is not available.")
        }
    }

    @Test
    fun isoSelectionDoesNotRelabelSavedFelicaCardOrBreakSwipeToDetails() {
        val card = SavedCardRecord(
            id = "sample:ui:nfc",
            customTitle = "Sample pass",
            cardFamily = "Test transit",
            technology = "FeliCa",
            identifierLabel = "IDm",
            rawIdentifierValue = "0102030405060708",
            identifierValue = "0102030405060708",
            balanceText = "¥420",
            scannedAt = Instant.parse("2026-01-01T00:00:00Z"),
            color = SavedCardColor(0.15, 0.29, 0.53),
        )
        withSamples(card) {
            launch().use {
                openMenu(All)
                option(Iso14443).performClick()
                assertIdle(Iso14443)
                caption.assertDoesNotExist()
                hero.assertTextContains(card.displayTitle).assertTextContains(card.visibleBalance)
                capture("04-saved-iso.png")

                val list = compose.onNode(hasScrollAction())
                list.performScrollToNode(hasText(card.identifierValue))
                for (value in listOf(card.technology, card.cardFamily, card.identifierValue)) {
                    compose.onNodeWithText(context.tr(value)).assertIsDisplayed()
                }
                list.performScrollToIndex(0)
                hero.performTouchInput { swipeUp() }
                compose.onNodeWithContentDescription(context.tr("Back")).assertIsDisplayed()
                compose.onNodeWithText(card.visibleBalance).assertIsDisplayed()
                selector.assertDoesNotExist()
                pressBack()
                assertIdle(Iso14443)
                hero.assertTextContains(card.displayTitle)
            }
        }
    }

    private fun assertReadable(rowTag: String, text: String) {
        val node = compose.onNode(hasAnyAncestor(hasTestTag(rowTag)) and hasText(text), useUnmergedTree = true)
        assertLinesFit(node, text)
    }

    private fun assertLinesFit(node: SemanticsNodeInteraction, text: String) {
        // A semantics layout can report overflow even for a short label. Check the
        // actual line extents against the visible node, not its intrinsic paragraph size.
        val layouts = mutableListOf<TextLayoutResult>()
        node.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val bounds = node.fetchSemanticsNode().boundsInRoot
        assertEquals(text, layout.layoutInput.text.text)
        assertTrue(layout.lineCount > 0)
        assertEquals(text.length, layout.getLineEnd(layout.lineCount - 1))
        for (line in 0 until layout.lineCount) {
            assertFalse(layout.isLineEllipsized(line))
            // Allow one physical pixel for the rounded dimensions of the placed Text.
            assertTrue(layout.getLineLeft(line) >= -1f)
            assertTrue(layout.getLineRight(line) <= bounds.width + 1f)
            assertTrue(layout.getLineBottom(line) <= bounds.height + 1f)
        }
        val digits = text.indexOf("14443")
        if (digits >= 0) assertEquals(layout.getLineForOffset(digits), layout.getLineForOffset(digits + 4))
    }

    @Test
    fun narrowLargeText() {
        val arguments = InstrumentationRegistry.getArguments()
        if (arguments.getString("narrow") != "true") return
        assumeTrue(Build.VERSION.SDK_INT >= 33)
        withSamples {
            val locales = context.getSystemService(LocaleManager::class.java)!!
            val original = locales.applicationLocales
            try {
                val locale = arguments.getString("language", "en")
                locales.applicationLocales = LocaleList.forLanguageTags(locale)
                instrumentation.waitForIdleSync()
                launch().use { scenario ->
                    scenario.onActivity {
                        val config = it.resources.configuration
                        assertEquals(locale.substringBefore('-'), config.locales[0].language)
                        assertTrue(config.screenWidthDp <= 320)
                        assertEquals(1.5f, config.fontScale, 0.001f)
                        assertEquals(arguments.getString("dark") == "true",
                            config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
                    }
                    openMenu(All)
                    option(Iso14443).performClick()
                    assertSelector(Iso14443)
                    caption.assertTextEquals(label(Iso14443))
                    capture("05-large.png")
                    openMenu(Iso14443)
                    capture("06-large-menu.png")
                    NfcScanType.entries.forEach { assertReadable("nfc-type-${it.name}", label(it)) }
                    pressBack()
                    assertSelector(Iso14443)
                    assertReadable("nfc-type", context.getString(R.string.nfc_type))
                    assertReadable("nfc-type", label(Iso14443))
                    val ready = context.tr("Ready to scan.")
                    assertLinesFit(compose.onNodeWithText(ready), ready)
                    // The chip can start below the fold, but must remain reachable.
                    chip.performScrollTo().assertIsDisplayed().assertHasClickAction()
                    assertLinesFit(caption, label(Iso14443))
                }
            } finally {
                locales.applicationLocales = original
            }
        }
    }
}
