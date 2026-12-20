package ad.neko.cardbal.android.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.LocaleManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import ad.neko.cardbal.android.BuildConfig
import ad.neko.cardbal.android.R
import ad.neko.cardbal.android.data.RemoteCardFaces
import ad.neko.cardbal.android.data.RemoteFaceManifest
import ad.neko.cardbal.android.data.SavedCardColor
import ad.neko.cardbal.android.data.SavedCardRecord
import ad.neko.cardbal.android.data.withFaceChoice
import java.io.ByteArrayOutputStream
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
    private val sakura = RemoteFaceManifest.token("jp/suica", "sakura")
    private val adult = RemoteFaceManifest.token("hk/octopus", "default")
    private val child = RemoteFaceManifest.token("hk/octopus", "child")
    private val tmoney = RemoteFaceManifest.token("kr/tmoney", "default")
    private val childNames = names("Child", "こども", "어린이", "儿童")

    private fun names(en: String, ja: String, ko: String, zh: String) =
        mapOf("en" to en, "ja" to ja, "ko" to ko, "zh" to zh)

    // Make the synthetic blossom variant visually distinct without importing any other artwork.
    private fun blossomPng(original: ByteArray): ByteArray {
        val options = BitmapFactory.Options().apply { inMutable = true; inSampleSize = 2 }
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(original, 0, original.size, options))
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        for ((i, color) in pixels.withIndex()) {
            if (Color.green(color) > Color.red(color) + 20) pixels[i] = Color.rgb(242, 137, 173)
        }
        bitmap.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val output = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        bitmap.recycle()
        return output.toByteArray()
    }

    private fun seedCatalog() {
        val directory = File(context.filesDir, "RemoteFaces")
        check(!File(context.filesDir, "CardFaces").exists() && directory.mkdir())
        fun design(token: String, name: Map<String, String>, drawable: Int): RemoteFaceManifest.Design {
            val original = context.resources.openRawResource(drawable).use { it.readBytes() }
            val png = if (token == sakura) blossomPng(original) else original
            File(directory, token).writeBytes(png)
            return RemoteFaceManifest.Design(
                id = token.removeSuffix(".png").substringAfterLast('.'), name = name, file = token,
                sha256 = RemoteCardFaces.sha256(png), bytes = png.size,
            )
        }
        val catalog = RemoteFaceManifest(RemoteFaceManifest.SUPPORTED_SCHEMA_VERSION, cards = listOf(
            RemoteFaceManifest.Card(
                "jp/suica", names("Suica", "スイカ", "스이카", "西瓜卡"), names("Tokyo", "東京", "도쿄", "东京"),
                match = RemoteFaceManifest.Match(families = listOf("suica")),
                designs = listOf(
                    design(suica, names("Classic", "通常", "기본", "经典"), R.drawable.suica),
                    design(sakura, names("Cherry blossom", "桜", "벚꽃", "樱花"), R.drawable.suica),
                ),
            ),
            RemoteFaceManifest.Card(
                "hk/octopus", names("Octopus", "オクトパス", "옥토퍼스", "八達通"), names("Hong Kong", "香港", "홍콩", "香港"),
                // Octopus is not bundled. Use two distinct, text-free local stand-ins in this fake catalog.
                designs = listOf(
                    design(adult, names("Adult", "大人", "성인", "成人"), R.drawable.icoca),
                    design(child, childNames, R.drawable.ezl),
                ),
            ),
            RemoteFaceManifest.Card(
                "kr/tmoney", names("T-money", "ティーマネー", "티머니", "交通卡"), names("Seoul", "ソウル", "서울", "首尔"),
                designs = listOf(design(tmoney, names("Sunset", "夕焼け", "노을", "日落"), R.drawable.tmoney)),
            ),
        ))
        File(directory, "manifest.json").writeText(RemoteFaceManifest.json.encodeToString(catalog))
        val faces = RemoteCardFaces.get(context)
        check(faces.manifest.value == catalog)
        for (entry in catalog.entries) {
            val image = checkNotNull(faces.cachedFace(entry.token))
            faceColors[entry.token] = image.getPixel(image.width / 5, image.height / 2)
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
            if (!compact) expected.drop(1).forEach { tile(it).assertIsDisplayed() }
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
    private fun Bitmap.containsArt(color: Int): Boolean {
        var hits = 0
        for (y in 0 until height step 12) for (x in 0 until width step 12) {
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
        val file = File(context.filesDir, "preset-check/$name.png")
        file.parentFile!!.mkdirs()
        compose.waitUntil(timeoutMillis = 10_000) {
            val frame = checkNotNull(automation.takeScreenshot())
            try {
                val pixels = if (frame.config == Bitmap.Config.HARDWARE) {
                    checkNotNull(frame.copy(Bitmap.Config.ARGB_8888, false))
                } else frame
                val ready = visibleArt.all { pixels.containsArt(faceColors.getValue(it)) }
                if (pixels !== frame) pixels.recycle()
                if (ready) file.outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                ready
            } finally {
                frame.recycle()
            }
        }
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
                assertEquals(compact, config.screenWidthDp <= 320)
                showPicker(activity)
            }
            open()
            tile(suica).assertIsDisplayed().assertIsSelected()
            if (compact) {
                capture("01-baseline", suica)
            } else {
                compose.onNodeWithText(translated("For This Card")).assertIsDisplayed()
                compose.onNodeWithText(translated("Other Presets")).assertIsDisplayed()
                capture("01-baseline", suica, sakura)
            }

            filter("Ｓｕｉｃａ", suica, sakura)
            tile(suica).assertIsSelected()
            filter("suica 桜", sakura)
            tile(sakura).assertIsNotSelected()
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
            filter("八達通", adult, child)
            filter("香港 child", child)
            tile(child).assertIsNotSelected().assertTextContains(childNames.getValue(language))
            capture("03-other", child)

            search.performTouchInput { click() }
            waitForKeyboard()
            filter("zzzzzz")
            waitForKeyboard()
            capture("04-empty")
            clear.performTouchInput { click() }
            assertQuery("")
            tile(suica).assertIsDisplayed().assertIsSelected()
            capture("05-cleared", suica)

            filter("香港 child", child)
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
