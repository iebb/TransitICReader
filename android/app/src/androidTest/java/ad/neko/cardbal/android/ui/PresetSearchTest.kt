package ad.neko.cardbal.android.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.LocaleManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.LocaleList
import android.provider.Settings
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import ad.neko.cardbal.android.BuildConfig
import ad.neko.cardbal.android.data.RemoteCardFaces
import ad.neko.cardbal.android.data.RemoteFaceManifest
import ad.neko.cardbal.android.data.SavedCardColor
import ad.neko.cardbal.android.data.SavedCardRecord
import ad.neko.cardbal.android.data.withFaceChoice
import java.io.File
import java.io.IOException
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import kotlin.math.abs
import kotlinx.datetime.Instant
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** One clean debug process per locale. Never launches MainActivity, a wallet or a photo picker. */
class PresetSearchTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var localized: Context
    private val automation get() = instrumentation.uiAutomation
    private val arguments = InstrumentationRegistry.getArguments()
    private val language = arguments.getString("language", "en").substringBefore('-')
    private val compact = arguments.getString("compact") == "true"
    private val choices = mutableListOf<String?>()
    private val faceColors = mutableMapOf<String, Int>()
    private val suica = RemoteFaceManifest.token("jp/suica", "default")
    private val sakura = RemoteFaceManifest.token("jp/suica", "welcome-sakura")
    private val adult = RemoteFaceManifest.token("hk/octopus", "default")
    private val child = RemoteFaceManifest.token("hk/octopus", "child")
    private val childText = RemoteFaceManifest.token("hk/octopus", "child-text")
    private val tmoney = RemoteFaceManifest.token("kr/tmoney", "default")
    private val childNames = names("Standard Child", "一般小児用", "일반 어린이용", "普通小童")
    private val childTextNames = names("With text: Standard Child", "文字あり：一般小児用", "텍스트 포함: 일반 어린이용", "文字版：普通小童")
    private val blossomNames = names("Welcome Suica (cherry blossoms)", "Welcome Suica（桜）", "웰컴 스이카 (벚꽃)", "Welcome Suica（樱花）")

    private fun names(en: String, ja: String, ko: String, zh: String) =
        mapOf("en" to en, "ja" to ja, "ko" to ko, "zh" to zh)

    // Only CI's verified test-APK assets are used. Keep the catalog small and fill in missing
    // localized names for cross-language matches; the pixels and published design IDs are real.
    private fun seedCatalog() {
        val directory = File(context.filesDir, "RemoteFaces")
        check(!File(context.filesDir, "CardFaces").exists() && directory.mkdir())
        fun design(token: String, name: Map<String, String>? = null): RemoteFaceManifest.Design {
            val path = token.removePrefix("remote.").removeSuffix(".png").replace('.', '/') + ".png"
            val png = instrumentation.context.assets.open("qa-presets/$path").use { it.readBytes() }
            File(directory, token).writeBytes(png)
            return RemoteFaceManifest.Design(
                id = path.substringAfterLast('/').removeSuffix(".png"), name = name, file = "faces/$path",
                sha256 = RemoteCardFaces.sha256(png), bytes = png.size,
            )
        }
        val catalog = RemoteFaceManifest(RemoteFaceManifest.SUPPORTED_SCHEMA_VERSION, cards = listOf(
            RemoteFaceManifest.Card(
                "jp/suica", names("Suica", "Suica", "스이카", "Suica"), names("Tokyo", "東京", "도쿄", "东京"),
                match = RemoteFaceManifest.Match(families = listOf("suica")),
                designs = listOf(design(suica), design(sakura, blossomNames)),
            ),
            RemoteFaceManifest.Card(
                "hk/octopus", names("Octopus", "オクトパス", "옥토퍼스", "八达通") + ("zh-Hant" to "八達通"),
                names("Hong Kong", "香港", "홍콩", "香港"),
                designs = listOf(
                    design(adult, names("Standard Adult", "一般大人用", "일반 성인용", "普通成人")),
                    design(child, childNames),
                    design(childText, childTextNames),
                ),
            ),
            RemoteFaceManifest.Card(
                "kr/tmoney", names("T-money", "ティーマネー", "티머니", "T-money"), names("Seoul", "ソウル", "서울", "首尔"),
                designs = listOf(design(tmoney)),
            ),
        ))
        File(directory, "manifest.json").writeText(RemoteFaceManifest.json.encodeToString(catalog))
        val faces = RemoteCardFaces.get(context)
        check(faces.manifest.value == catalog)
        for (entry in catalog.entries) {
            val image = checkNotNull(faces.cachedFace(entry.token))
            // Use a common saturated color rather than a single point that could land on lettering.
            val samples = mutableMapOf<Int, Int>()
            for (y in 0 until image.height step 12) for (x in 0 until image.width step 12) {
                val c = image.getPixel(x, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                if (Color.alpha(c) == 255 && maxOf(r, g, b) - minOf(r, g, b) > 40) {
                    samples[c] = 1 + (samples[c] ?: 0)
                }
            }
            faceColors[entry.token] = samples.maxBy { it.value }.key
            image.recycle()
        }
    }

    private fun showPicker(activity: ComponentActivity) {
        localized = activity
        val fake = SavedCardRecord(
            id = "sample:preset-search", cardFamily = "Suica", technology = "FeliCa",
            identifierLabel = "IDm", rawIdentifierValue = "0000000000000000", identifierValue = "0000000000000000",
            scannedAt = Instant.fromEpochSeconds(0), color = SavedCardColor.Black,
        )
        activity.setContent {
            CardBalTheme {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.padding(20.dp), contentAlignment = Alignment.BottomCenter) {
                        var card by remember { mutableStateOf(fake) }
                        CardFacePicker(card, onSelectFace = {
                            choices.add(it)
                            card = card.withFaceChoice(it)
                        })
                    }
                }
            }
        }
    }

    private val search get() = compose.onNodeWithTag("card-face.search")
    private val clear get() = compose.onNodeWithTag("card-face.search.clear")
    private val empty get() = compose.onNodeWithTag("card-face.search.empty")
    private fun tile(token: String) = compose.onNodeWithTag("card-face.preset.$token")
    private fun tab(key: String) = compose.onNode(hasText(translated(key)) and isSelectable())
    private fun translated(key: String) = localized.tr(key).also {
        assertTrue(it.isNotBlank())
        if (language == "en") assertEquals(key, it) else assertTrue(it != key)
    }

    private fun assertQuery(value: String) {
        val field = search.assertIsDisplayed().assertIsEnabled().assert(hasSetTextAction())
        val label = translated("Search presets")
        field.assert(hasContentDescription(label) or hasText(label))
        assertEquals(value, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        if (value.isEmpty()) {
            clear.assertDoesNotExist()
            empty.assertDoesNotExist()
            compose.onNodeWithText(translated("Card name, city or design"), useUnmergedTree = true).assertIsDisplayed()
        } else {
            clear.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                .assert(hasContentDescription(translated("Clear search")))
        }
    }

    // Semantics text alone also passes when Material has ellipsized or clipped the placeholder.
    private fun assertPlaceholderFits() {
        val expected = translated("Card name, city or design")
        if (language == "ja") assertEquals("カード名、都市名、デザイン名", expected)
        val text = compose.onNodeWithText(expected, useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        text.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val node = text.fetchSemanticsNode()
        val visible = node.boundsInRoot.intersect(search.fetchSemanticsNode().boundsInRoot)
        val origin = node.positionInRoot
        assertEquals(expected, layout.layoutInput.text.text)
        assertTrue(layout.lineCount > 0)
        assertEquals(expected.length, layout.getLineEnd(layout.lineCount - 1))
        for (line in 0 until layout.lineCount) {
            assertTrue(!layout.isLineEllipsized(line))
            // Permit a single pixel for fractional text placement and rounding.
            assertTrue(origin.x + layout.getLineLeft(line) >= visible.left - 1f)
            assertTrue(origin.x + layout.getLineRight(line) <= visible.right + 1f)
            assertTrue(origin.y + layout.getLineTop(line) >= visible.top - 1f)
            assertTrue(origin.y + layout.getLineBottom(line) <= visible.bottom + 1f)
        }
        if (language == "ja") {
            for (offset in expected.indexOf("デザイン名") until expected.length) {
                val glyph = layout.getBoundingBox(offset)
                assertTrue(glyph.width > 0f && glyph.height > 0f)
                assertTrue(origin.x + glyph.left >= visible.left - 1f && origin.x + glyph.right <= visible.right + 1f)
                assertTrue(origin.y + glyph.top >= visible.top - 1f && origin.y + glyph.bottom <= visible.bottom + 1f)
            }
        }
    }

    private fun open() {
        compose.onNode(hasText(translated("Card Face")) and hasClickAction()).performClick()
        tab("Presets").assertIsSelected()
        assertQuery("")
    }

    private fun filter(value: String, vararg expected: String) {
        search.performTextReplacement(value)
        assertQuery(value)
        if (expected.isEmpty()) {
            empty.assertIsDisplayed()
            compose.onNodeWithText(translated("No matching presets")).assertIsDisplayed()
        } else {
            empty.assertDoesNotExist()
            // The second row can be below the fold on a 320 dp device.
            tile(expected.first()).assertIsDisplayed().assertHasClickAction()
            if (!compact && expected.size > 1) tile(expected[1]).assertIsDisplayed().assertHasClickAction()
        }
        for (token in faceColors.keys) if (token !in expected) tile(token).assertDoesNotExist()
        compose.runOnIdle { assertTrue(choices.isEmpty()) }
    }

    private fun waitForKeyboard() {
        search.assertIsFocused()
        compose.waitUntil(timeoutMillis = 10_000) {
            automation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }
    }

    // Sample the actual device frame, not the cache: wait for asynchronous art to replace blank tiles.
    private fun Bitmap.containsArt(color: Int, column: IntRange): Boolean {
        var hits = 0
        for (y in 0 until height step 12) for (x in column step 12) {
            val sample = getPixel(x, y)
            if (abs(Color.red(sample) - Color.red(color)) <= 8 &&
                abs(Color.green(sample) - Color.green(color)) <= 8 &&
                abs(Color.blue(sample) - Color.blue(color)) <= 8) {
                hits += 1
                if (hits >= 30) return true
            }
        }
        return false
    }

    private fun capture(name: String, vararg visibleArt: String) {
        compose.waitForIdle()
        automation.waitForIdle(400, 5_000)
        // Both child variants have the same palette. Require the color in each tile's own
        // column, so an already loaded neighbor cannot conceal a blank preview.
        val columns = visibleArt.associateWith { token ->
            val bounds = tile(token).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            bounds.left.toInt() until bounds.right.toInt()
        }
        val file = File(context.filesDir, "preset-check/$name.png")
        file.parentFile!!.mkdirs()
        compose.waitUntil(timeoutMillis = 10_000) {
            val frame = checkNotNull(automation.takeScreenshot())
            try {
                val pixels = if (frame.config == Bitmap.Config.HARDWARE) {
                    checkNotNull(frame.copy(Bitmap.Config.ARGB_8888, false))
                } else frame
                val ready = columns.all { (token, column) -> pixels.containsArt(faceColors.getValue(token), column) }
                if (pixels !== frame) pixels.recycle()
                if (ready) file.outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                ready
            } finally {
                frame.recycle()
            }
        }
    }

    private fun captureUnfiltered(name: String) {
        tile(suica).assertIsDisplayed().assertIsSelected()
        if (compact) capture(name, suica) else capture(name, suica, sakura)
        assertPlaceholderFits()
    }

    @Test
    fun searchPresets() {
        assumeTrue(arguments.getString("presetQa") == "true" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT >= 33 && Build.HARDWARE in setOf("goldfish", "ranchu"))
        check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
        // The real picker forces a refresh even with a warm cache. Fail locally before DNS or sockets.
        // This factory is process-wide, so CI runs just this method in a fresh process each time.
        val offline = object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = throw IOException("Offline QA")
        }
        URL.setURLStreamHandlerFactory { if (it == "https" || it == "http") offline else null }
        automation.serviceInfo = checkNotNull(automation.serviceInfo).apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        context.getSystemService(LocaleManager::class.java)!!.applicationLocales =
            LocaleList.forLanguageTags(arguments.getString("language", "en"))
        instrumentation.waitForIdleSync()
        seedCatalog()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val config = activity.resources.configuration
                assertEquals(language, config.locales[0].language)
                if (compact) assertEquals(320, config.screenWidthDp) else assertTrue(config.screenWidthDp > 320)
                showPicker(activity)
            }
            open()
            if (!compact) {
                compose.onNodeWithText(translated("For This Card")).assertIsDisplayed()
                compose.onNodeWithText(translated("Other Presets")).assertIsDisplayed()
            }
            captureUnfiltered("01-baseline")

            filter("Ｓｕｉｃａ", suica, sakura)
            tile(suica).assertIsSelected()
            filter("suica 桜", sakura)
            tile(sakura).assertIsNotSelected().assertTextContains(blossomNames.getValue(language))
            capture("02-blossom", sakura)
            for (name in listOf("Gallery", "Take a Photo")) {
                tab(name).performClick()
                tab(name).assertIsSelected()
                search.assertDoesNotExist()
            }
            tab("Presets").performClick()
            assertQuery("suica 桜")
            tile(sakura).assertIsDisplayed().assertIsNotSelected()
            tile(suica).assertDoesNotExist()
            compose.onNodeWithContentDescription(translated("Close")).performClick()
            search.assertDoesNotExist()
            open()
            tile(suica).assertIsSelected()

            filter("티머니", tmoney)
            filter("八達通", adult, child, childText)
            filter("香港 child text", childText)
            tile(childText).assertIsNotSelected().assertTextContains(childTextNames.getValue(language))
            filter("香港 child", child, childText)
            tile(child).assertIsNotSelected().assertTextContains(childNames.getValue(language))
            if (compact) {
                capture("03-other", child)
            } else {
                tile(childText).assertIsNotSelected().assertTextContains(childTextNames.getValue(language))
                capture("03-other", child, childText)
            }

            search.performTouchInput { click() }
            waitForKeyboard()
            filter("zzzzzz")
            waitForKeyboard()
            capture("04-empty")
            clear.performTouchInput { click() }
            assertQuery("")
            captureUnfiltered("05-cleared")

            filter("香港 child", child, childText)
            tile(child).performScrollTo().assertIsDisplayed().assertIsNotSelected().performTouchInput { click() }
            search.assertDoesNotExist()
            compose.runOnIdle { assertTrue(choices.size == 1 && choices.single() == child) }
            open()
            tile(suica).assertIsNotSelected()
            search.performTextReplacement("香港 child")
            tile(child).assertIsDisplayed().assertIsSelected()
            compose.runOnIdle { assertEquals(1, choices.size) }
        }
    }
}
