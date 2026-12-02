package com.nse.feed;

import com.nse.feed.model.PriceBandRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Backfills dated NSE complete price-band snapshots.
 * Each annual gzip file contains exact dated sec_list snapshots. Missing
 * dates are skipped and never forward-filled.
 */
public class HistoricalBandBackfill {
    private static final Logger log = LoggerFactory.getLogger(HistoricalBandBackfill.class);
    private static final String HEADER =
            "DATE,SOURCE_DATE,SYMBOL,SERIES,BAND_PCT,BAND_LABEL,PREV_CLOSE,LAST_PRICE,LOWER_BAND_EST,UPPER_BAND_EST,BAND_PRICE_STATUS";

    private final NseClient client;
    private final Path historyDir;
    private final PriceBandDownloader parser;

    public HistoricalBandBackfill(NseClient client, String dataDir) {
        this.client = client;
        this.historyDir = Paths.get(dataDir, "history");
        this.parser = new PriceBandDownloader(client);
    }

    public void run(LocalDate from, LocalDate to) throws IOException {
        if (from == null || to == null || from.isAfter(to)) {
            throw new IllegalArgumentException("Backfill start date must be on or before end date.");
        }
        Files.createDirectories(historyDir);
        int found = 0;
        int missing = 0;

        log.info("[History] Backfill range {} to {} (calendar days; weekends skipped).", from, to);
        // Process one year at a time to keep memory bounded for multi-year backfills.
        for (int year = from.getYear(); year <= to.getYear(); year++) {
            LocalDate yearStart = LocalDate.of(year, 1, 1);
            LocalDate yearEnd = LocalDate.of(year, 12, 31);
            LocalDate start = from.isAfter(yearStart) ? from : yearStart;
            LocalDate end = to.isBefore(yearEnd) ? to : yearEnd;
            Map<String, String> yearRows = null;
            int yearFound = 0;

            for (LocalDate effectiveDate = start; !effectiveDate.isAfter(end);
                 effectiveDate = effectiveDate.plusDays(1)) {
                if (NseClient.isWeekend(effectiveDate)) continue;

                // Bands in the dated sec_list are published after the close and apply
                // from the next trading session. Find the immediately preceding file.
                LocalDate sourceDate = null;
                String secListCsv = null;
                for (int back = 1; back <= 7; back++) {
                    LocalDate candidate = effectiveDate.minusDays(back);
                    if (NseClient.isWeekend(candidate)) continue;
                    String candidateCsv = client.downloadSecListExact(candidate);
                    if (candidateCsv != null) {
                        List<PriceBandRecord> candidateRows = parser.parseSecListCsv(candidateCsv);
                        if (!candidateRows.isEmpty()) {
                            sourceDate = candidate;
                            secListCsv = candidateCsv;
                            break;
                        }
                        log.warn("[History] Ignoring empty/invalid sec_list archive for {}", candidate);
                    }
                }
                if (secListCsv == null) {
                    missing++;
                    log.info("[History] No preceding sec_list found for effective date {}", effectiveDate);
                    continue;
                }

                String bhavCsv;
                Map<String, String[]> prices;
                try {
                    bhavCsv = client.downloadSecBhavDataExact(effectiveDate);
                    if (bhavCsv == null) {
                        missing++;
                        log.info("[History] No bhavdata for effective date {}; likely holiday/unavailable", effectiveDate);
                        continue;
                    }
                    prices = parseBhavData(bhavCsv, effectiveDate);
                    if (prices.isEmpty()) {
                        missing++;
                        log.warn("[History] No matching EQ/BE price rows for {}; skipping date", effectiveDate);
                        continue;
                    }
                } catch (IOException e) {
                    missing++;
                    log.warn("[History] Bhavdata invalid/unavailable for {}; skipping date: {}",
                            effectiveDate, e.getMessage());
                    continue;
                }
                List<PriceBandRecord> rows = parser.parseSecListCsv(secListCsv);
                if (rows.isEmpty()) {
                    log.warn("[History] Empty/invalid sec_list from {} for {}; not recording it.",
                            sourceDate, effectiveDate);
                    missing++;
                    continue;
                }

                if (yearRows == null) yearRows = loadYear(year);
                int matchedPrices = 0;
                int eligiblePrices = 0;
                Map<String, Integer> seriesCounts = new TreeMap<>();
                for (PriceBandRecord row : rows) {
                    String series = row.getSeries() == null ? "" : row.getSeries().trim().toUpperCase();
                    seriesCounts.merge(series, 1, Integer::sum);
                    String key = effectiveDate + "|" + row.getSymbol() + "|" + row.getSeries();
                    String[] price = prices.get(row.getSymbol() + "|" + row.getSeries());
                    boolean eligible = series.equals("EQ") || series.equals("BE");
                    if (eligible) {
                        eligiblePrices++;
                        if (price != null && !price[0].isBlank() && !price[1].isBlank()) {
                            matchedPrices++;
                        }
                    }
                    yearRows.put(key, toCsv(effectiveDate, sourceDate, row, price));
                }
                yearFound++;
                found++;
                log.info("[History] Effective {} (sec_list {}): {} total rows, {} EQ/BE eligible, "
                                + "{} EQ/BE price matches ({} missing); series breakdown {}",
                        effectiveDate, sourceDate, rows.size(), eligiblePrices, matchedPrices,
                        eligiblePrices - matchedPrices, seriesCounts);
                pause();
            }

            if (yearRows != null) {
                writeYear(year, yearRows);
                log.info("[History] Year {} complete: {} archive dates found.", year, yearFound);
            }
        }
        log.info("[History] Complete. Dated files found: {}, missing/holiday dates: {}.", found, missing);
    }

