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

## Live deployment

The service is deployed on Render from `feature/historical-circuit-data`:

- Base URL: https://nse-band-udf-q1lr.onrender.com
- Health: https://nse-band-udf-q1lr.onrender.com/health
- TradingView config: https://nse-band-udf-q1lr.onrender.com/config
- Symbol search: https://nse-band-udf-q1lr.onrender.com/search?query=REL&limit=5

The 2026 historical archive was generated for the range 2026-01-01 through
2026-12-01 and committed as `data/history/price_bands_2026.csv.gz`. The
backfill workflow validates the compressed archive and its date/symbol
coverage before committing it. The Render deployment is configured for
automatic deploys from this feature branch.

Before relying on the public service, verify the live JSON responses for
`/health`, `/config`, `/search`, `/symbols`, and `/history` in a browser or
HTTP client. Process health alone does not prove that historical data is
being served correctly.

## TradingView connection

In TradingView, use the Charting Library with a custom UDF-compatible datafeed
pointing to the base URL above. Search for symbols using the prefix
`NSEBAND:` (for example `NSEBAND:RELIANCE`) and select daily resolution
(`1D`). This is not a Pine Script data source and does not add a feed to the
standard TradingView website by itself; a custom Charting Library integration
is required.
