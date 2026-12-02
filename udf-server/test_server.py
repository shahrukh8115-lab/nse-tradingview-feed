import gzip
import importlib.util
import json
import os
import tempfile
import threading
import time
import unittest
import urllib.request
from pathlib import Path

SPEC = importlib.util.spec_from_file_location("udf_server", Path(__file__).with_name("server.py"))
udf = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(udf)


class UdfServerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        udf.DATA_DIR = Path(self.tmp.name)
        archive = udf.DATA_DIR / "price_bands_2026.csv.gz"
        with gzip.open(archive, "wt", encoding="utf-8", newline="") as f:
            f.write("DATE,SOURCE_DATE,SYMBOL,SERIES,BAND_PCT,BAND_LABEL,PREV_CLOSE,LAST_PRICE\n")
            f.write("2026-11-30,2026-11-27,RELIANCE,EQ,5,5%,1450,1470\n")
            f.write("2026-12-01,2026-11-30,RELIANCE,EQ,10,10%,1470,1490\n")
            f.write("2026-12-01,2026-11-30,RELIANCE,BE,20,20%,1470,1490\n")
        self.server = udf.ThreadingHTTPServer(("127.0.0.1", 0), udf.Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.base = "http://127.0.0.1:%d" % self.server.server_address[1]

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)
        self.tmp.cleanup()

    def get(self, path):
        with urllib.request.urlopen(self.base + path) as response:
            return json.loads(response.read())

    def test_config_and_search(self):
        self.assertIn("1D", self.get("/config")["supported_resolutions"])
        results = self.get("/search?query=REL")
        self.assertEqual(results[0]["ticker"], "NSEBAND:RELIANCE")

    def test_history_is_dated_and_eq_be_deduped(self):
        start = int(time.mktime(time.strptime("2026-11-29", "%Y-%m-%d")))
        end = int(time.mktime(time.strptime("2026-12-02", "%Y-%m-%d")))
        result = self.get(f"/history?symbol=NSEBAND:RELIANCE&resolution=1D&from={start}&to={end}")
        self.assertEqual(result["s"], "ok")
        self.assertEqual(len(result["t"]), 2)
        self.assertEqual(result["o"], [5.0, 10.0])
        self.assertEqual(result["h"], result["o"])
        self.assertEqual(result["l"], result["o"])
        self.assertEqual(result["c"], result["o"])
        self.assertEqual(result["v"], [1470.0, 1490.0])

    def test_no_history_response(self):
        result = self.get("/history?symbol=NSEBAND:UNKNOWN&resolution=1D&from=0&to=9999999999")
        self.assertEqual(result["s"], "no_data")


if __name__ == "__main__":
    unittest.main()
