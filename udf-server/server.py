#!/usr/bin/env python3
"""Minimal TradingView UDF-compatible read-only server for NSE band history.

Bars intentionally chart BAND_PCT as OHLC and LAST_PRICE as volume.
This is a metadata series, not an exchange OHLC price feed. Exact circuit
prices and ASM history are not present in the historical archive.
"""
import csv
import gzip
import json
import os
import re
from datetime import date, datetime, time, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

DATA_DIR = Path(os.environ.get("NSE_DATA_DIR", "data/history"))
PREFIX = "NSEBAND:"
SYMBOL_RE = re.compile(r"^[A-Z0-9._&-]{1,40}$")


def load_rows(symbol):
    # A symbol may have both EQ and BE archive rows for one date. Prefer EQ;
    # use BE only when EQ is absent. Never let CSV ordering choose the bar.
    by_date = {}
    for path in sorted(DATA_DIR.glob("price_bands_*.csv.gz")):
        with gzip.open(path, "rt", encoding="utf-8", newline="") as stream:
            for row in csv.DictReader(stream):
                if row.get("SYMBOL", "").upper() != symbol:
                    continue
                series = row.get("SERIES", "").upper()
                if series not in ("EQ", "BE"):
                    continue
                try:
                    day = date.fromisoformat(row["DATE"])
                    pct = float(row["BAND_PCT"])
                    last = float(row["LAST_PRICE"]) if row.get("LAST_PRICE") else 0.0
                except (ValueError, KeyError):
                    continue
                if not (pct >= 0 and last >= 0):
                    continue
                # TradingView UDF timestamps are Unix seconds. Daily bars are
                # timestamped at 00:00 UTC to avoid local-time DST ambiguity.
                stamp = int(datetime.combine(day, time.min, timezone.utc).timestamp())
                candidate = (stamp, pct, last, 1 if series == "EQ" else 0)
                if stamp not in by_date or candidate[3] > by_date[stamp][3]:
                    by_date[stamp] = candidate
    return [(stamp, pct, last) for stamp, pct, last, _ in sorted(by_date.values())]


class Handler(BaseHTTPRequestHandler):
    server_version = "NSEBandUDF/1.0"

    def send_json(self, payload, status=200):
        body = json.dumps(payload, separators=(",", ":")).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        parsed = urlparse(self.path)
        q = parse_qs(parsed.query)
        path = parsed.path.rstrip("/")
        if path == "/health":
            return self.send_json({"status": "ok", "data_dir": str(DATA_DIR)})
        if path == "/config":
            return self.send_json({
                "supported_resolutions": ["1D"],
                "supports_search": True,
                "supports_group_request": False,
                "supports_marks": False,
                "supports_timescale_marks": False,
                "supports_time": True
            })
        if path == "/time":
            return self.send_json(int(datetime.now(timezone.utc).timestamp()))
        if path == "/search":
            query = q.get("query", [""])[0].upper()
            limit = min(int(q.get("limit", ["30"])[0]), 100)
            symbols = set()
            for path in DATA_DIR.glob("price_bands_*.csv.gz"):
                with gzip.open(path, "rt", encoding="utf-8", newline="") as stream:
                    for row in csv.DictReader(stream):
                        sym = row.get("SYMBOL", "").upper()
                        if row.get("SERIES", "").upper() in ("EQ", "BE") and query in sym:
                            symbols.add(sym)
            return self.send_json([{"symbol": PREFIX + s, "full_name": PREFIX + s,
                "description": s + " NSE price-band percentage", "exchange": "NSE",
                "ticker": PREFIX + s, "type": "stock"} for s in sorted(symbols)[:limit]])
        if path == "/symbols":
            ticker = q.get("symbol", [""])[0].upper()
            symbol = ticker.removeprefix(PREFIX)
            if not SYMBOL_RE.fullmatch(symbol):
                return self.send_json({"s": "error", "errmsg": "Invalid symbol"}, 400)
            rows = load_rows(symbol)
            if not rows:
                return self.send_json({"s": "error", "errmsg": "Symbol not found"}, 404)
            return self.send_json({"name": PREFIX + symbol, "ticker": PREFIX + symbol,
                "description": symbol + " NSE price-band percentage (not OHLC prices)",
                "type": "stock", "session": "0000-2359", "timezone": "Etc/UTC",
                "exchange": "NSE", "minmov": 1, "pricescale": 100,
                "has_intraday": False, "has_no_volume": False,
                "supported_resolutions": ["1D"], "volume_precision": 2,
                "data_status": "endofday"})
        if path == "/history":
            ticker = q.get("symbol", [""])[0].upper()
            symbol = ticker.removeprefix(PREFIX)
            if not SYMBOL_RE.fullmatch(symbol):
                return self.send_json({"s": "error", "errmsg": "Invalid symbol"}, 400)
            try:
                start, end = int(q["from"][0]), int(q["to"][0])
            except (KeyError, ValueError, IndexError):
                return self.send_json({"s": "error", "errmsg": "from and to timestamps are required"}, 400)
            if q.get("resolution", ["1D"])[0] != "1D":
                return self.send_json({"s": "error", "errmsg": "Only 1D resolution is supported"}, 400)
            selected = [r for r in load_rows(symbol) if start <= r[0] <= end]
            if not selected:
                return self.send_json({"s": "no_data"})
            # The chart's OHLC values all equal the NSE band percentage.
            # Volume carries LAST_PRICE. These are explicitly metadata bars.
            return self.send_json({"s": "ok", "t": [r[0] for r in selected],
                "o": [r[1] for r in selected], "h": [r[1] for r in selected],
                "l": [r[1] for r in selected], "c": [r[1] for r in selected],
                "v": [r[2] for r in selected]})
        return self.send_json({"s": "error", "errmsg": "Not found"}, 404)

    def log_message(self, fmt, *args):
        print("%s - %s" % (self.address_string(), fmt % args), flush=True)


if __name__ == "__main__":
    host = os.environ.get("HOST", "0.0.0.0")
    port = int(os.environ.get("PORT", "8080"))
    print(f"Serving NSE band UDF on {host}:{port}; archive={DATA_DIR}", flush=True)
    ThreadingHTTPServer((host, port), Handler).serve_forever()
