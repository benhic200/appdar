#!/usr/bin/env python3
"""Generate real, gzip-compressed OpenStreetMap starter packs for a single Appdar APK.

Use only for release preparation, not per-device requests. The app imports the chosen
country on demand and refreshes it after 30 days. Existing packs are never replaced
on a partial download. All source data is ODbL, see docs/BRANCH_PACKS.md.
"""
import argparse
import gzip
import json
import re
import time
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "data/src/main/kotlin/com/benhic/appdar/data/nearby/NearbyBranchFinder.kt"
OUTPUT = ROOT / "data/src/main/assets/branch-packs"
REGIONS = ("UK", "US", "AU", "NZ")
MIRRORS = ("https://overpass-api.de/api/interpreter",
           "https://overpass.kumi.systems/api/interpreter")


def read_config(source=SOURCE):
    code = source.read_text(encoding="utf-8")
    version = int(re.search(r"BRAND_DB_VERSION\s*=\s*(\d+)", code)[1])
    maps = {}
    for region in (*REGIONS, "GLOBAL"):
        body = re.search(rf"private val {region}_BRANDS = mapOf\((.*?)\n        \)", code, re.S)[1]
        maps[region] = dict(re.findall(r'"([^"\n]+)"\s+to\s+"([^"\n]+)"', body))
        if not maps[region]:
            raise ValueError(f"No brands parsed for {region}")
    bounds = {r: tuple(map(float, re.search(rf'\b{r}\("[^"]+",\s*"([^"]+)"\)', code)[1].split(","))) for r in REGIONS}
    return version, {r: sorted(set((maps[r] | maps["GLOBAL"]).values())) for r in REGIONS}, bounds


def parse_response(payload, allowed, bbox):
    if "remark" in payload or not isinstance(payload.get("elements"), list):
        raise ValueError("Incomplete or invalid Overpass response")
    south, west, north, east = bbox
    result = set()
    for item in payload["elements"]:
        tag = item.get("tags", {}).get("brand", "").replace("’", "'")
        if tag not in allowed:
            continue
        coordinate = item if item.get("type") == "node" else item.get("center", {})
        lat, lon = coordinate.get("lat"), coordinate.get("lon")
        if isinstance(lat, (float, int)) and isinstance(lon, (float, int)) and south <= lat <= north and west <= lon <= east:
            result.add((tag, lat, lon))
    return result


def fetch_group(tags, bbox, wait):
    bounds = ",".join(map(str, bbox))
    queries = "\n".join(f'nwr["brand"={json.dumps(tag, ensure_ascii=False)}]({bounds});' for tag in tags)
    query = f"[out:json][timeout:180][maxsize:104857600];(\n{queries}\n);out center;"
    data = urllib.parse.urlencode({"data": query}).encode()
    for endpoint in MIRRORS:
        try:
            request = urllib.request.Request(endpoint, data=data, headers={
                "User-Agent": "Appdar branch pack builder (https://github.com/benhic200/appdar)"
            })
            with urllib.request.urlopen(request, timeout=240) as response:
                return parse_response(json.load(response), set(tags), bbox)
        except (OSError, ValueError) as exc:
            print(f"{endpoint}: {exc}", flush=True)
            time.sleep(max(wait, 30))
    raise RuntimeError("All Overpass endpoints failed; existing pack kept")


def write_pack(path, region, version, rows, timestamp=None):
    if not rows:
        raise ValueError(f"Refusing to write empty pack for {region}")
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_suffix(".tmp")
    try:
        data = {"region": region, "brandDbVersion": version,
                "generatedAt": timestamp if timestamp is not None else int(time.time() * 1000),
                "source": "© OpenStreetMap contributors; ODbL 1.0",
                "branches": sorted(rows)}
        with gzip.open(temp, "wt", encoding="utf-8", compresslevel=9) as stream:
            json.dump(data, stream, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
        temp.replace(path)
    finally:
        temp.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--regions", nargs="+", choices=REGIONS, default=list(REGIONS))
    parser.add_argument("--output", type=Path, default=OUTPUT)
    parser.add_argument("--wait", type=float, default=10, help="Seconds between queries (minimum 5)")
    parser.add_argument("--list", action="store_true", help="Validate configuration without network access")
    args = parser.parse_args()
    version, brands, bounds = read_config()
    for region in args.regions:
        tags, bbox = brands[region], bounds[region]
        print(f"{region}: {len(tags)} brands, bbox {bbox}", flush=True)
        if args.list:
            continue
        rows = set()
        for i in range(0, len(tags), 12):
            rows.update(fetch_group(tags[i:i+12], bbox, max(args.wait, 5)))
            print(f"  {min(i+12, len(tags))}/{len(tags)} brands: {len(rows)} branches", flush=True)
            time.sleep(max(args.wait, 5))
        destination = args.output / f"{region}.json.gz"
        write_pack(destination, region, version, rows)
        print(f"Saved {destination} ({destination.stat().st_size:,} bytes)", flush=True)


if __name__ == "__main__":
    main()
