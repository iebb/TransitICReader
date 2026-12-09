"""Run Rail Passport's saved-history adapters with generated payloads and the shipped catalog."""
import json
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from tools.paths import ROOT

IOS = ROOT / "ios/CardBal"
RESOURCES = IOS / "Resources"


def section(source, start, end):
    return source[source.index(start):source.index(end, source.index(start) + len(start))]


def member(source, name):
    pattern = r"^    (?:private )?static func " + name + r"\(.*?^    }"
    match = re.search(pattern, source, re.M | re.S)
    if not match:
        raise AssertionError(name)
    return match.group()


class RailPassportTests(unittest.TestCase):
    def test_audited_china_prefixes_have_no_unknown_or_nonrail_keys(self):
        source = (IOS / "Models/RailPassport.swift").read_text()
        audit = json.loads((ROOT / "data/maintenance/tunion_tripreader_source.json").read_text())
        station_names = json.loads((RESOURCES / "TUnionLineStations.json").read_text())
        with sqlite3.connect((RESOURCES / "cardbal_transit.sqlite").as_uri() + "?mode=ro&immutable=1", uri=True) as db:
            tu = {row[0] for row in db.execute("SELECT code FROM station_identifiers WHERE namespace='cn.tunion.station_key'")}
            cu = {row[0] for row in db.execute("SELECT terminal_prefix FROM cityunion_terminal_prefixes")}
        for name, keys, classifications in [
            ("tUnionMetroPrefixes", tu | station_names.keys(), audit["stations"]),
            ("cityUnionMetroPrefixes", cu, audit["city_union_stations"]),
        ]:
            prefixes = json.loads(re.search(rf"let {name} = (\[.*?\])", source).group(1))
            for prefix in prefixes:
                with self.subTest(prefix=prefix):
                    matching = {key for key in keys if key.startswith(prefix)}
                    self.assertTrue(matching)
                    self.assertEqual({classifications.get(key, {}).get("type") for key in matching}, {"地铁"})

    def test_detail_heading_and_failure_copy_follow_camo(self):
        from tools.localization import catalogs
        tables = catalogs("RailPassport")
        expected = {
            "What counts": {"en": "What counts", "ja": "獲得条件", "ko": "획득 조건", "zh-Hans": "获得条件"},
            "Couldn’t check saved rides": {
                "en": "Couldn’t check saved rides",
                "ja": "保存した乗車記録を確認できませんでした",
                "ko": "저장된 승차 기록을 확인하지 못했어요",
                "zh-Hans": "无法检查已保存的乘车记录",
            },
            # Camo 5693: Korean counts countries with 개국 (3개국 중 2개국).
            "%@ of %@ country": {"ko": "%2$@개국 중 %1$@개국"},
            "%@ of %@ countries": {"ko": "%2$@개국 중 %1$@개국"},
            "%@ of %@ cities": {"ko": "%2$@개 도시 중 %1$@개"},
        }
        for key, values in expected.items():
            for language, value in values.items():
                with self.subTest(key=key, language=language):
                    self.assertEqual(tables[language][key], value)

    def test_earned_detail_shows_only_the_after_earning_sentence(self):
        source = (IOS / "Views/RailPassportView.swift").read_text()
        detail = section(source, "private struct PassportStampDetail", "private struct PassportStatus")
        earned, unearned = detail.split("if earned {", 1)[1].split("} else {", 1)
        unearned = unearned.split(".fixedSize(", 1)[0]
        self.assertIn("stamp.earnedDescription", earned)
        self.assertNotIn("What counts", earned)
        self.assertNotIn("stamp.rule", earned)
        self.assertIn('Text("What counts", tableName: "RailPassport")', unearned)
        self.assertIn("stamp.rule", unearned)
        self.assertNotIn("earnedDescription", unearned)

    def test_accessibility_cities_header_keeps_filters_and_reset_apart(self):
        atlas = (IOS / "Views/CityAtlasView.swift").read_text()
        header = section(atlas, "    private var header: some View {", "    private var stackedPassportHeader")
        self.assertIn("isAccessibilitySize {\n                    accessibilityPassportHeader", header)
        stacked = section(atlas, "    private var accessibilityPassportHeader: some View {", "    private func headerRow(")
        row, entry = stacked.split("passportEntry(fullWidth: true)", 1)
        self.assertIn("VStack(alignment: .leading, spacing: 12)", row)
        self.assertIn("HStack(alignment: .top, spacing: 12)", row)
        self.assertIn(".lineLimit(nil)", row)
        controls = row.split("HStack(spacing: 8) {", 1)[1]
        self.assertIn("atlasHeaderControls", controls)
        self.assertIn(".fixedSize()\n                .layoutPriority(1)", controls)
        # Glyphs stop growing at the largest standard size so each fits its 44 pt
        # target; standard sizes (up to xxxLarge) are unaffected.
        glyphs = section(atlas, "    private var atlasHeaderControls: some View {", "    private func focusSelection(")
        self.assertEqual(glyphs.count(".dynamicTypeSize(...DynamicTypeSize.xxxLarge)"), 2)
        self.assertEqual(glyphs.count(".frame(width: 44, height: 44)"), 2)
        # Title, Filters, Reset, then the full-width entry, in reading order.
        self.assertLess(row.index('Text("Transit Atlas")'), row.index("atlasHeaderControls"))

    def test_checking_reads_only_its_label(self):
        source = (IOS / "Views/RailPassportView.swift").read_text()
        checking = section(source, "        case .checking:", "        case .ready:")
        self.assertIn(".accessibilityElement(children: .ignore)", checking)
        self.assertIn('.accessibilityLabel(Text("Checking saved rides…", tableName: "RailPassport"))', checking)

    def test_accessibility_sizes_present_the_passport_as_a_page_sheet(self):
        source = (IOS / "Views/RailPassportView.swift").read_text()
        self.assertIn(
            ".modifier(PassportSheetSizing(accessibilitySize: dynamicTypeSize.isAccessibilitySize))", source
        )
        sizing = section(source, "private struct PassportSheetSizing: ViewModifier {", "private struct PassportCardSurface")
        self.assertIn("if #available(iOS 18.0, *) {", sizing)
        self.assertIn("content.presentationSizing(.page)", sizing)
        self.assertIn("content.presentationSizing(.form)", sizing)
        # The 560 pt content cap still applies inside the page sheet.
        self.assertIn(".frame(maxWidth: 560, alignment: .leading)", source)

    def test_accessibility_city_chips_scroll_sideways_without_clipping(self):
        atlas = (IOS / "Views/CityAtlasView.swift").read_text()
        chips = section(atlas, "                ScrollView(.horizontal, showsIndicators: false) {", "    @MainActor")
        # One sideways row with 8 pt spacing at every size; no wrapping layout.
        self.assertIn("HStack(spacing: 8) {", chips)
        self.assertNotIn("LazyVGrid", chips)
        # Accessibility sizes: chips size to their text; standard sizes keep 44 pt chips.
        self.assertIn(".lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)", chips)
        self.assertIn(".frame(height: dynamicTypeSize.isAccessibilitySize ? nil : 44)", chips)
        self.assertIn(".frame(minHeight: dynamicTypeSize.isAccessibilitySize ? 44 : nil)", chips)
        self.assertNotIn(".frame(height: 44)", chips)
        self.assertIn(".frame(width: 3, height: 27)", chips)
        self.assertIn(".fixedSize(horizontal: false, vertical: dynamicTypeSize.isAccessibilitySize)", chips)
        # The summary is not squeezed by the spacer at accessibility sizes.
        compact = section(atlas, "                VStack(spacing: 12) {\n                    header", "                .padding(12)")
        self.assertIn("let summaryPriority: Double = dynamicTypeSize.isAccessibilitySize ? 1 : 0", atlas)
        self.assertEqual(compact.count(".layoutPriority(summaryPriority)"), 2)

    def test_accessibility_city_chip_row_bleeds_to_the_panel_edges(self):
        atlas = (IOS / "Views/CityAtlasView.swift").read_text()
        self.assertIn("dynamicTypeSize.isAccessibilitySize ? 16 : 0", section(atlas, "    private var chipRowBleed: CGFloat {", "    @ViewBuilder"))
        chips = section(atlas, "                ScrollView(.horizontal, showsIndicators: false) {", "    @MainActor")
        # First chip keeps the stats' inset; the row runs past the panel padding.
        self.assertIn(".padding(.horizontal, chipRowBleed)", chips)
        self.assertIn(".padding(.horizontal, -chipRowBleed)", chips)
        # Scrolled chips are clipped by the panel's rounded shape at accessibility sizes only.
        self.assertIn(".modifier(CityAtlasPanelClip(enabled: dynamicTypeSize.isAccessibilitySize))", chips)
        clip = section(atlas, "private struct CityAtlasPanelClip: ViewModifier {", "// MARK: - Map")
        self.assertIn("content.clipShape(RoundedRectangle(cornerRadius: 22, style: .continuous))", clip)
        self.assertIn("RoundedRectangle(cornerRadius: 22, style: .continuous)", section(atlas, "    func cityAtlasRail() -> some View {", "// MARK: - Map"))

    def test_atlas_header_controls_offer_the_large_content_viewer(self):
        atlas = (IOS / "Views/CityAtlasView.swift").read_text()
        controls = section(atlas, "    private var atlasHeaderControls: some View {", "    private func focusSelection(")
        self.assertIn('Label("Filters", systemImage: "line.3.horizontal.decrease")', controls)
        self.assertIn('Label("Reset atlas view", systemImage: "scope")', controls)
        self.assertEqual(controls.count(".accessibilityShowsLargeContentViewer {"), 2)

    def test_passport_ships_on_ios_devices_not_only_the_simulator(self):
        view = (IOS / "Views/RailPassportView.swift").read_text()
        gate = section(view, "static var isAvailable: Bool {", "\n    }\n")
        self.assertNotIn("targetEnvironment(simulator)", gate)
        self.assertNotIn("SIMULATOR_MODEL_IDENTIFIER", gate)
        self.assertIn("targetEnvironment(macCatalyst)", gate)
        atlas = (IOS / "Views/CityAtlasView.swift").read_text()
        sheet = section(atlas, ".sheet(isPresented: $showsPassport", "\n        }\n")
        self.assertIn("RailPassportView(store: store.railPassport)", sheet)
        self.assertNotIn("EmptyView()", sheet)
        store = (IOS / "Models/CardWalletStore.swift").read_text()
        init = section(store, "    init() {", "openDatabase()")
        self.assertIn("RailPassportView.isAvailable", init)
        self.assertNotIn("targetEnvironment(simulator)", init)

    @unittest.skipUnless(sys.platform == "darwin" and shutil.which("swiftc"), "Requires macOS Swift and SQLite3")
    def test_generated_saved_records_completion_reopen_and_erase(self):
        utils = (IOS / "NFC/NFCUtils.swift").read_text()
        saved = (IOS / "Models/SavedCardRecord.swift").read_text()
        apps = (IOS / "Models/TransitApplications.swift").read_text()
        china = (IOS / "NFC/Decoders/TUnionDecoder.swift").read_text()
        japan = (IOS / "NFC/Decoders/JapaneseICDecoder.swift").read_text()
        models = (
            section(utils, "public enum ICCardRegion:", "/// Availability follows owned card")
            + section(utils, "struct ResultField:", "struct TransactionDecoderRegistry")
            + section(utils, "extension Data {", "struct BERTLVNode")
            + section(utils, "func formatCurrency(", "func formatFeliCaIDm(")
            + section(utils, "struct TransitCardSnapshot:", "    var transactions: [TransitTransaction] {\n        if let applications")
            + "\n    let scannedAt: Date\n    var applications: [TransitApplication]? = nil\n    var exchangeRate: OctopusExchangeRate? = nil\n}\n"
            + section(utils, "struct OctopusExchangeRate:", "func sortTransactionsByRecency(")
            + (IOS / "Models/ScanResultField.swift").read_text()
            + 'struct SavedCardColor: Codable, Hashable { let red: Double; let green: Double; let blue: Double }\n'
            + section(saved, "enum SavedCardDesign:", "    var transactions: [TransitTransaction]")
            + member(saved, "normalizedHex") + "\n" + member(saved, "rawRecordHasContent") + "\n}\n"
            + section(apps, "struct TransitApplicationRecord:", "    static func merge(existing:") + "\n}\n"
            + section(apps, "extension SavedCardRecord {\n    var applicationSnapshots", "    var identityAliases: Set<String> {\n        Set(applicationSnapshots") + "\n}\n"
        )
        cu, tu = china.split("struct TUnionDecoder:", maxsplit=1)
        decoders = (
            "struct CityUnionDecoder {\n    static let applicationAID = \"A00000000386980701\"\n"
            + "\n".join(member(cu, name) for name in ("decodeTransitRecord", "decodeTransitType", "formatBCDTime", "bigEndianUInt32")) + "\n}\n"
            + "struct TUnionDecoder {\n    static let applicationAID = \"A000000632010105\"\n"
            + "\n".join(member(tu, name) for name in ("decodeTravelRecord", "decodeTravelType", "formatBCDTime")) + "\n}\n"
            + china[china.index("enum CityUnionStationDatabase {"):]
            + "\nstruct JapaneseICDecoder {\n" + section(japan, "    static func decodeTransaction(", "\n}\n\n// MARK: - Profiles") + "\n}\n"
        )
        adapters = r'''
import Foundation
import SQLite3
func resourceURL(forResource name: String, withExtension ext: String) -> URL? {
    let path = URL(fileURLWithPath: CommandLine.arguments[1]).appendingPathComponent(name + "." + ext)
    return FileManager.default.fileExists(atPath: path.path) ? path : nil
}
struct Localizer { static func localize(_ key: String) -> String { key } }
final class BusResolver { static let shared = BusResolver(); func resolve(_ code: Int) -> String? { nil } }
'''
        substitutions = lambda source: source.replace("Bundle.main.url(", "resourceURL(").replace("Bundle.main.path(", "resourcePath(")
        station = (IOS / "Helpers/StationResolver.swift").read_text()
        korea = (IOS / "NFC/Profiles/KoreanTransitCatalog.swift").read_text()
        fixture = (ROOT / "tests/runtime/fixtures/rail_passport.swift").read_text()
        # This harness links the actual core, with only the app presenter omitted.
        # Bundle lookups point to checked-in assets instead of a Simulator bundle.
        core = (IOS / "Models/RailPassport.swift").read_text()
        presenter = section(core, "@MainActor\nfinal class RailPassportStore", "/// Resolve original saved records")
        core = core.replace(presenter, "").replace("import Combine\n", "")
        with tempfile.TemporaryDirectory(prefix="cardbal-passport-") as temporary:
            directory = Path(temporary)
            # Same shipped schema and data, plus a conflicting KR alias to prove
            # ambiguities fail closed rather than picking the first result.
            ambiguous = directory / "ambiguous.sqlite"
            shutil.copy2(RESOURCES / "cardbal_transit.sqlite", ambiguous)
            with sqlite3.connect(ambiguous) as db:
                db.execute("""INSERT INTO station_identifiers (namespace,code,event_kind,station_id)
                            SELECT namespace,'0000001000C9','entry',station_id FROM station_identifiers
                            WHERE namespace='kr.ksx.location' AND code='0000002000C9' AND event_kind='any'""")
                db.execute("""INSERT INTO station_identifiers (namespace,code,event_kind,station_id)
                            SELECT namespace,'332001010000000000','any',station_id FROM station_identifiers
                            WHERE namespace='cn.tunion.station_key' AND code='290000010011' AND event_kind='any'""")
            program = directory / "main.swift"
            helper = '\nfunc resourcePath(forResource name: String, ofType ext: String) -> String? { resourceURL(forResource: name, withExtension: ext)?.path }\n'
            program.write_text(adapters + helper + models + substitutions(decoders + station + korea) + core + fixture)
            profiles = [IOS / "NFC/Profiles" / name for name in (
                "HanicaCardFormat.swift", "RyutoCardFormat.swift", "KMTCardFormat.swift", "FeliCaProfiles.swift",
            )]
            binary = directory / "passport-test"
            build = subprocess.run(["swiftc", str(program), str(IOS / "Utils/DateFormatting.swift"), *map(str, profiles), "-o", str(binary)],
                                   capture_output=True, text=True)
            self.assertEqual(build.returncode, 0, build.stdout + build.stderr)
            run = subprocess.run([str(binary), str(RESOURCES), str(directory)], capture_output=True, text=True)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertIn("PASS: Rail Passport", run.stdout)
