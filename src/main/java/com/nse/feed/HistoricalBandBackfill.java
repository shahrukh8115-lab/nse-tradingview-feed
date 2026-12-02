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
            "DATE,SYMBOL,SERIES,BAND_PCT,BAND_LABEL,PREV_CLOSE,LAST_PRICE";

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

            for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
                if (NseClient.isWeekend(date)) continue;
                String csv = client.downloadSecListExact(date);
                if (csv == null) {
                    missing++;
                    continue;
                }
                List<PriceBandRecord> rows = parser.parseSecListCsv(csv);
                if (rows.isEmpty()) {
                    log.warn("[History] Empty/invalid sec_list for {}; not recording it.", date);
                    missing++;
                    continue;
                }
                // Bhavdata is an independent source for previous close and last traded price.
                // If it is missing or malformed, retain the band snapshot with blank price fields.
                Map<String, String[]> prices = Collections.emptyMap();
                try {
                    String bhavCsv = client.downloadSecBhavDataExact(date);
                    if (bhavCsv != null) prices = parseBhavData(bhavCsv);
                } catch (IOException e) {
                    log.warn("[History] Bhavdata unavailable for {}: {}", date, e.getMessage());
                }
                if (yearRows == null) yearRows = loadYear(year);
                for (PriceBandRecord row : rows) {
                    String key = date + "|" + row.getSymbol() + "|" + row.getSeries();
                    String[] price = prices.get(row.getSymbol() + "|" + row.getSeries());
                    yearRows.put(key, toCsv(date, row, price));
                }
                yearFound++;
                found++;
                log.info("[History] {}: {} symbols", date, rows.size());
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
                if (cells.length < 7) continue;
                rows.put(cells[0] + "|" + cells[1] + "|" + cells[2], line);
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

    private Map<String, String[]> parseBhavData(String csv) throws IOException {
        Map<String, String[]> prices = new HashMap<>();
        try (com.opencsv.CSVReader reader =
                     new com.opencsv.CSVReader(new java.io.StringReader(csv))) {
            String[] header = reader.readNext();
            if (header == null) return prices;
            int symbolIdx = findColumn(header, "SYMBOL");
            int seriesIdx = findColumn(header, "SERIES");
            int prevCloseIdx = findColumn(header, "PREV_CLOSE");
            int lastPriceIdx = findColumn(header, "LAST_PRICE");
            if (symbolIdx < 0 || prevCloseIdx < 0 || lastPriceIdx < 0) {
                throw new IOException("Bhavdata missing SYMBOL/PREV_CLOSE/LAST_PRICE columns: "
                        + String.join(",", header));
            }
            String[] row;
            while ((row = reader.readNext()) != null) {
                if (row.length <= Math.max(symbolIdx, Math.max(prevCloseIdx, lastPriceIdx))) continue;
                String symbol = row[symbolIdx].trim().toUpperCase();
                String series = seriesIdx >= 0 && seriesIdx < row.length
                        ? row[seriesIdx].trim().toUpperCase() : "EQ";
                if (symbol.isEmpty() || (!series.equals("EQ") && !series.equals("BE"))) continue;
                String prevClose = cleanPrice(row[prevCloseIdx]);
                String lastPrice = cleanPrice(row[lastPriceIdx]);
                prices.put(symbol + "|" + series, new String[]{prevClose, lastPrice});
            }
        } catch (com.opencsv.exceptions.CsvValidationException e) {
            throw new IOException("Bhavdata CSV parse error", e);
        }
        return prices;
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

    private String toCsv(LocalDate date, PriceBandRecord row, String[] price) {
        String prevClose = price == null ? "" : price[0];
        String lastPrice = price == null ? "" : price[1];
        return date + "," + safe(row.getSymbol()) + "," + safe(row.getSeries()) + ","
                + row.getBandPct() + "," + safe(row.getBandLabel()) + ","
                + prevClose + "," + lastPrice;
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
