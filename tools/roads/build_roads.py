#!/usr/bin/env python3
"""Turns an OpenStreetMap extract into a small road database and reports maxspeed coverage.

Database: cells(key INTEGER PRIMARY KEY, data BLOB), one row per 0.02 degree cell.
key = row * 100000 + column, with row = floor(lat / 0.02) and column = floor(lon / 0.02).
data = repeated little-endian records of 12 bytes:
  int16 lat1, lon1, lat2, lon2 (millionths of a degree from the cell's south-west corner),
  uint8 speed forward, uint8 speed backward (0 = unknown), uint8 flags, int8 layer.
flags: 1 = one way. Data (c) OpenStreetMap contributors, ODbL.
"""
import math, os, re, sqlite3, struct, sys
from collections import defaultdict
import osmium

CELL = 20000          # cell size in millionths of a degree
PIECE = 5000          # longer segments are cut, so offsets always fit in int16
CLASSES = ["motorway", "trunk", "primary", "secondary", "tertiary",
           "unclassified", "residential", "living_street", "service"]
TAOYUAN = (24.58, 25.13, 120.98, 121.48)   # a bounding box, not the city boundary

def speed(value):
    m = re.fullmatch(r"\s*(\d{1,3})(\s*mph)?\s*", value or "")
    if not m:
        return 0
    v = int(m[1])
    if m[2]:
        v = round(v * 1.609344)
    return v if 0 < v <= 130 else 0

class Roads(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        self.cells = defaultdict(bytearray)
        self.stats = defaultdict(lambda: [0.0, 0.0])   # (area, class) -> [km, km with a limit]

    def way(self, w):
        tags = w.tags
        kind = (tags.get("highway") or "").replace("_link", "")
        if kind not in CLASSES:
            return
        common = speed(tags.get("maxspeed:motorcycle")) or speed(tags.get("maxspeed"))
        forward = speed(tags.get("maxspeed:forward")) or common
        backward = speed(tags.get("maxspeed:backward")) or common
        oneway = tags.get("oneway")
        implied = kind == "motorway" or tags.get("junction") == "roundabout"
        flags = 1 if oneway in ("yes", "1", "-1", "true") or (implied and oneway != "no") else 0
        try:
            layer = max(-5, min(5, int(tags.get("layer", "0"))))
        except ValueError:
            layer = 0
        points = [(n.location.lat, n.location.lon) for n in w.nodes if n.location.valid()]
        if oneway == "-1":
            points.reverse()
            forward, backward = backward, forward
        for (a, b), (c, d) in zip(points, points[1:]):
            km = math.hypot((c - a) * 111.2, (d - b) * 111.2 * math.cos(math.radians(a)))
            areas = ["all"]
            if TAOYUAN[0] <= a <= TAOYUAN[1] and TAOYUAN[2] <= b <= TAOYUAN[3]:
                areas.append("taoyuan")
            for area in areas:
                total = self.stats[(area, kind)]
                total[0] += km
                if forward or backward:
                    total[1] += km
            self.add(round(a * 1e6), round(b * 1e6), round(c * 1e6), round(d * 1e6),
                     forward, backward, flags, layer)

    def add(self, y1, x1, y2, x2, forward, backward, flags, layer):
        pieces = max(1, math.ceil(max(abs(y2 - y1), abs(x2 - x1)) / PIECE))
        for i in range(pieces):
            a = y1 + (y2 - y1) * i // pieces
            b = x1 + (x2 - x1) * i // pieces
            c = y1 + (y2 - y1) * (i + 1) // pieces
            d = x1 + (x2 - x1) * (i + 1) // pieces
            for row, col in {(a // CELL, b // CELL), (c // CELL, d // CELL)}:
                self.cells[row * 100000 + col] += struct.pack(
                    "<4h2BBb", a - row * CELL, b - col * CELL, c - row * CELL, d - col * CELL,
                    forward, backward, flags, layer)

def report(stats):
    lines = ["## Speed limit coverage (share of road length with maxspeed)", "",
             "| Road class | Taiwan km | with limit | Taoyuan box km | with limit |",
             "|---|---|---|---|---|"]
    totals = {"all": [0.0, 0.0], "taoyuan": [0.0, 0.0]}
    def cell(km, known):
        return f"{km:,.0f} | {100 * known / km:.0f}%" if km else "0 | -"
    for kind in CLASSES:
        row = []
        for area in ("all", "taoyuan"):
            km, known = stats.get((area, kind), (0.0, 0.0))
            totals[area][0] += km
            totals[area][1] += known
            row.append(cell(km, known))
        lines.append(f"| {kind} | {' | '.join(row)} |")
    lines.append(f"| **total** | {cell(*totals['all'])} | {cell(*totals['taoyuan'])} |")
    return "\n".join(lines)

def main(source, target):
    roads = Roads()
    roads.apply_file(source, locations=True)
    if os.path.exists(target):
        os.remove(target)
    db = sqlite3.connect(target)
    db.execute("CREATE TABLE cells(key INTEGER PRIMARY KEY, data BLOB NOT NULL)")
    db.executemany("INSERT INTO cells VALUES (?, ?)",
                   ((k, bytes(v)) for k, v in sorted(roads.cells.items())))
    db.commit()
    db.execute("VACUUM")
    db.close()
    text = report(roads.stats)
    biggest = max((len(v) for v in roads.cells.values()), default=0)
    text += (f"\n\nDatabase: {os.path.getsize(target) / 1e6:.1f} MB, {len(roads.cells):,} cells, "
             f"largest cell {biggest / 1000:.0f} kB")
    print(text)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as f:
            f.write(text + "\n")

if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
