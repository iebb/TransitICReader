"""Both native clients bundle the same stable, offline route-only table."""
import unittest

from tools.maintenance.stations.tunion_bus_routes import OUTPUT, render, snapshot


class BusRouteSourceTests(unittest.TestCase):
    def test_shared_resource_matches_reviewed_source(self):
        self.assertEqual(OUTPUT.read_bytes(), render(snapshot()))
        rows = [line.split("\t") for line in OUTPUT.read_text(encoding="utf-8").splitlines()]
        self.assertEqual(len(rows), 509)
        self.assertEqual(len({(c, name) for c, _, name in rows}), 500)
        by_code = {(c, code): name for c, code, name in rows}
        for code in ("1663", "3455", "4131"):
            self.assertNotIn(("2900", code), by_code)
        self.assertEqual(by_code["1610", "001B"], "1")
        self.assertEqual(by_code["1610", "0012"], "13")
        self.assertEqual(by_code["2900", "4247"], "浦东104")
        for digit in "12":
            self.assertEqual(by_code["2900", "115" + digit], "国际旅游度假区" + digit)

    def test_conflicts_new_cities_and_drift_require_review(self):
        rows = list(snapshot())
        original = next(v for v in rows if v["city_id"] == "1610" and v["csv_file"] == "bus-tu.csv")
        rest = [v for v in rows if v is not original]
        for change in ({"city_id": "9999"}, {"line_code": "12"}, {"line": "B"},
                       {"line": ""}, {"line": "A/B"}, {"type": "地铁"}, {"station_count": 1}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                render(rest + [dict(original, **change)])
        with self.assertRaises(ValueError):
            render(rest)
        with self.assertRaisesRegex(ValueError, "Ambiguous"):
            render(rows + [dict(original, line="another")])
