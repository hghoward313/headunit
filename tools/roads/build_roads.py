#!/usr/bin/env python3
"""Turns an OpenStreetMap extract into a small road database and reports maxspeed coverage.

Database: cells(key INTEGER PRIMARY KEY, data BLOB), one row per 0.02 degree cell.
key = row * 100000 + column, with row = floor(lat / 0.02) and column = floor(lon / 0.02).
data = repeated little-endian records of 12 bytes:
  int16 lat1, lon1, lat2, lon2 (millionths of a degree from the cell's south-west corner),
  uint8 speed forward, uint8 speed backward (0 = unknown), uint8 flags, int8 layer.
flags: 1 = one way, 2 = forward limit is an estimate, 4 = backward limit is an estimate.

A limit comes from, in this order: a camera or provincial road sign within 150 m, the
OpenStreetMap maxspeed, a camera or sign within 500 m on the same road, and last the
statutory default, which is marked as an estimate.
Data (c) OpenStreetMap contributors (ODbL); National Police Agency and Highway Bureau
open data (Open Government Data License).
"""
import csv, math, os, re, sqlite3, struct, sys
from collections import defaultdict
import osmium

CELL = 20000          # cell size in millionths of a degree
PIECE = 5000          # longer segments are cut, so offsets always fit in int16
CLASSES = ["motorway", "trunk", "primary", "secondary", "tertiary",
           "unclassified", "residential", "living_street", "service"]
NORTH = (24.58, 25.30, 120.98, 122.01)   # box around Taipei, New Taipei, Keelung, Taoyuan
NEAR, FAR = 150, 500     # metres a camera or sign reaches: over OSM, then only into gaps
MATCH = 35               # metres from a point to the road it belongs to
GRID = 0.002
BEARINGS = {"南向北": 0, "北上": 0, "北向南": 180, "南下": 180, "西向東": 90, "東向西": 270}

def speed(value):
    m = re.fullmatch(r"\s*(\d{1,3})(\s*mph)?\s*", value or "")
    if not m:
        return 0
    v = int(m[1])
    if m[2]:
        v = round(v * 1.609344)
    return v if 0 < v <= 130 else 0

def read_csv(path):
    raw = open(path, "rb").read()
    for encoding in ("utf-8-sig", "cp950", "utf-16"):
        try:
            return list(csv.DictReader(raw.decode(encoding).splitlines()))
        except (UnicodeError, csv.Error):
            pass
    return []

def number(value):
    try:
        return float(value)
    except (TypeError, ValueError):
        return None

def limit_in(text):
    """The limit written on a sign: the last multiple of five between 20 and 110."""
    found = [int(v) for v in re.findall(r"\d+", text or "") if 20 <= int(v) <= 110 and int(v) % 5 == 0]
    return found[-1] if found else 0

def load_points(cameras, signs, notes):
    points = []
    for row in read_csv(cameras) if cameras else []:
        lat, lon, v = number(row.get("Latitude")), number(row.get("Longitude")), limit_in(row.get("limit"))
        if lat and lon and v and 21 < lat < 27:
            bearing = next((b for k, b in BEARINGS.items() if k in (row.get("direct") or "")), None)
            motorway = (row.get("CityName") or "").startswith("國道")
            points.append((lat, lon, v, bearing, motorway, "camera"))
    notes.append(f"Speed cameras read: {len(points):,}")
    rows = read_csv(signs) if signs and os.path.exists(signs) else []
    if not rows:
        notes.append("**Provincial road signs: file missing or unreadable.**")
        return points
    keys = list(rows[0])
    def column(*words):
        return next((k for k in keys if k and all(w.lower() in k.lower() for w in words)), None)
    east, north = column("WGS84", "E"), column("WGS84", "N")
    east = next((k for k in keys if k and "WGS84" in k and re.search(r"[-_]E[-_]", k)), east)
    north = next((k for k in keys if k and "WGS84" in k and re.search(r"[-_]N[-_]", k)), north)
    content, kind = column("牌面內容"), column("種類")
    notes.append("Sign columns: " + ", ".join(str(k) for k in keys))
    samples, before = defaultdict(int), len(points)
    for row in rows:
        lat, lon = number(row.get(north)), number(row.get(east))
        samples[f"{row.get(kind)} / {row.get(content)}"] += 1
        v = limit_in(row.get(content))
        if lat and lon and v and 21 < lat < 27 and "解除" not in f"{row.get(kind)}{row.get(content)}":
            points.append((lat, lon, v, None, False, "sign"))
    notes.append("Sign values (most common): " + "; ".join(
        f"{k} × {n}" for k, n in sorted(samples.items(), key=lambda x: -x[1])[:12]))
    notes.append(f"Provincial road signs used: {len(points) - before:,} of {len(rows):,}")
    return points

