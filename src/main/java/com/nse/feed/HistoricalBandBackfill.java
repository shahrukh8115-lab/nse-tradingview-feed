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
    private static final String HEADER = "DATE,SYMBOL,SERIES,BAND_PCT,BAND_LABEL";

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
                if (yearRows == null) yearRows = loadYear(year);
                for (PriceBandRecord row : rows) {
                    String key = date + "|" + row.getSymbol() + "|" + row.getSeries();
                    yearRows.put(key, toCsv(date, row));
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
                if (cells.length < 5) continue;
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

    private String toCsv(LocalDate date, PriceBandRecord row) {
        return date + "," + safe(row.getSymbol()) + "," + safe(row.getSeries()) + ","
                + row.getBandPct() + "," + safe(row.getBandLabel());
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
