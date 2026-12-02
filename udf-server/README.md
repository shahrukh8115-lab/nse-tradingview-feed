# NSE Band UDF server

A small, read-only HTTP service implementing the TradingView UDF endpoints
needed for daily historical charting: `/config`, `/search`, `/symbols`,
`/history`, and `/time`.

## Important data meaning

This service exposes a **band-percentage metadata series**, not normal stock
price candles. For `NSEBAND:RELIANCE`, each daily OHLC value equals the NSE
published `BAND_PCT`; volume carries the exact-date bhavdata `LAST_PRICE`.
Only EQ and BE series are exposed. The underlying archive does not contain
verified rupee upper/lower circuit prices or historical ASM state, so neither
is fabricated or returned.

Use the TradingView symbol `NSEBAND:SYMBOL` and daily resolution (`1D`).
Only history actually present in `data/history/price_bands_YYYY.csv.gz` is
returned. Missing sessions are not forward-filled.

## Run locally

From repository root after generating/backfilling the archive:

```bash
NSE_DATA_DIR=./data/history PORT=8080 python3 udf-server/server.py
```

Check `http://localhost:8080/health` and
`http://localhost:8080/config`.

## Deploy with Docker

Build from repository root:

```bash
docker build -f udf-server/Dockerfile -t nse-band-udf .
docker run --rm -p 8080:8080 -v "$PWD/data/history:/app/data/history:ro" nse-band-udf
```

Set `NSE_DATA_DIR` to the mounted archive directory if it differs. Put the
service behind HTTPS and configure access controls/rate limits before public
deployment. This repository does not deploy or host the service.

## UDF endpoints

- `GET /config`: advertises daily bars only
- `GET /search?query=REL&limit=30`: searches EQ/BE symbols
- `GET /symbols?symbol=NSEBAND:RELIANCE`: symbol metadata
- `GET /history?symbol=NSEBAND:RELIANCE&resolution=1D&from=...&to=...`: bars
- `GET /time`: current Unix time
- `GET /health`: process health (not a TradingView endpoint)

The feed is end-of-day only. It is not a broker execution feed and must not be
used as a source of rupee circuit limits.
