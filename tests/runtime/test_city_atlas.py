"""Guard Cities accessibility and the iOS release surface, including the App Clip."""
import unittest

from tools.paths import ROOT

IOS = ROOT / "ios/CardBal"


def section(source, start, end):
    return source[source.index(start):source.index(end, source.index(start) + len(start))]


class CityAtlasTests(unittest.TestCase):
    def test_rail_passport_is_excluded_from_both_apple_targets(self):
        project = (ROOT / "CardBal.xcodeproj/project.pbxproj").read_text()
        self.assertNotIn("passport", project.lower())
        for target in (IOS, ROOT / "ios/CardBalClip"):
            self.assertTrue(target.is_dir())
            for path in target.rglob("*"):
                self.assertNotIn("passport", path.name.lower(), path)
                if path.suffix in {".swift", ".strings", ".entitlements"} or path.name == "Info.plist":
                    self.assertFalse(b"passport" in path.read_bytes().lower(), path)

    def test_accessibility_cities_header_keeps_filters_and_reset_apart(self):
        atlas = (IOS / "Views/CityAtlasView.swift").read_text()
        header = section(atlas, "    private var header: some View {", "    private var atlasHeaderControls:")
        row, standard = header.split("if dynamicTypeSize.isAccessibilitySize {", 1)[1].split("} else {", 1)
        self.assertIn("HStack(alignment: .top, spacing: 12)", row)
        self.assertIn(".lineLimit(nil)", row)
        self.assertIn(".fixedSize(horizontal: false, vertical: true)", row)
        controls = row.split("HStack(spacing: 8) {", 1)[1]
        self.assertIn("atlasHeaderControls", controls)
        self.assertRegex(controls, r"\.fixedSize\(\)\s+\.layoutPriority\(1\)")
        for layout in (row, standard):
            self.assertNotIn("VStack", layout)
            self.assertEqual(layout.count("atlasHeaderControls"), 1)
            self.assertLess(layout.index('Text("Transit Atlas")'), layout.index("atlasHeaderControls"))
        # Glyphs stop growing at the largest standard size so each fits its 44 pt
        # target; standard sizes (up to xxxLarge) are unaffected.
        glyphs = section(atlas, "    private var atlasHeaderControls: some View {", "    private func focusSelection(")
        self.assertEqual(glyphs.count(".dynamicTypeSize(...DynamicTypeSize.xxxLarge)"), 2)
        self.assertEqual(glyphs.count(".frame(width: 44, height: 44)"), 2)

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
