package com.nse.feed;

import com.nse.feed.model.MergedRecord;
import com.opencsv.CSVReader;
import com.opencsv.exceptions.CsvValidationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Atomically writes the consolidated NSE seed, merging deltas by symbol/series. */
public class SeedWriter {
    private static final Logger log = LoggerFactory.getLogger(SeedWriter.class);
    private static final String FEED_FILE = "nse_metadata.csv";
    private static final String FEED_FILE_TMP = "nse_metadata.csv.tmp";
    private static final String HEADER =
            "DATE,SYMBOL,SERIES,LAST_PRICE,LOWER_BAND,UPPER_BAND,BAND_PCT,BAND_LABEL,ASM_CODE,ASM_TYPE,ASM_STAGE,ASM_LABEL";
    private final Path dataDir;

    public SeedWriter(String dataDir) { this.dataDir = Paths.get(dataDir); }

    /**
     * Full snapshots replace the file. Delta writes upsert into the existing
     * snapshot. A BAND_PCT of -1 / KEEP_EXISTING means ASM-only update:
     * retain all existing circuit fields while refreshing surveillance fields.
     */
    public void write(List<MergedRecord> records) throws IOException {
        writeInternal(records, true);
    }

    /** Replace the entire master from a complete NSE snapshot. */
    public void writeFull(List<MergedRecord> records) throws IOException {
        writeInternal(records, false);
    }

    private void writeInternal(List<MergedRecord> records, boolean mergeExisting) throws IOException {
        Files.createDirectories(dataDir);
        Path output = dataDir.resolve(FEED_FILE);
        Map<String, String[]> rows = new TreeMap<>();

        if (mergeExisting && Files.exists(output)) {
            try (CSVReader reader = new CSVReader(Files.newBufferedReader(output, StandardCharsets.UTF_8))) {
                String[] header = reader.readNext();
                String[] row;
                while ((row = reader.readNext()) != null) {
                    if (row.length < 12) continue;
                    rows.put(key(row[1], row[2]), row);
                }
            } catch (CsvValidationException e) {
                throw new IOException("Cannot parse existing " + output, e);
            }
        }

        for (MergedRecord record : records) {
            String[] incoming = parseRow(toRow(record));
            String key = key(incoming[1], incoming[2]);
            String[] previous = rows.get(key);
            if (previous != null) {
                // A delta file has no absolute circuit prices; never replace
                // populated values with zeros simply because the delta omits them.
                if (number(incoming[3]) == 0 && number(previous[3]) != 0) incoming[3] = previous[3];
                if (number(incoming[4]) == 0 && number(previous[4]) != 0) incoming[4] = previous[4];
                if (number(incoming[5]) == 0 && number(previous[5]) != 0) incoming[5] = previous[5];
                if (incoming[7].equals("KEEP_EXISTING")) {
                    incoming[6] = previous[6];
                    incoming[7] = previous[7];
                }
            } else if (incoming[7].equals("KEEP_EXISTING")) {
                incoming[6] = "0";
                incoming[7] = "No Band";
            }
            rows.put(key, incoming);
        }

        Path tmp = dataDir.resolve(FEED_FILE_TMP);
        try (BufferedWriter writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            writer.write(HEADER);
            writer.newLine();
            for (String[] row : rows.values()) {
                writer.write(csvRow(row));
                writer.newLine();
            }
        }
        Files.move(tmp, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        log.info("[SeedWriter] {} records upserted; {} total symbols → {}",
                records.size(), rows.size(), output.toAbsolutePath());
    }

    private String[] parseRow(String row) throws IOException {
        try (CSVReader reader = new CSVReader(new StringReader(row))) {
            String[] parsed = reader.readNext();
            if (parsed == null || parsed.length != 12) throw new IOException("Invalid generated seed row");
            return parsed;
        } catch (CsvValidationException e) {
            throw new IOException("Invalid generated seed row", e);
        }
    }

    private String key(String symbol, String series) { return symbol + "|" + series; }
    private double number(String value) {
        try { return Double.parseDouble(value); } catch (Exception e) { return 0; }
    }

    private String toRow(MergedRecord r) {
        return String.join(",",
                r.date().toString(), esc(r.symbol()), esc(r.series()),
                fmt(r.lastPrice()), fmt(r.lowerBand()), fmt(r.upperBand()),
                fmt(r.bandPct()), esc(r.bandLabel()), String.valueOf(r.asmCode().code),
                esc(r.asmType()), esc(r.asmStage()), esc(r.asmLabel()));
    }
    private String csvRow(String[] row) {
        StringJoiner joiner = new StringJoiner(",");
        for (String value : row) joiner.add(esc(value));
        return joiner.toString();
    }
    private String fmt(double v) {
        return (v == Math.floor(v) && !Double.isInfinite(v))
                ? String.valueOf((long) v) : String.format(Locale.ROOT, "%.2f", v);
    }
    private String esc(String s) {
        if (s == null) return "";
        if (s.contains(",") || s.contains("\""))
            return "\"" + s.replace("\"", "\"\"") + "\"";
        return s;
    }
}
