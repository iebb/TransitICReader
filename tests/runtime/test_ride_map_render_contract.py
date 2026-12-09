"""Ride map per-update work: source contracts plus an optional Swift harness.

The harness runs extracted production methods against MapKit stand-ins; it is
not a simulator, an app build, or evidence of native MapKit rendering.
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


class RideMapRouteStyleTests(unittest.TestCase):
    def test_update_restyles_routes_only_when_highlight_changes(self):
        source = SOURCE.read_text()
        update = declaration(source, "func updateUIView(_ mapView: MKMapView")
        self.assertNotIn("setNeedsDisplay", update)
        self.assertNotIn("renderer.lineWidth", update)
        self.assertIn("let previousHighlightedRouteID = coordinator.highlightedRouteID", update)
        self.assertIn(
            "if previousHighlightedRouteID != highlightedRouteID {\n"
            "            Coordinator.restyleRoutes(on: mapView, from: previousHighlightedRouteID, to: highlightedRouteID)",
            update,
        )
        restyle = declaration(source, "static func restyleRoutes(")
        self.assertIn("guard old != new else { continue }", restyle)
        self.assertEqual(source.count("setNeedsDisplay()"), 1)

    def test_new_renderers_take_the_current_highlight(self):
        source = SOURCE.read_text()
        renderer = declaration(source, "func mapView(_ mapView: MKMapView, rendererFor overlay: MKOverlay)")
        self.assertIn("Self.routeStyle(routeID: routeID, highlightedRouteID: highlightedRouteID)", renderer)

    @unittest.skipUnless(shutil.which("swift"), "Swift CLI unavailable; source contracts still run")
    def test_extracted_restyle_touches_only_changed_routes(self):
        source = SOURCE.read_text()
        style = declaration(source, "static func routeStyle(")
        restyle = declaration(source, "static func restyleRoutes(")
        harness = r'''
import CoreGraphics

struct RideMapRoute { typealias ID = String }
protocol MKOverlay: AnyObject {}
final class MKPolyline: MKOverlay { var title: String?; init(_ t: String) { title = t } }
class MKOverlayRenderer {}
final class MKPolylineRenderer: MKOverlayRenderer {
    var lineWidth: CGFloat = 0; var alpha: CGFloat = 0; var redraws = 0
    func setNeedsDisplay() { redraws += 1 }
}
final class MKMapView {
    var overlays: [MKOverlay] = []
    var renderers: [String: MKPolylineRenderer] = [:]
    func renderer(for overlay: MKOverlay) -> MKOverlayRenderer? { renderers[(overlay as! MKPolyline).title!] }
}
enum Coordinator {
    __STYLE__
    __RESTYLE__
}
func check(_ condition: @autoclosure () -> Bool, _ label: String) { if !condition() { fatalError(label) } }
let map = MKMapView()
for id in ["a", "b", "c", "d"] {
    map.overlays.append(MKPolyline(id))
    let r = MKPolylineRenderer(); let s = Coordinator.routeStyle(routeID: id, highlightedRouteID: "a")
    r.lineWidth = s.width; r.alpha = s.alpha; map.renderers[id] = r
}
Coordinator.restyleRoutes(on: map, from: "a", to: "a")
check(map.renderers.values.allSatisfy { $0.redraws == 0 }, "same highlight redraws nothing")
Coordinator.restyleRoutes(on: map, from: "a", to: "b")
check(map.renderers["a"]!.redraws == 1 && map.renderers["b"]!.redraws == 1, "old and new highlight redraw")
check(map.renderers["c"]!.redraws == 0 && map.renderers["d"]!.redraws == 0, "other routes untouched")
check(map.renderers["b"]!.lineWidth == 6 && map.renderers["a"]!.alpha == 0.3, "styles applied")
Coordinator.restyleRoutes(on: map, from: "b", to: nil)
check(map.renderers.values.allSatisfy { $0.lineWidth == 3.5 && $0.alpha == 0.85 }, "clearing restores all")
print("PASS: restyle only changed routes")
'''
        harness = harness.replace("__STYLE__", style).replace("__RESTYLE__", restyle)
        with tempfile.TemporaryDirectory(prefix="ride-map-render-test-") as directory:
            path = Path(directory) / "main.swift"
            path.write_text(harness)
            result = subprocess.run([shutil.which("swift"), str(path)], text=True, capture_output=True, timeout=60)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("PASS: restyle only changed routes", result.stdout)


if __name__ == "__main__":
    unittest.main()
