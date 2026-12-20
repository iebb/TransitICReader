"""Snapshot-only consistency test in the disposable checkout. App resources remain untouched."""
from pathlib import Path
import hashlib

raw = Path('tools/qa-group/manifest.json').read_bytes()
assert hashlib.sha256(raw).hexdigest() == '43a7929178028b89117f5c3852b8b111ee9ce32bd55642bd14f878d833e0b840'
resources = Path('android/app/src/test/resources')
resources.mkdir(parents=True, exist_ok=True)
(resources / 'qa-group-faces.json').write_bytes(raw)
tests = Path('android/app/src/test/java/ad/neko/cardbal/android/data')
(tests / 'CatalogSnapshotTest.kt').write_text('''package ad.neko.cardbal.android.data

import kotlinx.datetime.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class CatalogSnapshotTest {
    @Test fun offlineNames() {
        val raw = requireNotNull(javaClass.getResourceAsStream("/qa-group-faces.json"))
        val catalog = requireNotNull(RemoteFaceManifest.parse(raw.bufferedReader().use { it.readText() }))
        assertEquals(45, catalog.cards.size)
        val card = SavedCardRecord(id="fixture", cardFamily="Suica", technology="FeliCa", identifierLabel="",
            rawIdentifierValue="", identifierValue="", scannedAt=Instant.fromEpochSeconds(0), color=SavedCardColor.Black)
        val sections = catalog.pickerSectionsFor(card)
        fun tokens(text: String) = sections.presetsFor(text).let { result ->
            (result.matching + result.otherPresets).map { it.fileName }
        }
        assertEquals(126, tokens(" ").size)
        assertEquals(126, tokens("").toSet().size)
        assertEquals(listOf("remote.jp.suica.welcome-sakura-text.png", "remote.jp.suica.welcome-sakura.png"), tokens("suica 桜"))
        assertEquals(listOf("remote.hk.octopus.child-text.png", "remote.hk.octopus.child.png"), tokens("香港 child"))
        assertEquals(listOf("remote.hk.octopus.default.png", "remote.hk.octopus.text.png"), tokens("Octopus adult"))
        assertEquals(tokens("八達通"), tokens("八达通"))
        assertEquals(6, tokens("八達通").size)
        assertEquals(9, tokens("티머니").size)
        assertEquals(2, tokens("Green 티머니").size)
        assertEquals(4, tokens("ｓｕｉｃａ").size)
        assertEquals(0, tokens("八达通 suica").size)
    }
}
''')
