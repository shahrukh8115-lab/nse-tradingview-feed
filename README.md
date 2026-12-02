# nse-tradingview-feed

Java ETL that collects NSE daily price-band and ASM/LTASM metadata and stores
current snapshots plus dated historical archives. GitHub Actions builds and
validates the feature branch. A hosted TradingView-compatible UDF service is
not included or deployed yet.

---

## Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                    GitHub Actions (daily cron)                   │
│                          ↓                                      │
│                       Main.java                                 │
│                          │                                      │
│          ┌───────────────┴──────────────┐                       │
│          │                              │                       │
│   COLD-START mode               DELTA mode                      │
│   (first run / Monday           (every other trading day)       │
│    / --force-full)                                              │
│          │                              │                       │
│  PriceBandDownloader          DeltaBandUpdater                  │
│  sec_list_DDMMYYYY.csv  eq_band_changes_DDMMYYYY.csv           │
│  (full price-band list) (changed symbols only)                  │
│          │                              │                       │
│          └──────────┬───────────────────┘                       │
│                     │                                           │
│              AsmDownloader (always full refresh)                │
│              asm_DDMMYYYY.csv (~100-300 rows)                   │
│                     │                                           │
│                  DataMerger                                     │
│           mergeFull() / mergeDelta()                            │
│                     │                                           │
│             SeedWriter + OhlcExportWriter                       │
│       data/nse_metadata.csv + nse_udf_ohlc.csv                  │
└─────────────────────────────────────────────────────────────────┘
```

---

## Run Modes

### Cold-Start (Full Extract)

Triggered automatically when **any** of the following is true:

| Condition | Reason |
|---|---|
| `data/cold_start.done` sentinel missing | First-ever run on fresh checkout |
| Today is **Monday** | Weekly re-baseline to prevent drift |
| `--force-full` CLI flag passed | Manual override |

Downloads `sec_list_DDMMYYYY.csv` — NSE's full CM price-band/security list
with the current `PRICE_BAND` value for each listed security. The separate
`circuit_DDMMYYYY.csv` report is labelled **Update Circuit breaker** by NSE;
it is not the full security-wise price-band master. After a successful
cold-start the sentinel file `data/cold_start.done` is written and committed
so that the next daily run knows the baseline exists.

### Delta (Incremental Daily)

Every other trading day (Tue–Fri, no forced flag):

Downloads `eq_band_changes_DDMMYYYY.csv` — **only symbols whose price band
changed today** (~10–50 rows). Only those symbols' seed files are updated;
all others are untouched. This makes the daily run extremely fast.

---

## NSE API Endpoints (Verified May 2026)

All downloads use the NSE reports API:
```
GET https://www.nseindia.com/api/reports
    ?archives=<url-encoded-json>
    &date=DD-MMM-YYYY
    &type=daily
    &mode=single
```

| File | archives name | When used |
|---|---|---|
| `sec_list_DDMMYYYY.csv` | CM - Price Band complete list | Cold-start |
| `eq_band_changes_DDMMYYYY.csv` | Price Band changes from next trade date | Daily delta |
| `/api/reportASM` | Combined long-term and short-term ASM report | Every run |

**Session warm-up (mandatory before any download):**
```
1. GET https://www.nseindia.com
2. GET https://www.nseindia.com/market-data/securities-available-for-trading
   (1.5s pause between each)
