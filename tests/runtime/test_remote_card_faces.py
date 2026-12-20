"""Exercise published-face selection and bundle migration using production Swift."""
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from tools.paths import ROOT


def face_models():
    source = (ROOT / "ios/CardBal/Models/RemoteCardFaceCatalog.swift").read_text()
    manifest = source[:source.index("final class RemoteCardFaceCatalog:")]
    manifest = manifest.replace("import CryptoKit\n", "").replace("import UIKit\n", "")
    store = (ROOT / "ios/CardBal/Models/CardWalletStore.swift").read_text()
    preset = re.search(r"^struct CardPreset:.*?^}", store, re.M | re.S).group()
    return manifest + preset + "\n"


@unittest.skipUnless(shutil.which("swiftc"), "Requires the Swift toolchain")
class RemoteCardFaceTests(unittest.TestCase):
    def test_photo_import_failure_and_saved_photo_selection(self):
        source = (ROOT / "ios/CardBal/Models/CardWalletStore.swift").read_text()
        methods = "\n".join(
            re.search(rf"^    func {name}\(.*?^    }}", source, re.M | re.S).group()
            for name in ("setFaceImage", "applyFaceAsset", "setIsUsingImage")
        )
        harness = r'''
import Foundation
struct UIImage {
    let data: Data?
    func jpegData(compressionQuality: Double) -> Data? { data }
}
struct SavedCardRecord {
    let id: String
    var faceImageFileName: String?
    var isUsingImage: Bool?
}
enum StorageError: Error { case unavailable }
final class Store {
    let directory: URL
    var failWrites = false
    var saves = 0
    var cards = [SavedCardRecord(id: "card", faceImageFileName: "remote.jp.suica.default.png",
                                isUsingImage: true)]
    init(_ directory: URL) { self.directory = directory }
    func ensureCardFaceDirectoryExists() throws {
        if failWrites { throw StorageError.unavailable }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }
    func cardFaceFileURL(fileName: String) -> URL { directory.appendingPathComponent(fileName) }
    func existingFaceAssetFileName(forJPEGData data: Data) -> String? {
        ((try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []).first {
            (try? Data(contentsOf: cardFaceFileURL(fileName: $0))) == data
        }
    }
    func loadFaceImage(fileName: String) -> UIImage? {
        guard let data = try? Data(contentsOf: cardFaceFileURL(fileName: fileName)) else { return nil }
        return UIImage(data: data)
    }
    func applyAutoImageTextColors(to card: inout SavedCardRecord, image: UIImage) {}
    func applyAutoMarkerColor(to card: inout SavedCardRecord, image: UIImage) {}
    func save() { saves += 1 }
''' + methods + r'''
}
let directory = URL(fileURLWithPath: CommandLine.arguments[1])
let store = Store(directory)
let original = store.cards[0].faceImageFileName
precondition(!store.setFaceImage(UIImage(data: nil), for: "card"))
precondition(store.cards[0].faceImageFileName == original && store.saves == 0)
store.failWrites = true
precondition(!store.setFaceImage(UIImage(data: Data([1,2,3])), for: "card"))
precondition(store.cards[0].faceImageFileName == original && store.saves == 0)
store.failWrites = false
let photo = UIImage(data: Data([1,2,3]))
precondition(store.setFaceImage(photo, for: "card"))
let imported = store.cards[0].faceImageFileName!
precondition(imported.hasSuffix(".jpg") && store.cards[0].isUsingImage == true)
let importedData = try Data(contentsOf: directory.appendingPathComponent(imported))
precondition(importedData == photo.data)
precondition(store.setFaceImage(photo, for: "card"))
precondition(store.cards[0].faceImageFileName == imported, "Duplicate imports must reuse saved photos")
store.setIsUsingImage(false, for: "card")
precondition(store.cards[0].isUsingImage == false && store.cards[0].faceImageFileName == imported)
store.applyFaceAsset("missing.jpg", to: "card")
precondition(store.cards[0].isUsingImage == false, "Missing photos must not replace the choice")
store.applyFaceAsset(imported, to: "card")
precondition(store.cards[0].isUsingImage == true && store.cards[0].faceImageFileName == imported)
print("PASS: photo bytes, deduplication, write failures, color mode and saved photo selection")
'''
        with tempfile.TemporaryDirectory(prefix="cardbal-photo-import-") as temporary:
            directory = Path(temporary)
            swift = directory / "main.swift"
            binary = directory / "photo-test"
            swift.write_text(harness)
            compiled = subprocess.run(["swiftc", str(swift), "-o", str(binary)], capture_output=True, text=True)
            self.assertEqual(compiled.returncode, 0, compiled.stdout + compiled.stderr)
            result = subprocess.run([str(binary), str(directory / "CardFaces")], capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("PASS:", result.stdout)

    def run_picker(self, checks):
        harness = r'''
import Foundation
struct TransitApplication {
    var cityCode: String?
    var serialNumber: String? = nil
    var isTUnion = false
    var isCityUnion = false
}
struct SavedCardRecord {
    var cardFamily: String
    var realSerialNumber: String? = nil
    var applications: [TransitApplication]? = nil
    var faceImageFileName: String? = nil
    var isUsingImage: Bool? = nil
    var selectedAID: String? = nil
    var issuingCity: String? = nil
    let id = "fixture"
    var autoTitleTextColor: String? = nil
    var autoBalanceTextColor: String? = nil
}
''' + face_models() + checks
        with tempfile.TemporaryDirectory(prefix="cardbal-face-picker-") as temporary:
            directory = Path(temporary)
            swift = directory / "main.swift"
            binary = directory / "face-picker-test"
            swift.write_text(harness)
            compiled = subprocess.run(["swiftc", str(swift), "-o", str(binary)], capture_output=True, text=True)
            self.assertEqual(compiled.returncode, 0, compiled.stdout + compiled.stderr)
            result = subprocess.run([str(binary)], capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("PASS:", result.stdout)

    def test_picker_prioritizes_physical_card_and_city(self):
        self.run_picker(r'''
let json = """
{"schemaVersion":2,"retiredDesigns":{
 "remote.jp.suica.licensed.png":"remote.jp.suica.default.png",
 "remote.jp.suica.broken.png":"remote.jp.suica.missing.png"
},"cards":[
 {"id":"jp/suica","name":{"en":"Suica"},"city":{"en":"Shanghai"},
  "match":{"families":["suica"]},
  "designs":[{"id":"default","file":"suica.png","sha256":"aa","bytes":1}]},
 {"id":"cn/2901","name":{"en":"Shanghai visitor"},"city":{"zh":"上海","en":" Shanghai "},
  "match":{"cityCodes":["2901"]},
  "designs":[{"id":"default","file":"visitor.png","sha256":"bb","bytes":1}]},
 {"id":"cn/1000","name":{"en":"Beijing"},"city":{"en":"Beijing","zh":"北京"},
  "match":{"cityCodes":["1000"]},
  "designs":[{"id":"default","file":"beijing.png","sha256":"cc","bytes":1}]},
 {"id":"cn/2900","name":{"en":"Shanghai"},"city":{"en":"Shanghai","zh":"上海"},
  "match":{"cityCodes":["2900"],"cityUnionCodes":["2000"]},
  "designs":[{"id":"default","file":"shanghai.png","sha256":"dd","bytes":1},
             {"id":"skyline","file":"skyline.png","sha256":"ee","bytes":1}]}
]}
"""
let catalog = try JSONDecoder().decode(RemoteFaceManifest.self, from: Data(json.utf8))
let physical = SavedCardRecord(cardFamily: "T-Union",
    applications: [TransitApplication(cityCode: "2900", isTUnion: true)],
    faceImageFileName: "remote.jp.suica.default.png")
let matched = catalog.match(physical.remoteFaceMatchInput)
precondition(matched?.id == "cn/2900", "Selected artwork changed the physical card match")
let ordered = catalog.pickerEntries(matching: matched)
precondition(ordered.map(\.token) == [
    "remote.cn.2900.default.png", "remote.cn.2900.skyline.png",
    "remote.cn.2901.default.png", "remote.jp.suica.default.png", "remote.cn.1000.default.png"
], "Exact type and same-city designs must precede unrelated artwork")
precondition(ordered.filter { catalog.isPickerMatch($0.card, matching: matched) }.count == 3)
precondition(catalog.pickerEntries(matching: nil) == catalog.entries,
             "Unknown cards must preserve catalog order")
let legacy = SavedCardRecord(cardFamily: "City Union",
    applications: [TransitApplication(cityCode: "2000", isCityUnion: true)])
precondition(catalog.pickerEntries(matching: catalog.match(legacy.remoteFaceMatchInput)).first?.card.id == "cn/2900")
let suica = SavedCardRecord(cardFamily: "Suica", faceImageFileName: "remote.cn.1000.default.png")
precondition(catalog.pickerEntries(matching: catalog.match(suica.remoteFaceMatchInput)).first?.card.id == "jp/suica")
precondition(catalog.faceToken(for: physical) == physical.faceImageFileName,
             "Reordering must not replace an explicit design")
var colorOnly = physical
colorOnly.isUsingImage = false
precondition(catalog.faceToken(for: colorOnly) == nil)
let retired = SavedCardRecord(cardFamily: "Suica", faceImageFileName: "remote.jp.suica.licensed.png")
precondition(catalog.faceToken(for: retired) == "remote.jp.suica.default.png")
let brokenRetirement = SavedCardRecord(cardFamily: "Suica", faceImageFileName: "remote.jp.suica.broken.png")
precondition(catalog.faceToken(for: brokenRetirement) == brokenRetirement.faceImageFileName,
             "Invalid retirement targets must not replace explicit selections")
var retiredColor = retired
retiredColor.isUsingImage = false
precondition(catalog.faceToken(for: retiredColor) == nil)
let namedLegacy = SavedCardRecord(cardFamily: "China T-Union",
    selectedAID: "A000000632010105", issuingCity: "北京市")
precondition(catalog.match(namedLegacy.remoteFaceMatchInput)?.id == "cn/1000",
             "Legacy issuing-city names should match without application metadata")
let englishLegacy = SavedCardRecord(cardFamily: "City Union",
    selectedAID: "A00000000386980701", issuingCity: " Beijing City ")
precondition(catalog.match(englishLegacy.remoteFaceMatchInput)?.id == "cn/1000")
let untrustedCity = SavedCardRecord(cardFamily: "Unknown", issuingCity: "Beijing")
precondition(catalog.match(untrustedCity.remoteFaceMatchInput) == nil,
             "City-name fallback must stay within Chinese transit applications")
let ambiguousCity = SavedCardRecord(cardFamily: "China T-Union",
    selectedAID: "A000000632010105", issuingCity: "上海市")
precondition(catalog.match(ambiguousCity.remoteFaceMatchInput) == nil,
             "Do not guess a physical type when city names are ambiguous")
print("PASS: exact card, same city, country boundary, legacy city and explicit choices")
''')

    def test_preset_search_filters_existing_groups_and_keeps_selection(self):
        source = (ROOT / "ios/CardBal/Models/CardWalletStore.swift").read_text()
        methods = "\n".join(
            re.search(rf"^    func {name}\(.*?^    }}", source, re.M | re.S).group()
            for name in ("presets", "unpublishedPresets", "remoteFaceEntries", "applyRemoteFace")
        )
        self.run_picker(r'''
let json = """
{"schemaVersion":2,"cards":[
 {"id":"hk/hiddenid","name":{"en":"Octopus","zh":"八達通"},"city":{"zh":"香港","en":"Hong Kong"},
  "match":{"families":["hiddenfamily"],"cardPrefixes":["7890"],"serialPrefixes":["hiddenprefix"],"cityUnionCodes":["9876"]},
  "designs":[{"id":"default","name":{"en":"Standard Adult"},"file":"hiddenfile.png","sha256":"hiddenhash","bytes":123},
             {"id":"youth","name":{"en":"Child","zh":"小童"},"file":"b.png","sha256":"bb","bytes":1},
             {"id":"text","name":{"en":"With text: Standard Adult"},"file":"g.png","sha256":"gg","bytes":1}]},
 {"id":"jp/peer","name":{"en":"Visitor"},"city":{"en":"Tokyo"},"match":{},
  "designs":[{"id":"default","file":"c.png","sha256":"cc","bytes":1}]},
 {"id":"jp/suica","name":{"en":"Suica","ja":"スイカ"},"city":{"en":"Tokyo","ja":"東京"},
  "match":{"cityCodes":["A105"]},
  "designs":[{"id":"default","name":{"en":"Green"},"bundledAsset":"suica","file":"d.png","sha256":"dd","bytes":1},
             {"id":"spring","name":{"ja":"桜","en":"Café"},"file":"e.png","sha256":"ee","bytes":1}]},
 {"id":"kr/tmoney","name":{"en":"Ｔ－ｍｏｎｅｙ","ko":"티머니"},"match":{},
  "designs":[{"id":"default","name":{"ja":"ガ"},"bundledAsset":"tmoney","file":"f.png","sha256":"ff","bytes":1}]}
]}
"""
let catalog = try JSONDecoder().decode(RemoteFaceManifest.self, from: Data(json.utf8))
struct TestCatalog { var manifest: RemoteFaceManifest? }
final class Wallet {
    var remoteFaces = TestCatalog()
    var saves = 0
    var cards = [SavedCardRecord(cardFamily: "PrivateFamily", realSerialNumber: "PrivateSerial",
        applications: [TransitApplication(cityCode: "A105", isTUnion: true)],
        faceImageFileName: "remote.hk.hiddenid.default.png", issuingCity: "PrivateCity")]
    func loadFaceImage(fileName: String) -> String? { nil }
    func applyAutoImageTextColors(to card: inout SavedCardRecord, image: String) {}
    func applyAutoMarkerColor(to card: inout SavedCardRecord, image: String) {}
    func save() { saves += 1 }
''' + methods + r'''
    func search(_ query: String) -> CardFacePresetResults {
        CardFacePresetResults(query: query, entries: remoteFaceEntries(for: cards[0]), bundled: unpublishedPresets())
    }
}
let wallet = Wallet()
let query = "suica 桜"
precondition(wallet.search(query).emptyReason == .localOnly)
precondition(wallet.search("ＳｕＩＣａ").bundled.map(\.name) == ["Suica"])
wallet.remoteFaces.manifest = RemoteFaceManifest(schemaVersion: 2, cards: [], retiredDesigns: nil)
precondition(wallet.search(query).emptyReason == .localOnly)
precondition(wallet.search("cashbee").bundled.map(\.name) == ["EZL / Cashbee"])
precondition(wallet.search("이즐").bundled.map(\.fileName) == ["ezl"])
precondition(wallet.search("캐시비 ezl").bundled.map(\.fileName) == ["ezl"])
precondition(wallet.search("티머니").bundled.map(\.fileName) == ["tmoney"])
precondition(wallet.search("tmoney").emptyReason == .localOnly, "Do not use a bundled filename as an alias")
precondition(CardFacePresetResults(query: query, entries: ([], []), bundled: []).emptyReason == .noNames)
wallet.remoteFaces.manifest = catalog
let selected = wallet.cards[0].faceImageFileName
let spring = wallet.search(query)
precondition(!spring.showsColor && spring.emptyReason == nil && spring.bundled.isEmpty && spring.others.isEmpty)
precondition(spring.matched.map(\.token) == ["remote.jp.suica.spring.png"])
precondition(wallet.search(" 桜\u{3000}ＳＵＩＣＡ\u{00a0}東京\t").matched == spring.matched)
precondition(wallet.search("スイカ cafe\u{301}").matched == spring.matched)
precondition(wallet.search("suica green").matched.map(\.design.id) == ["default"])
precondition(wallet.search("香港 child").others.map(\.design.id) == ["youth"])
precondition(wallet.search("八達通").others.map(\.design.id) == ["default", "youth", "text"])
let adults = wallet.search("Octopus adult")
precondition(adults.others.map { $0.title(searching: !adults.showsColor, languages: ["en"]) } ==
             ["Standard Adult", "With text: Standard Adult"])
precondition(wallet.search("  ").others.first?.title(languages: ["en"]) == "Hong Kong")
precondition(wallet.search("Visitor").matched.first?.title(searching: true, languages: ["en"]) == "Tokyo")
let korean = wallet.search("티머니").others
precondition(korean.map(\.card.id) == ["kr/tmoney"] && wallet.search("t-money カ\u{3099}").others == korean)
precondition(wallet.search("티머니".decomposedStringWithCanonicalMapping).others == korean)
for ignored in ["カ 티머니", "cafe", "VisitorTokyo", "green 桜", "suica child", "tmoney", "JW", "zh",
                "hiddenid", "youth", "hiddenfile", "png", "hiddenhash", "123", "default", "hiddenfamily",
                "7890", "hiddenprefix", "9876", "A105", "PrivateFamily", "PrivateSerial", "PrivateCity"] {
    precondition(wallet.search(ignored).emptyReason == .noMatches, "Unexpected match: \(ignored)")
}
let none = wallet.search("not-found")
precondition(!none.showsColor && none.matched.isEmpty && none.others.isEmpty && none.bundled.isEmpty)
let restored = wallet.search("")
let spaces = wallet.search(" \n\t\u{3000}\u{2003}")
precondition(restored.showsColor && spaces.showsColor && restored.emptyReason == nil && spaces.emptyReason == nil)
precondition(restored.matched == spaces.matched && restored.others == spaces.others && restored.bundled == spaces.bundled)
precondition(restored.bundled.map(\.name) == ["PASMO", "ICOCA", "EZL / Cashbee"])
precondition(restored.matched.map(\.token) == [
    "remote.jp.suica.default.png", "remote.jp.suica.spring.png", "remote.jp.peer.default.png"
])
precondition(wallet.search("tokyo").matched == restored.matched)
precondition(wallet.saves == 0 && restored.others.first?.token == selected)
precondition(catalog.faceToken(for: wallet.cards[0]) == selected)
wallet.applyRemoteFace(spring.matched[0].token, to: wallet.cards[0].id)
precondition(wallet.saves == 1 && wallet.cards[0].faceImageFileName == "remote.jp.suica.spring.png")
wallet.cards[0].applications = nil
let unknown = wallet.search("Tokyo")
precondition(unknown.matched.isEmpty && unknown.others.map(\.card.id) == ["jp/peer", "jp/suica", "jp/suica"])
print("PASS: local and translated name search, existing groups, offline, metadata arrival and stable selection")
''')

    def test_default_selection_and_legacy_wallet_migration(self):
        manifest = face_models()
        store = (ROOT / "ios/CardBal/Models/CardWalletStore.swift").read_text()
        resolve = re.search(
            r"^    private func resolveRemoteFaceSelections\(.*?^    }", store, re.M | re.S
        ).group().replace("private func", "func", 1)
        harness = r'''
import Foundation
struct TransitApplication {
    var cityCode: String?
    var serialNumber: String?
    var isTUnion = false
    var isCityUnion = false
}
struct SavedCardRecord {
    var cardFamily: String
    var realSerialNumber: String? = nil
    var applications: [TransitApplication]? = nil
    var faceImageFileName: String? = nil
    var isUsingImage: Bool? = nil
    var autoTitleTextColor: String? = nil
    var autoBalanceTextColor: String? = nil
    var selectedAID: String? = nil
    var issuingCity: String? = nil
}
''' + manifest + r'''
let json = """
{"schemaVersion":2,"retiredDesigns":{
  "remote.kr.tmoney.licensed.png":"remote.kr.tmoney.default.png"
},"cards":[
  {"id":"jp/suica","name":{"en":"Suica"},"match":{"families":["suica"],"serialPrefixes":["JE"]},
   "designs":[{"id":"default","bundledAsset":"suica","file":"faces/jp/suica/default.png","sha256":"aa","bytes":1}]},
  {"id":"kr/tmoney","name":{"en":"T-money"},"match":{"families":["t-money","tmoney"]},
   "designs":[{"id":"ryan","name":{"en":"Little Friends Ryan"},"file":"faces/kr/tmoney/ryan.png","sha256":"bb","bytes":1},
              {"id":"default","bundledAsset":"tmoney","file":"faces/kr/tmoney/default.png","sha256":"cc","bytes":1}]},
  {"id":"sg/ezlink","name":{"en":"EZ-Link"},"match":{"families":["ez-link","ezlink"]},
   "designs":[{"id":"default","bundledAsset":"ezlink","file":"faces/sg/ezlink/default.png","sha256":"dd","bytes":1}]},
  {"id":"kr/ezl","name":{"en":"EZL"},"match":{"families":["ezl","cashbee"]},
   "designs":[{"id":"default","bundledAsset":"ezl","file":"faces/kr/ezl/default.png","sha256":"ee","bytes":1}]}
]}
"""
let catalog = try JSONDecoder().decode(RemoteFaceManifest.self, from: Data(json.utf8))
struct TestCatalog { var manifest: RemoteFaceManifest? }
final class Wallet {
    var cards: [SavedCardRecord]
    let remoteFaces: TestCatalog
    init(_ cards: [SavedCardRecord], manifest: RemoteFaceManifest?) {
        self.cards = cards
        remoteFaces = TestCatalog(manifest: manifest)
    }
    func loadFaceImage(fileName: String?) -> String? { nil }
    func applyAutoImageTextColors(to card: inout SavedCardRecord, image: String) {}
    func applyAutoMarkerColor(to card: inout SavedCardRecord, image: String) {}
''' + resolve + r'''
}
let suica = SavedCardRecord(cardFamily: "Suica")
precondition(catalog.faceToken(for: suica) == "remote.jp.suica.default.png")
precondition(catalog.faceToken(for: SavedCardRecord(cardFamily: "T-money")) == "remote.kr.tmoney.default.png",
             "Default depends on design order")
precondition(catalog.faceToken(for: SavedCardRecord(cardFamily: "EZLink")) == "remote.sg.ezlink.default.png")
let old = SavedCardRecord(cardFamily: "Hayakaken", faceImageFileName: "hayakaken")
let selected = SavedCardRecord(cardFamily: "Suica", faceImageFileName: "la-carte-blue")
let photo = SavedCardRecord(cardFamily: "Suica", faceImageFileName: "photo.jpg", isUsingImage: true)
let alternate = SavedCardRecord(cardFamily: "T-money", faceImageFileName: "remote.kr.tmoney.ryan.png")
let disabled = SavedCardRecord(cardFamily: "Suica", faceImageFileName: "suica", isUsingImage: false)
let color = SavedCardRecord(cardFamily: "Suica", isUsingImage: false)
let retired = SavedCardRecord(cardFamily: "T-money", faceImageFileName: "remote.kr.tmoney.licensed.png")
let wallet = Wallet([suica, old, selected, photo, alternate, disabled, color, retired], manifest: catalog)
precondition(wallet.resolveRemoteFaceSelections())
precondition(wallet.cards.map(\.faceImageFileName) == [
    "remote.jp.suica.default.png", "remote.jp.hayakaken.default.png",
    "remote.fr.la-carte.blue.png", "photo.jpg", "remote.kr.tmoney.ryan.png", "suica", nil,
    "remote.kr.tmoney.default.png",
])
precondition(wallet.cards[5].isUsingImage == false && wallet.cards[6].isUsingImage == false)
precondition(!wallet.resolveRemoteFaceSelections(), "Migration is not idempotent")
let offline = Wallet([old, selected, photo, disabled], manifest: nil)
precondition(offline.resolveRemoteFaceSelections())
precondition(offline.cards[0].faceImageFileName == "remote.jp.hayakaken.default.png")
precondition(offline.cards[1].faceImageFileName == "remote.fr.la-carte.blue.png")
precondition(offline.cards[2].faceImageFileName == "photo.jpg")
precondition(offline.cards[3].isUsingImage == false)
for asset in ["suica", "pasmo", "icoca", "tmoney", "ezl"] {
    precondition(RemoteFaceManifest.offlineAsset(for: RemoteFaceManifest.publishedToken(for: asset)!) == asset)
}
precondition(RemoteFaceManifest.offlineAsset(for: "remote.kr.tmoney.ryan.png") == nil)
precondition(RemoteFaceManifest.offlineAsset(for: "remote.jp.hayakaken.default.png") == nil)
let picker = catalog.pickerEntries(matching: catalog.match(suica.remoteFaceMatchInput))
precondition(picker.count == catalog.entries.count, "Bundled defaults missing from remote picker")
precondition(picker.first?.token == "remote.jp.suica.default.png")
print("PASS: remote defaults, legacy names, offline migration, photos, alternates, color choices and picker")
'''
        with tempfile.TemporaryDirectory(prefix="cardbal-remote-faces-") as temporary:
            directory = Path(temporary)
            swift = directory / "main.swift"
            binary = directory / "remote-faces-test"
            swift.write_text(harness)
            compiled = subprocess.run(["swiftc", str(swift), "-o", str(binary)], capture_output=True, text=True)
            self.assertEqual(compiled.returncode, 0, compiled.stdout + compiled.stderr)
            result = subprocess.run([str(binary)], capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("PASS:", result.stdout)