    private Map<String, String> loadYear(int year) {
        Map<String, String> rows = new TreeMap<>();
        Path file = yearFile(year);
        if (!Files.exists(file)) return rows;
        try (BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(
                new GZIPInputStream(Files.newInputStream(file)), StandardCharsets.UTF_8))) {
            reader.readLine(); // header
            String line;
            while ((line = reader.readLine()) != null) {
                String[] cells = line.split(",", -1);
                if (cells.length < 8) continue;
                if (cells.length == 8) {
                    BandPriceEstimate.Result estimate = BandPriceEstimate.resolve("", "", cells[6], parsePct(cells[4]));
                    line = line + "," + estimate.getLower() + "," + estimate.getUpper() + "," + estimate.getStatus();
                }
                rows.put(cells[0] + "|" + cells[2] + "|" + cells[3], line);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read existing historical file " + file, e);
        }
        return rows;
    }

    private void writeYear(int year, Map<String, String> rows) throws IOException {
        Path output = yearFile(year);
        Path temp = historyDir.resolve("price_bands_" + year + ".csv.gz.tmp");
        try (BufferedWriter writer = new BufferedWriter(new java.io.OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(temp,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)),
                StandardCharsets.UTF_8))) {
            writer.write(HEADER);
            writer.newLine();
            for (String row : rows.values()) {
                writer.write(row);
                writer.newLine();
            }
        }
        Files.move(temp, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        log.info("[History] Wrote {} rows → {}", rows.size(), output);
    }

    private Path yearFile(int year) {
        return historyDir.resolve("price_bands_" + year + ".csv.gz");
    }

    private Map<String, String[]> parseBhavData(String csv, LocalDate expectedDate) throws IOException {
        Map<String, String[]> prices = new HashMap<>();
        try (com.opencsv.CSVReader reader =
                     new com.opencsv.CSVReader(new java.io.StringReader(csv))) {
            String[] header = reader.readNext();
            if (header == null) return prices;
            int symbolIdx = findColumn(header, "SYMBOL");
            int seriesIdx = findColumn(header, "SERIES");
            int prevCloseIdx = findColumn(header, "PREV_CLOSE");
            int lastPriceIdx = findColumn(header, "LAST_PRICE");
            int dateIdx = findColumn(header, "DATE1");
            if (symbolIdx < 0 || prevCloseIdx < 0 || lastPriceIdx < 0 || dateIdx < 0) {
                throw new IOException("Bhavdata missing DATE1/SYMBOL/PREV_CLOSE/LAST_PRICE columns: "
                        + String.join(",", header));
            }
            String[] row;
            boolean dateVerified = false;
            while ((row = reader.readNext()) != null) {
                if (row.length <= Math.max(dateIdx, Math.max(symbolIdx, Math.max(prevCloseIdx, lastPriceIdx)))) continue;
                if (!matchesDate(row[dateIdx], expectedDate)) continue;
                dateVerified = true;
                String symbol = row[symbolIdx].trim().toUpperCase();
                String series = seriesIdx >= 0 && seriesIdx < row.length
                        ? row[seriesIdx].trim().toUpperCase() : "EQ";
                if (symbol.isEmpty() || (!series.equals("EQ") && !series.equals("BE"))) continue;
                String prevClose = cleanPrice(row[prevCloseIdx]);
                String lastPrice = cleanPrice(row[lastPriceIdx]);
                prices.put(symbol + "|" + series, new String[]{prevClose, lastPrice});
            }
            if (!dateVerified) {
                throw new IOException("Bhavdata DATE1 did not match requested session " + expectedDate);
            }
        } catch (com.opencsv.exceptions.CsvValidationException e) {
            throw new IOException("Bhavdata CSV parse error", e);
        }
        return prices;
    }

    private boolean matchesDate(String raw, LocalDate expected) {
        if (raw == null) return false;
        try {
            return LocalDate.parse(raw.trim(),
                    java.time.format.DateTimeFormatter.ofPattern("dd-MMM-yyyy",
                            java.util.Locale.ENGLISH)).equals(expected);
        } catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    private int findColumn(String[] header, String name) {
        for (int i = 0; i < header.length; i++) {
            if (header[i].trim().equalsIgnoreCase(name)) return i;
        }
        return -1;
    }

    private String cleanPrice(String raw) {
        if (raw == null || raw.isBlank() || raw.trim().equals("-")) return "";
        String value = raw.trim().replace(",", "");
        try {
            double parsed = Double.parseDouble(value);
            return Double.isFinite(parsed) && parsed >= 0 ? value : "";
        } catch (NumberFormatException e) {
            return "";
        }
    }

    private String toCsv(LocalDate effectiveDate, LocalDate sourceDate,
                          PriceBandRecord row, String[] price) {
        String prevClose = price == null ? "" : price[0];
        String lastPrice = price == null ? "" : price[1];
        BandPriceEstimate.Result estimate = BandPriceEstimate.resolve("", "", prevClose, row.getBandPct());
        return effectiveDate + "," + sourceDate + "," + safe(row.getSymbol()) + ","
                + safe(row.getSeries()) + "," + row.getBandPct() + ","
                + safe(row.getBandLabel()) + "," + prevClose + "," + lastPrice + ","
                + estimate.getLower() + "," + estimate.getUpper() + "," + estimate.getStatus();
    }

    private double parsePct(String raw) {
        if (raw == null || raw.isBlank()) return 0.0;
        try { return Double.parseDouble(raw.trim()); }
        catch (NumberFormatException ex) { return 0.0; }
    }

    private String safe(String value) {
        return value == null ? "" : value.replace(",", " ").replace("\n", " ").replace("\r", " ").trim();
    }

    private void pause() {
        try { Thread.sleep(150L); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Historical backfill interrupted.", e);
        }
    }
}
