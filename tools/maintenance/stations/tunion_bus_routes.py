"""Extract reviewed route names (not stations) from the pinned Trip Reader snapshot."""
import hashlib
import json
import re
from collections import Counter

from tools.paths import ROOT

SOURCE = ROOT / "data/maintenance/tunion_tripreader_source.json"
OUTPUT = ROOT / "data/stations/routes/raw/tunion_bus_routes.tsv"
FOLDERS = {"2900": "Shanghai", "1610": "Shanxi/Taiyuan"}
COMPOUND = {"1663": "1663/张堰3", "3455": "青浦6/7", "4131": "青浦16/21"}
EXPECTED_SHA256 = "6ef4c7219bf0151a39a37e4a9358112fd47115dd75f1748f91f034299eb9633a"


def render(lines):
    routes = {}
    excluded = {}
    for row in lines:
        city = row["city_id"]
        if row["csv_file"] != "bus-tu.csv" or city == "2220":  # Dalian operators and BRT
            continue
        code, name = row["line_code"], row["line"]
        if (city not in FOLDERS or row["city_folder"] != FOLDERS[city] or row["type"] != "公交"
                or row["station_count"] != 0 or not re.fullmatch(r"[0-9A-F]{4}", code)
                or not name or name.strip() != name or any(c in name for c in "\t\r\n")):
            raise ValueError(f"Unreviewed bus row: {city}/{code}")
        if city == "2900" and code in COMPOUND:
            if code in excluded or name != COMPOUND[code]:
                raise ValueError(f"Changed compound label: {city}/{code}")
            excluded[code] = name
            continue
        if "/" in name or (city, code) in routes:
            raise ValueError(f"Ambiguous bus route: {city}/{code}")
        routes[city, code] = name
    if excluded != COMPOUND or Counter(c for c, _ in routes) != {"2900": 337, "1610": 172}:
        raise ValueError("Route coverage changed; review the source before rebuilding")
    table = ''.join(f"{city}\t{code}\t{name}\n" for (city, code), name in sorted(routes.items())).encode("utf-8")
    if hashlib.sha256(table).hexdigest() != EXPECTED_SHA256:
        raise ValueError("Route names changed; review the source before rebuilding")
    return table


def snapshot():
    return json.loads(SOURCE.read_text(encoding="utf-8"))["lines"].values()


if __name__ == "__main__":
    table = render(snapshot())
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_bytes(table)
