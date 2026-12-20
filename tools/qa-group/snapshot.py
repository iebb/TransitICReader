"""QA-only snapshot from iebb/card-faces 541529fa, 2026-12-20. No live queries."""
from pathlib import Path
import hashlib
from tests.runtime.test_remote_card_faces import RemoteCardFaceTests

raw = Path('tools/qa-group/manifest.json').read_bytes()
assert hashlib.sha256(raw).hexdigest() == '43a7929178028b89117f5c3852b8b111ee9ce32bd55642bd14f878d833e0b840'
RemoteCardFaceTests().run_picker(r'''
let catalog = try JSONDecoder().decode(RemoteFaceManifest.self, from: Data(contentsOf: URL(fileURLWithPath: "tools/qa-group/manifest.json")))
precondition(catalog.cards.count == 45 && catalog.entries.count == 126)
let matched = catalog.match(SavedCardRecord(cardFamily: "Suica").remoteFaceMatchInput)
let entries = catalog.pickerEntries(matching: matched)
let groups = (matched: entries.filter { catalog.isPickerMatch($0.card, matching: matched) },
              others: entries.filter { !catalog.isPickerMatch($0.card, matching: matched) })
func tokens(_ text: String) -> [String] {
    let result = CardFacePresetResults(query: text, entries: groups, bundled: [])
    return (result.matched + result.others).map(\.token)
}
precondition(tokens(" ").count == 126 && Set(tokens("")).count == 126)
precondition(tokens("suica 桜") == ["remote.jp.suica.welcome-sakura-text.png", "remote.jp.suica.welcome-sakura.png"])
precondition(tokens("香港 child") == ["remote.hk.octopus.child-text.png", "remote.hk.octopus.child.png"])
precondition(tokens("Octopus adult") == ["remote.hk.octopus.default.png", "remote.hk.octopus.text.png"])
precondition(tokens("八達通") == tokens("八达通") && tokens("八達通").count == 6)
precondition(tokens("티머니").count == 9 && tokens("Green 티머니").count == 2)
precondition(tokens("ｓｕｉｃａ").count == 4 && tokens("八达通 suica").isEmpty)
print("PASS: offline snapshot")
''')
print('Swift: 45 cards, 126 designs, all snapshot expectations passed')
