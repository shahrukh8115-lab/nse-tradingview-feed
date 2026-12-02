#!/usr/bin/env python3
"""TradingView UDF-compatible daily metadata feed for NSE price bands.

This is a metadata series, not exchange OHLC candles. The UDF fields are:
open=published band %, high=upper rupee limit, low=lower rupee limit,
close=price status code (0 unavailable, 1 estimated, 2 official),
volume=last traded price.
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
STATUS_CODES = {"UNAVAILABLE": 0, "NO_BAND_OR_UNAVAILABLE": 0,
                "PARTIAL_OFFICIAL_DATA": 0, "ESTIMATED": 1, "OFFICIAL": 2}


def load_rows(symbol):
    # Prefer EQ over BE for duplicate symbol/date pairs.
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
                    pct = float(row.get("BAND_PCT") or 0)
                    last = float(row.get("LAST_PRICE") or 0)
                    status = row.get("BAND_PRICE_STATUS", "UNAVAILABLE").upper()
                    status_code = STATUS_CODES.get(status, 0)
                    if status_code == 2:
                        # Official values are accepted only as a complete upper/lower pair.
                        lower_raw = row.get("OFFICIAL_LOWER_BAND") or row.get("LOWER_BAND") or ""
                        upper_raw = row.get("OFFICIAL_UPPER_BAND") or row.get("UPPER_BAND") or ""
                    elif status_code == 1:
                        lower_raw = row.get("LOWER_BAND_EST") or ""
                        upper_raw = row.get("UPPER_BAND_EST") or ""
                    else:
                        lower_raw = upper_raw = ""
                    lower = float(lower_raw) if lower_raw else 0.0
                    upper = float(upper_raw) if upper_raw else 0.0
                    if lower <= 0 or upper <= 0:
                        # Missing/partial absolute prices must never be advertised as valid.
                        status_code = 0
                        lower = upper = 0.0
                except (ValueError, KeyError):
                    continue
                if pct < 0 or last < 0:
                    continue
                stamp = int(datetime.combine(day, time.min, timezone.utc).timestamp())
                candidate = (stamp, pct, upper, lower, status_code, last,
                             1 if series == "EQ" else 0)
                if stamp not in by_date or candidate[6] > by_date[stamp][6]:
                    by_date[stamp] = candidate
    return [row[:6] for row in sorted(by_date.values())]


class Handler(BaseHTTPRequestHandler):
    server_version = "NSEBandUDF/1.1"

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
                "supported_resolutions": ["1D"], "supports_search": True,
                "supports_group_request": False, "supports_marks": False,
                "supports_timescale_marks": False, "supports_time": True
            })
        if path == "/time":
            return self.send_json(int(datetime.now(timezone.utc).timestamp()))
        if path == "/search":
            query = q.get("query", [""])[0].upper()
            limit = min(int(q.get("limit", ["30"])[0]), 100)
            symbols = set()
            for archive in DATA_DIR.glob("price_bands_*.csv.gz"):
                with gzip.open(archive, "rt", encoding="utf-8", newline="") as stream:
                    for row in csv.DictReader(stream):
                        sym = row.get("SYMBOL", "").upper()
                        if row.get("SERIES", "").upper() in ("EQ", "BE") and query in sym:
                            symbols.add(sym)
            return self.send_json([{"symbol": PREFIX + s, "full_name": PREFIX + s,
                "description": s + " NSE price-band metadata", "exchange": "NSE",
                "ticker": PREFIX + s, "type": "stock"} for s in sorted(symbols)[:limit]])
        if path == "/symbols":
            ticker = q.get("symbol", [""])[0].upper()
            symbol = ticker.removeprefix(PREFIX)
            if not SYMBOL_RE.fullmatch(symbol):
                return self.send_json({"s": "error", "errmsg": "Invalid symbol"}, 400)
            if not load_rows(symbol):
                return self.send_json({"s": "error", "errmsg": "Symbol not found"}, 404)
            return self.send_json({"name": PREFIX + symbol, "ticker": PREFIX + symbol,
                "description": symbol + " NSE band metadata: open=band %, high=upper ₹, low=lower ₹, close=status code",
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
            return self.send_json({"s": "ok", "t": [r[0] for r in selected],
                "o": [r[1] for r in selected], "h": [r[2] for r in selected],
                "l": [r[3] for r in selected], "c": [r[4] for r in selected],
                "v": [r[5] for r in selected]})
        return self.send_json({"s": "error", "errmsg": "Not found"}, 404)

    def log_message(self, fmt, *args):
        print("%s - %s" % (self.address_string(), fmt % args), flush=True)


if __name__ == "__main__":
    host = os.environ.get("HOST", "0.0.0.0")
    port = int(os.environ.get("PORT", "8080"))
    print(f"Serving NSE band UDF on {host}:{port}; archive={DATA_DIR}", flush=True)
    ThreadingHTTPServer((host, port), Handler).serve_forever()