```
Without the two-step warm-up NSE returns 401 or an empty response.

---

## Current exports (not yet a TradingView feed)

The ETL writes `data/nse_metadata.csv` and `data/nse_udf_ohlc.csv` as current
symbol snapshots. `nse_udf_ohlc.csv` is a metadata-packing export, not normal
historical OHLC bars: it has no timestamp column and keeps one row per symbol.
The separate `udf-server/` service reads the dated historical archive and
exposes a daily metadata series through TradingView's UDF protocol.

The legacy per-symbol seed format described below is retained for reference;
it should not be interpreted as a deployed or currently validated TradingView
`request.seed()` data source.

```
date,open,high,low,close,volume
2026-05-16,0.00,0.00,0.00,5.00,0
2026-05-17,0.00,0.00,0.00,10.00,13
```

| Column | Contains | Example |
|---|---|---|
| `date` | Trade date | 2026-05-17 |
| `open` | Previous close (0 if from delta/circuit) | 245.30 |
| `high` | Upper circuit level (0 until populated from a verified source) | 0 |
| `low` | Lower circuit level (0 until populated from a verified source) | 0 |
| `close` | Band % (5 / 10 / 20 / 0 = no band) | 5 |
| `volume` | ASM stage code (see below) | 13 |

**ASM stage codes:**

| Code | Meaning |
|---|---|
| 0 | Not under surveillance |
| 11 | STASM Stage I |
| 12 | STASM Stage II |
| 13 | LTASM Stage I |
| 14 | LTASM Stage II |
| 15 | LTASM Stage III |
| 20 | GSM |

---

## Building & Running

```bash
# Build
mvn clean package -q

# Run (delta mode — normal daily)
java -jar target/nse-tradingview-feed.jar

# Run cold-start manually
java -jar target/nse-tradingview-feed.jar --force-full

# Override trade date (e.g. backfill a missed day)
java -jar target/nse-tradingview-feed.jar --date 2026-05-16

