import gzip
import json
import tempfile
import unittest
from pathlib import Path

from build_branch_packs import read_config, parse_response, write_pack


class BranchPackTests(unittest.TestCase):
    def test_regions_and_brands_match_app(self):
        version, brands, boxes = read_config()
        self.assertGreater(version, 0)
        self.assertEqual(set(brands), {"UK", "US", "AU", "NZ"})
        self.assertIn("Tesco", brands["UK"])
        self.assertNotIn("Tesco", brands["US"])
        self.assertTrue(all("Starbucks" in tags for tags in brands.values()))
        self.assertEqual(boxes["UK"], (49.5, -11.0, 61.0, 2.0))

    def test_deduplication_and_bounds(self):
        bounds = (49.5, -11, 61, 2)
        item = {"type": "node", "lat": 52.0, "lon": -1.0, "tags": {"brand": "Tesco"}}
        outside = dict(item, lat=10)
        wrong_brand = dict(item, tags={"brand": "Other"})
        data = {"elements": [item, item, outside, wrong_brand]}
        self.assertEqual(parse_response(data, {"Tesco"}, bounds), {("Tesco", 52.0, -1.0)})

    def test_partial_response_rejected(self):
        with self.assertRaises(ValueError):
            parse_response({"remark": "runtime error", "elements": []}, {"Tesco"}, (49, -11, 61, 2))

    def test_pack_round_trip_and_non_destructive_empty(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "UK.json.gz"
            write_pack(path, "UK", 6, {("Tesco", 52.0, -1.0)}, timestamp=1000)
            with gzip.open(path, "rt", encoding="utf-8") as stream:
                pack = json.load(stream)
            self.assertEqual(pack["region"], "UK")
            self.assertEqual(pack["branches"], [["Tesco", 52.0, -1.0]])
            original = path.read_bytes()
            with self.assertRaises(ValueError):
                write_pack(path, "UK", 6, set())
            self.assertEqual(original, path.read_bytes())


if __name__ == "__main__":
    unittest.main()
