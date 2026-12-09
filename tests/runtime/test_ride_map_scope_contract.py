"""Ride map in-view scope and record lists: source contracts plus an optional Swift harness.

The harness runs the extracted memo types against stand-ins; it is not a
simulator, an app build, or evidence of SwiftUI layout.
"""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

from tools.paths import ROOT


SOURCE = ROOT / "ios/CardBal/Views/RideMapView.swift"


def declaration(source, marker):
    start = source.index(marker)
    opening = source.index("{", start)
    depth = 1
    cursor = opening + 1
    while depth:
        depth += (source[cursor] == "{") - (source[cursor] == "}")
        cursor += 1
    return source[start:cursor]


class RideMapScopeTests(unittest.TestCase):
    def test_record_lists_are_lazy_and_keep_their_heights(self):
        source = SOURCE.read_text()
        records = declaration(source, "private var recordsPanel: some View")
        self.assertIn("LazyVStack(spacing: 8)", records)
        self.assertNotIn("\n                VStack(spacing: 8)", records)
        self.assertIn(".frame(maxHeight: 260)", records)
        self.assertIn("ForEach(scopedPoints)", records)
        station = declaration(source, "private func stationDetailPanel(point: RideMapPoint)")
        self.assertIn("LazyVStack(spacing: 8)", station)
        self.assertIn(".frame(maxHeight: 220)", station)
        self.assertIn("ForEach(point.hits)", station)

    def test_scope_is_memoised_per_region_data_and_station(self):
        source = SOURCE.read_text()
        self.assertIn("@State private var scopeCache = RideMapScopeCache()", source)
        self.assertEqual(source.count("screenDataRevision &+= 1"), 1)
        self.assertIn("screenData = result.0\n        screenDataRevision &+= 1", source)
        scope = declaration(source, "private var scope: RideMapScope")
        self.assertIn(
            "RideMapScopeKey(region: region, dataRevision: screenDataRevision, stationID: stationID)", scope
        )
        self.assertIn("scopeCache.scope(for: key)", scope)
        self.assertIn("private var scopedPoints: [RideMapPoint] { scope.points }", source)
        self.assertIn("private var scopedRoutes: [RideMapRoute] { scope.routes }", source)
        # The region filters run only inside the memoised computations.
        self.assertEqual(source.count("isVisible($0.coordinate, in: region)"), 1)
        self.assertEqual(source.count("isVisible($0, in: region)"), 1)
        self.assertIn("isVisible($0.coordinate, in: region)", declaration(source, "private func computeScopedPoints"))
        self.assertIn("isVisible($0, in: region)", declaration(source, "private func computeScopedRoutes"))
        stats = declaration(source, "private var statsBar: some View")
        self.assertIn('value: "\\(scope.cardIDs.count)"', stats)
        self.assertIn('value: "\\(scope.recordCount)"', stats)
        self.assertNotIn("reduce", stats)
        self.assertNotIn("flatMap", stats)

    @unittest.skipUnless(shutil.which("swift"), "Swift CLI unavailable; source contracts still run")
    def test_extracted_scope_memo(self):
        source = SOURCE.read_text()
        parts = {
            "__SCOPE__": declaration(source, "private struct RideMapScope {"),
            "__KEY__": declaration(source, "private struct RideMapScopeKey"),
            "__CACHE__": declaration(source, "private final class RideMapScopeCache"),
        }
        harness = r'''
struct CLLocationCoordinate2D { var latitude: Double; var longitude: Double }
struct MKCoordinateSpan { var latitudeDelta: Double; var longitudeDelta: Double }
struct MKCoordinateRegion { var center: CLLocationCoordinate2D; var span: MKCoordinateSpan }
struct RideMapPointHit { let cardID: String }
struct RideMapPoint { let id: String; let hits: [RideMapPointHit] }
struct RideMapRoute { let id: String; let cardID: String }
__SCOPE__
__KEY__
__CACHE__
func check(_ condition: @autoclosure () -> Bool, _ label: String) { if !condition() { fatalError(label) } }
func region(_ lat: Double) -> MKCoordinateRegion {
    MKCoordinateRegion(center: CLLocationCoordinate2D(latitude: lat, longitude: 139),
                       span: MKCoordinateSpan(latitudeDelta: 1, longitudeDelta: 1))
}
private func runTests() {
    let cache = RideMapScopeCache()
    var computes = 0
    func scope(_ key: RideMapScopeKey) -> RideMapScope {
        cache.scope(for: key) {
            computes += 1
            return RideMapScope(
                points: [RideMapPoint(id: "p", hits: [RideMapPointHit(cardID: "a"), RideMapPointHit(cardID: "b")]),
                         RideMapPoint(id: "q", hits: [RideMapPointHit(cardID: "a")])],
                routes: [RideMapRoute(id: "r", cardID: "c")]
            )
        }
    }
    let first = scope(RideMapScopeKey(region: region(35), dataRevision: 1, stationID: nil))
    for _ in 0..<12 { _ = scope(RideMapScopeKey(region: region(35), dataRevision: 1, stationID: nil)) }
    check(computes == 1, "repeat body reads hit the memo")
    check(first.recordCount == 3 && first.cardIDs == ["a", "b", "c"], "derived counts")
    _ = scope(RideMapScopeKey(region: region(36), dataRevision: 1, stationID: nil))
    check(computes == 2, "settled region recomputes")
    _ = scope(RideMapScopeKey(region: region(36), dataRevision: 2, stationID: nil))
    check(computes == 3, "reload recomputes")
    _ = scope(RideMapScopeKey(region: region(36), dataRevision: 2, stationID: "p"))
    check(computes == 4, "station change recomputes")
    print("PASS: scope memo")
}
runTests()
'''
        for marker, content in parts.items():
            harness = harness.replace(marker, content)
        with tempfile.TemporaryDirectory(prefix="ride-map-scope-test-") as directory:
            path = Path(directory) / "main.swift"
            path.write_text(harness)
            result = subprocess.run([shutil.which("swift"), str(path)], text=True, capture_output=True, timeout=60)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("PASS: scope memo", result.stdout)


if __name__ == "__main__":
    unittest.main()