# Force full extract for a specific date
java -jar target/nse-tradingview-feed.jar --force-full --date 2026-05-16
```

---

## GitHub Actions

The workflow is configured for daily execution at **04:30 IST (23:00 UTC)**.
Feature-branch push builds and runs the historical smoke tests; it deliberately
skips the normal ETL and data commits. Scheduled/manual ETL runs collect data
when NSE files are available. Monday runs automatically use cold-start mode.

The workflow does not host a UDF server. `UDF_SERVER_URL` is currently unset,
and the repository contains a pusher client only. Therefore a successful
GitHub Actions run does not mean TradingView can connect to this project.

---

## Sentinel File

`data/cold_start.done` — created after every successful cold-start run.
Contents:
```
Last full extract: 2026-05-12
Next full extract: next Monday or --force-full
```
This file is committed by GitHub Actions so subsequent runs on the same
runner (or a fresh checkout) know whether a baseline already exists.

---

## Historical Price-Band Archive

The historical backfill stores dated NSE price-band snapshots separately from the
per-symbol TradingView seed files:

`data/history/price_bands_YYYY.csv.gz`

Each annual gzip file contains:

| Column | Meaning |
|---|---|
| `DATE` | Effective trading session for the band |
| `SOURCE_DATE` | Date of the NSE `sec_list_DDMMYYYY.csv` file used |
| `SYMBOL`, `SERIES` | NSE security identifier |
| `BAND_PCT`, `BAND_LABEL` | Band percentage and source label |
| `PREV_CLOSE`, `LAST_PRICE` | Prices from the exact-date NSE full securities bhavdata |
| `LOWER_BAND_EST`, `UPPER_BAND_EST` | Indicative rupee limits calculated from previous close and published band % |
| `BAND_PRICE_STATUS` | `ESTIMATED`, `OFFICIAL`, `PARTIAL_OFFICIAL_DATA`, `NO_BAND_OR_UNAVAILABLE`, or `UNAVAILABLE` |

NSE's dated `sec_list` is published after the close and is treated as the
band master for the next trading session. The backfill therefore records its
source date separately from the effective session date. Weekends are skipped;
weekdays without an exact-date bhavdata file (for example, exchange holidays)
are skipped rather than filled with stale prices.

Run a historical range with:

```bash
java -jar target/nse-feed-1.0.0.jar --backfill-from 2026-11-26 --backfill-to 2026-12-01
```

The backfill is idempotent: rows are upserted by `DATE|SYMBOL|SERIES` into
the annual archive. Missing previous-close matches remain blank and receive `UNAVAILABLE`; no stale prices are forward-filled. When the absolute official limits are absent, the archive separately calculates `LOWER_BAND_EST` and `UPPER_BAND_EST` and labels them `ESTIMATED`. The estimator gives complete official lower/upper values priority, refuses to overwrite partially supplied official data, and does not calculate for a zero/no-band percentage.

**Important data limitation:** NSE's `sec_list` archive provides the applicable
band percentage/label, not the exact exchange-published upper and lower circuit
prices. `PREV_CLOSE` plus `BAND_PCT` may be used for a separately labelled
estimate, but it must not be presented as the official circuit price. Exact
upper/lower limits require a verified NSE source containing those values.
Likewise, `HIGH_PRICE` and `LOW_PRICE` in bhavdata are traded session
extremes, not circuit limits.

**Separate historical change-event source:** NSE exposes a
[Historical Price Band Changes report](https://www.nseindia.com/reports/price-band-changes).
Its visible table columns are `Sr. No`, `Effective date`, `Symbol`,
`Security Name`, `From` and `To`, with a symbol filter, CSV download,
preset ranges (1D through 1Y) and a custom range. The `From`/`To` fields
describe the old and new band values; they are not rupee upper/lower circuit
prices. This is useful for recording band-change events, but it is not a
daily all-security snapshot. The daily `eq_band_changes_DDMMYYYY.csv`
report remains the source used by the current ETL for next-session band
updates. The historical report has not yet been integrated into the annual
archive; its underlying download/API contract and maximum historical
coverage still need validation.

**Do not confuse the `circuit_DDMMYYYY.csv` report with security price
limits.** NSE labels this report **Update Circuit breaker**; it is a separate
circuit-breaker configuration report and is not the complete security-wise
price-band master. The complete price-band list is `sec_list_DDMMYYYY.csv`.
NSE's daily price-band guidance describes fixed bands as a percentage of the
previous close; securities with derivatives do not have a fixed band and are
subject to a dynamic 10% band that may be flexed under exchange criteria.
Consequently, the archive must preserve the published band category and
previous close separately. Any calculated rupee upper/lower values must be
marked as derived until an exchange file containing those exact values is
validated. The current estimator rounds to two decimal places for display only;
it does not claim to reproduce symbol-specific NSE tick-size rounding. These
estimated fields are exposed by the historical UDF service; they are not yet
populated from the daily current-snapshot ETL. See NSE's [Daily review of Price Bands](https://www.nseindia.com/static/regulations/daily-price-bands-reports).

### Historical backfill validation

The feature-branch workflow checks four consecutive trading sessions spanning
a weekend, validates unique dated security keys, estimate/status consistency,
and EQ/BE price coverage, and runs the same backfill twice to verify byte-identical output. It also runs UDF endpoint tests for the field mapping. Manual EOD workflow runs on this feature branch refresh a rolling seven-day historical archive window after the normal ETL and commit the archive with the daily data, allowing the Render service to redeploy with the latest available NSE session. GitHub scheduled workflows run only from the repository's default branch (`main`); because this work has intentionally remained on the feature branch, unattended daily scheduling is not active yet. Enabling it requires either merging the workflow into `main` or configuring an external scheduler. These are smoke
tests for the selected dates, not proof that every historical year is available
from NSE archives.


## TradingView integration status

A UDF-compatible HTTP server implementation is included under `udf-server/`
and a Render service is configured in `render.yaml`. The service reads the
dated annual archive and exposes `NSEBAND:SYMBOL` daily metadata bars:
published band %, estimated upper/lower rupee limits, a numeric provenance
code, and last traded price. The current archive provides estimates only;
official absolute circuit prices are not sourced yet.

This UDF endpoint is intended for a custom TradingView Charting Library
application. It does **not** add a symbol to the standard TradingView website,
and ordinary Pine Script cannot call an arbitrary UDF URL using
`request.security()`. A standard TradingView/Pine deployment requires a
TradingView-supported symbol data source (for example, an approved Pine Seeds
feed). The UDF server does not consume `nse_udf_ohlc.csv`; instead, the EOD workflow
refreshes a rolling seven-day window in the historical archive and commits
that archive for Render to redeploy. On this feature branch, EOD refreshes can
be run manually; unattended GitHub scheduling is not active until the workflow
is on the default `main` branch or an external scheduler is configured. The
UDF service is therefore end-of-day, not intraday. Its public endpoint health
still needs independent verification.