def metres(lat1, lon1, lat2, lon2):
    return math.hypot((lat2 - lat1) * 111200, (lon2 - lon1) * 111200 * math.cos(math.radians(lat1)))

def to_segment(lat, lon, s):
    k = math.cos(math.radians(lat))
    ax, ay, bx, by = (s[1] - lon) * k, s[0] - lat, (s[3] - lon) * k, s[2] - lat
    dx, dy = bx - ax, by - ay
    t = 0 if dx == dy == 0 else max(0, min(1, -(ax * dx + ay * dy) / (dx * dx + dy * dy)))
    return math.hypot(ax + t * dx, ay + t * dy) * 111200

class Roads(osmium.SimpleHandler):
    def __init__(self):
        super().__init__()
        # [lat1, lon1, lat2, lon2, forward, backward, oneway, layer, class, road, way]
        self.segments = []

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
        road = tags.get("name") or tags.get("ref")
        # a 158 cc motorcycle may not use these, so the app must never match them
        banned = kind == "motorway" or tags.get("motorroad") == "yes" or tags.get("motorcycle") == "no"
        for (a, b), (c, d) in zip(points, points[1:]):
            # long stretches are cut so a camera only reaches its share of them
            n = max(1, math.ceil(metres(a, b, c, d) / 100))
            for i in range(n):
                self.segments.append([a + (c - a) * i / n, b + (d - b) * i / n,
                                      a + (c - a) * (i + 1) / n, b + (d - b) * (i + 1) / n,
                                      forward, backward, flags, layer, kind, road, w.id, banned])

    def apply_points(self, points, notes):
        def key(lat, lon):
            return (int(lat // GRID), int(lon // GRID))
        wanted = set()
        for p in points:
            r, c = key(p[0], p[1])
            wanted.update((r + i, c + j) for i in range(-3, 4) for j in range(-3, 4))
        index = defaultdict(list)
        for i, s in enumerate(self.segments):
            k = key((s[0] + s[2]) / 2, (s[1] + s[3]) / 2)
            if k in wanted:
                index[k].append(i)
        best = {}   # (segment, direction) -> (distance, limit)
        matched = defaultdict(int)
        for lat, lon, v, bearing, motorway, source in points:
            r, c = key(lat, lon)
            near = [i for x in range(-3, 4) for y in range(-3, 4) for i in index.get((r + x, c + y), ())]
            usable = [i for i in near if (self.segments[i][8] == "motorway") == motorway]
            if not usable:
                continue
            home = min(usable, key=lambda i: to_segment(lat, lon, self.segments[i]))
            if to_segment(lat, lon, self.segments[home]) > MATCH:
                continue
            matched[source] += 1
            road, way = self.segments[home][9], self.segments[home][10]
            for i in usable:
                s = self.segments[i]
                if not (s[10] == way or (road and s[9] == road)):
                    continue
                d = metres(lat, lon, (s[0] + s[2]) / 2, (s[1] + s[3]) / 2)
                if d > FAR:
                    continue
                heading = math.degrees(math.atan2(
                    (s[3] - s[1]) * math.cos(math.radians(s[0])), s[2] - s[0])) % 360
                for direction, h in ((0, heading), (1, (heading + 180) % 360)):
                    if bearing is not None and abs((h - bearing + 180) % 360 - 180) > 90:
                        continue
                    if d < best.get((i, direction), (1e9, 0))[0]:
                        best[(i, direction)] = (d, v)
        for source in ("camera", "sign"):
            total = sum(1 for p in points if p[5] == source)
            notes.append(f"Matched to a road: {matched[source]:,} of {total:,} {source}s")
        return best

    def build(self, points, notes):
        best = self.apply_points(points, notes)
        self.cells = defaultdict(bytearray)
        self.stats = defaultdict(lambda: [0.0, 0.0, 0.0, 0.0, 0.0])  # km, points, osm, estimate, none
        for i, (a, b, c, d, forward, backward, flags, layer, kind, _, _, banned) in enumerate(self.segments):
            limits, sources = [forward, backward], [2 if forward else 4, 2 if backward else 4]
            for direction in (0, 1):
                hit = best.get((i, direction))
                if hit and (hit[0] <= NEAR or not limits[direction]):
                    limits[direction], sources[direction] = hit[1], 1
                elif not limits[direction] and kind != "motorway":
                    limits[direction] = 30 if kind in ("residential", "living_street", "service") else 50
                    sources[direction] = 3
                    flags |= 2 << direction
            km = metres(a, b, c, d) / 1000
            areas = ["all"]
            if NORTH[0] <= a <= NORTH[1] and NORTH[2] <= b <= NORTH[3]:
                areas.append("north")
            for area in areas:
                total = self.stats[(area, kind)]
                total[0] += km
                total[sources[0]] += km
            if banned:
                continue
            self.add(round(a * 1e6), round(b * 1e6), round(c * 1e6), round(d * 1e6),
                     limits[0], limits[1], flags, layer)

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
    lines = []
    for area, title in (("north", "Taipei / New Taipei / Keelung / Taoyuan (bounding box)"), ("all", "Taiwan")):
        lines += ["", f"## {title}", "", "| Road class | km | camera or sign | OSM | estimate | unknown |",
                  "|---|---|---|---|---|---|"]
        total = [0.0] * 5
        def row(name, v):
            share = " | ".join(f"{100 * x / v[0]:.0f}%" for x in v[1:]) if v[0] else "- | - | - | -"
            return f"| {name} | {v[0]:,.0f} | {share} |"
        for kind in CLASSES:
            v = stats.get((area, kind), [0.0] * 5)
            total = [t + x for t, x in zip(total, v)]
            lines.append(row(kind, v))
        lines.append(row("**total**", total))
    return "\n".join(lines)

def main(source, target, cameras=None, signs=None):
    notes = ["## Sources"]
    points = load_points(cameras, signs, notes)
    roads = Roads()
    roads.apply_file(source, locations=True)
    roads.build(points, notes)
    if os.path.exists(target):
        os.remove(target)
    db = sqlite3.connect(target)
    db.execute("CREATE TABLE cells(key INTEGER PRIMARY KEY, data BLOB NOT NULL)")
    db.executemany("INSERT INTO cells VALUES (?, ?)",
                   ((k, bytes(v)) for k, v in sorted(roads.cells.items())))
    db.execute("CREATE TABLE cameras(lat REAL, lon REAL, lim INTEGER, bearing INTEGER)")
    db.executemany("INSERT INTO cameras VALUES (?, ?, ?, ?)",
                   [(p[0], p[1], p[2], p[3]) for p in points if p[5] == "camera" and not p[4]])
    db.commit()
    db.execute("VACUUM")
    db.close()
    biggest = max((len(v) for v in roads.cells.values()), default=0)
    text = "\n\n".join(notes) + "\n" + report(roads.stats)
    text += (f"\n\nDatabase: {os.path.getsize(target) / 1e6:.1f} MB, {len(roads.cells):,} cells, "
             f"largest cell {biggest / 1000:.0f} kB")
    print(text)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as f:
            f.write(text + "\n")

if __name__ == "__main__":
    main(*sys.argv[1:])
