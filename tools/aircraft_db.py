"""Builds app/src/main/assets/kinds.bin and airlines.csv from the OpenSky aircraft db

Usage: python3 tools/aircraft_db.py <download_dir> <assets_dir>
kinds.bin: sorted big-endian int32 of (icao24 << 3 | kind), kind codes match Kind.code in Models.kt
airlines.csv: iata,icao airline designator pairs, most frequent pairing per IATA code
Data: OpenSky Network aircraft db
"""
import collections
import csv
import os
import re
import struct
import sys
import urllib.request

BASE = "https://s3.opensky-network.org/data-samples/metadata/"
DB = "aircraft-database-complete-2025-08.csv"
TYPES = "doc8643AircraftTypes.csv"
LIGHT, SMALL, BIG, HELI, GLIDER = 1, 2, 3, 4, 5


def classify(cls, wtc, tc, cat):
    """ICAO class (e.g. L2J), wake category (L/M/H/J), typecode, OpenSky category text -> kind or None"""
    cat = cat.lower()
    if cls[:1] in ("H", "G") or "rotorcraft" in cat:
        return HELI
    if tc == "GLID" or "glider" in cat:
        return GLIDER
    if wtc in ("H", "J") or cat.startswith("heavy"):
        return BIG
    if cls[2:3] == "J" or (cls[2:3] == "T" and wtc == "M") or cat.startswith(("small", "large", "high")):
        return SMALL
    if wtc == "L" or cls[2:3] == "P" or cat.startswith(("light", "ultralight")):
        return LIGHT
    return None


def fetch(dir, name):
    path = os.path.join(dir, name)
    if not os.path.exists(path):
        print("downloading", name)
        urllib.request.urlretrieve(BASE + name, path + ".part")
        os.rename(path + ".part", path)
    return path


def main(dl, assets):
    types = {}
    with open(fetch(dl, TYPES), newline="", encoding="utf-8", errors="replace") as f:
        for r in csv.DictReader(f):
            types.setdefault(r["Designator"], (r["Description"], r["WTC"]))

    kinds, pairs = {}, collections.Counter()
    with open(fetch(dl, DB), newline="", encoding="utf-8", errors="replace") as f:
        for r in csv.DictReader(f, quotechar="'"):
            hexid = (r.get("icao24") or "").strip().lower()
            if not re.fullmatch(r"[0-9a-f]{6}", hexid):
                continue
            tc = (r.get("typecode") or "").strip().upper()
            desc, wtc = types.get(tc, ("", ""))
            k = classify((r.get("icaoAircraftClass") or "").strip().upper() or desc, wtc, tc, r.get("categoryDescription") or "")
            if k:
                kinds[int(hexid, 16)] = k
            iata, icao = (r.get("operatorIata") or "").strip().upper(), (r.get("operatorIcao") or "").strip().upper()
            if re.fullmatch(r"[A-Z0-9]{2}", iata) and re.fullmatch(r"[A-Z]{3}", icao):
                pairs[(iata, icao)] += 1

    with open(os.path.join(assets, "kinds.bin"), "wb") as f:
        f.write(b"".join(struct.pack(">i", h << 3 | kinds[h]) for h in sorted(kinds)))
    best = {}
    for (iata, icao), n in pairs.most_common():
        best.setdefault(iata, icao)
    with open(os.path.join(assets, "airlines.csv"), "w") as f:
        f.writelines(f"{k},{v}\n" for k, v in sorted(best.items()))
    print("kinds:", sorted(collections.Counter(kinds.values()).items()), "airlines:", len(best))


assert classify("L2J", "M", "A320", "") == SMALL
assert classify("L2J", "H", "B77W", "") == BIG
assert classify("H1T", "L", "EC35", "") == HELI
assert classify("L1P", "L", "C172", "") == LIGHT
assert classify("", "", "GLID", "") == GLIDER
assert classify("", "", "", "Heavy (> 300000 lbs)") == BIG
assert classify("", "", "", "") is None

if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
