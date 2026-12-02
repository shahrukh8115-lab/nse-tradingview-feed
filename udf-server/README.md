# NSE Band UDF server

A small, read-only HTTP service implementing the TradingView UDF endpoints
needed for daily historical charting: `/config`, `/search`, `/symbols`,
`/history`, and `/time`.

## Important data meaning

This service exposes a **band-percentage metadata series**, not normal stock
price candles. For `NSEBAND:RELIANCE`, the UDF OHLC fields carry metadata rather than market candles: `open` = NSE-published `BAND_PCT`, `high` = upper rupee circuit value, `low` = lower rupee circuit value, `close` = provenance code (`0` unavailable, `1` estimated, `2` official), and `volume` = exact-date bhavdata `LAST_PRICE`. The current historical archive contains separately labelled estimates only; it does not currently ingest official absolute circuit prices. Estimates are never represented as official. Only EQ and BE series are exposed.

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

## UDF field mapping

| UDF field | Meaning |
|---|---|
| `open` | Published band percentage |
| `high` | Upper circuit price (currently estimate only when status code is 1) |
| `low` | Lower circuit price (currently estimate only when status code is 1) |
| `close` | Provenance code: 0 unavailable, 1 estimated, 2 official |
| `volume` | Last traded price from bhavdata |

The companion Pine code documents the expected field mapping, but standard TradingView Pine Script cannot connect directly to an arbitrary self-hosted UDF URL. This service is consumable by a custom TradingView Charting Library integration. A normal TradingView website/Pine deployment needs a TradingView-supported symbol source (for example, an approved Pine Seeds data source) rather than this UDF URL.

## UDF endpoints

- `GET /config`: advertises daily bars only
- `GET /search?query=REL&limit=30`: searches EQ/BE symbols
- `GET /symbols?symbol=NSEBAND:RELIANCE`: symbol metadata
- `GET /history?symbol=NSEBAND:RELIANCE&resolution=1D&from=...&to=...`: bars
- `GET /time`: current Unix time
- `GET /health`: process health (not a TradingView endpoint)

The feed is end-of-day only. It is not a broker execution feed and must not be
used as a source of rupee circuit limits.

## Render deployment configuration

The repository contains a Render Blueprint for `feature/historical-circuit-data`. The following is the configured service URL; live availability and current deployment health have not been verified from this workflow:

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
