package com.nse.feed;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.cookie.BasicCookieStore;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * Handles all HTTP communication with NSE India.
 *
 * ── URL Strategy (verified 2026-05-17) ───────────────────────────────────────
 *
 * FULL price band master (all EQ symbols):
 *   https://nsearchives.nseindia.com/content/equities/sec_list_{ddmmyyyy}.csv
 *   - Published on the CURRENT trading day
 *   - No session/cookie needed — direct public URL
 *   - ~2800 rows: SYMBOL, NAME_OF_COMPANY, SERIES, FACE_VALUE, PRICE_BAND ...
 *
 * DELTA band changes (changed symbols only):
 *   https://nsearchives.nseindia.com/content/equities/eq_band_changes_{ddmmyyyy}.csv
 *   - IMPORTANT: filename carries NEXT trading day's date
 *     e.g. changes effective Monday are in eq_band_changes_19052026.csv
 *          published after Friday market close (16-May-2026 run)
 *   - No session/cookie needed
 *   - ~5-50 rows: SYMBOL, SERIES, PRICE_BAND_NEW, PRICE_BAND_OLD, EFFECTIVE_DATE, REMARKS
 *
 * ASM surveillance list (VERIFIED 2026-05-17):
 *   https://www.nseindia.com/api/reportASM
 *   - Returns SINGLE combined JSON:
 *     {
 *       "longterm":  { "data": [{symbol, asmSurvIndicator, asmTime, survCode, companyName, isin, ...}] },
 *       "shortterm": { "data": [{...}] }
 *     }
 *   - survCode format: "LTASM - I (13)"  where (13) = NSE list revision number
 *   - asmSurvIndicator: "Stage I" | "Stage II" | "Stage III" | "Stage IV"
 *   - Requires session warm-up (homepage GET → cookie capture → API call)
 *   - Fallback: derive from REMARKS column in eq_band_changes (contains "ASM Stage N")
 *
 * ── What NOT to use ──────────────────────────────────────────────────────────
 *   /api/liveSurveillance?value=long_term_asm   ← RETIRED, returns 404
 *   /api/liveSurveillance?value=short_term_asm  ← RETIRED, returns 404
 *   /api/asm-securities?asmType=shortterm       ← Old endpoint, may 404
 *   /api/reports?archives=...                   ← requires live browser session
 */
public class NseClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(NseClient.class);

    // ── Base URLs ─────────────────────────────────────────────────────────────
    /** Public archive — no session needed. Direct file downloads. */
    public static final String ARCHIVE_BASE =
            "https://nsearchives.nseindia.com/content/equities/";

    /** Session-gated API base — requires cookie warm-up first. */
    public static final String NSE_BASE = "https://www.nseindia.com";

    /**
     * Combined ASM report endpoint (verified 2026-05-17).
     * Returns: { "longterm": {"data": [...]}, "shortterm": {"data": [...]} }
     * Replaces the old /api/asm-securities?asmType=shortterm|longterm split.
     */
    public static final String ASM_REPORT = NSE_BASE + "/api/reportASM";

    /**
     * Date format for nsearchives filenames: ddmmyyyy (no separators).
     * Example: 16 May 2026 → "16052026"
     */
    public static final DateTimeFormatter FILE_DATE_FMT =
            DateTimeFormatter.ofPattern("ddMMuuuu");

    /** Friendly display format for log messages. */
    public static final DateTimeFormatter DISPLAY_DATE_FMT =
            DateTimeFormatter.ofPattern("dd-MMM-yyyy");

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
          + "AppleWebKit/537.36 (KHTML, like Gecko) "
          + "Chrome/124.0.0.0 Safari/537.36";

    // ── HTTP client (Apache HC5, cookie-aware) ────────────────────────────────
    private final BasicCookieStore cookieStore;
    private final CloseableHttpClient http;

    /** Tracks whether warmUpSession() has been called this JVM run. */
    private boolean sessionWarmed = false;

    public NseClient() {
        cookieStore = new BasicCookieStore();
        http = HttpClients.custom()
                .setDefaultCookieStore(cookieStore)
                .build();
    }

    // ── Session warm-up (for session-gated API calls only) ────────────────────

    /**
     * Warms up the NSE session by fetching the homepage and a secondary page.
     * This seeds the nsit + nseappid cookies required by /api/* endpoints.
     * NOT needed for nsearchives.nseindia.com downloads.
     */
    public void warmUpSession() throws IOException {
        if (sessionWarmed) {
            log.debug("[NSE] Session already warmed — skipping.");
            return;
        }
        log.info("[NSE] Warm-up 1/2 — homepage...");
        doGet(NSE_BASE);
        sleep(1500);

        log.info("[NSE] Warm-up 2/2 — ASM reports page...");
        doGet(NSE_BASE + "/reports/asm");
        sleep(1500);

        log.info("[NSE] Session ready. Cookies captured: {}", cookieStore.getCookies().size());
        sessionWarmed = true;
    }

    // ── Public download methods ───────────────────────────────────────────────

    /**
     * Downloads sec_list_{ddmmyyyy}.csv — full price band master for all EQ symbols.
     * Tries up to 7 calendar days backwards from forDate (handles bank holidays).
     *
     * @return CSV text, or null if no file found in 7-day window
     */
    public String downloadSecList(LocalDate forDate) throws IOException {
        for (int i = 0; i <= 7; i++) {
            LocalDate candidate = forDate.minusDays(i);
            if (isWeekend(candidate)) continue;
            String url = ARCHIVE_BASE + "sec_list_" + candidate.format(FILE_DATE_FMT) + ".csv";
            log.info("[NSE] Trying sec_list: {}", url);
            String body = getArchiveText(url);
            if (body != null) {
                log.info("[NSE] sec_list found for trading day: {}",
                        candidate.format(DISPLAY_DATE_FMT));
                return body;
            }
        }
        log.warn("[NSE] sec_list not found in last 7 days (forDate={}).", forDate);
        return null;
    }

    /**
     * Downloads the exact dated sec_list file without falling back to an earlier
     * trading day. Historical backfills must never silently substitute another date.
     *
     * @return CSV text for exactly forDate, or null when NSE has no file for it
     */
    public String downloadSecListExact(LocalDate forDate) throws IOException {
        if (isWeekend(forDate)) return null;
        String url = ARCHIVE_BASE + "sec_list_" + forDate.format(FILE_DATE_FMT) + ".csv";
        log.info("[NSE] Trying exact historical sec_list: {}", url);
        return getArchiveText(url);
    }

    /**
     * Downloads the exact-date full securities bhavdata CSV. It contains
     * PREV_CLOSE and LAST_PRICE for the requested trading session.
     */
    public String downloadSecBhavDataExact(LocalDate forDate) throws IOException {
        if (isWeekend(forDate)) return null;
        String fileDate = forDate.format(FILE_DATE_FMT);
        String url = "https://nsearchives.nseindia.com/products/content/sec_bhavdata_full_"
                + fileDate + ".csv";
        log.info("[NSE] Trying exact securities bhavdata: {}", url);
        return getArchiveText(url);
    }

    /**
     * Downloads eq_band_changes_{ddmmyyyy}.csv — delta band changes.
     * NSE names this file with the NEXT trading day's date.
     * Tries: nextTradingDay(runDate) → runDate → prevTradingDay(runDate).
     *
     * @return CSV text, or null if no delta file published yet for this cycle
     */
    public String downloadBandChanges(LocalDate runDate) throws IOException {
        LocalDate[] candidates = {
            nextTradingDay(runDate),
            runDate,
            prevTradingDay(runDate)
        };
        for (LocalDate candidate : candidates) {
            String url = ARCHIVE_BASE + "eq_band_changes_"
                    + candidate.format(FILE_DATE_FMT) + ".csv";
            log.info("[NSE] Trying eq_band_changes: {}", url);
            String body = getArchiveText(url);
            if (body != null) {
                log.info("[NSE] eq_band_changes found (file date-label: {}).",
                        candidate.format(DISPLAY_DATE_FMT));
                return body;
            }
        }
        log.info("[NSE] eq_band_changes not available for runDate={}.", runDate);
        return null;
    }

    /**
     * Downloads ASM surveillance list from the single combined /api/reportASM endpoint.
     * Calls warmUpSession() automatically if not already done.
     *
     * <p>The endpoint returns:
     * <pre>
     * {
     *   "longterm":  { "data": [{symbol, asmSurvIndicator, asmTime, survCode, companyName, isin, ...}] },
     *   "shortterm": { "data": [{...}] }
     * }
     * </pre>
     *
     * @return Raw JSON string from /api/reportASM, or null on failure
     */
    public String downloadAsmJson() throws IOException {
        warmUpSession();
        sleep(500);

        String json = getWithSession(ASM_REPORT, "reports/asm");
        if (json == null) {
            log.warn("[NSE] /api/reportASM returned null — session may have expired.");
        } else {
            log.info("[NSE] /api/reportASM response size: {} bytes", json.length());
        }
        return json;
    }

    // ── Core HTTP helpers ─────────────────────────────────────────────────────

    /**
     * GET from nsearchives (no session needed).
     * Returns response body as UTF-8 String, or null on 404/403.
     * Throws IOException on other non-200 statuses.
     */
    public String getArchiveText(String url) throws IOException {
        try (CloseableHttpResponse resp = http.execute(buildGet(url, null))) {
            int status = resp.getCode();
            if (status == 200) {
                try {
                    String body = EntityUtils.toString(resp.getEntity(), StandardCharsets.UTF_8);
                    if (body == null || body.isBlank() || body.stripLeading().startsWith("<")) {
                        log.debug("[NSE] 200 but empty/HTML body for: {}", url);
                        return null;
                    }
                    return body;
                } catch (ParseException e) {
                    throw new IOException("Failed to parse HTTP body from: " + url, e);
                }
            }
            if (status == 404 || status == 403) {
                log.debug("[NSE] HTTP {} (not available): {}", status, url);
                EntityUtils.consume(resp.getEntity());
                return null;
            }
            EntityUtils.consume(resp.getEntity());
            throw new IOException("NSE archive HTTP " + status + " for: " + url);
        }
    }

    /**
     * GET with session cookies (for nseindia.com /api/* endpoints).
     * Returns response body, or null on 404/403/401.
     */
    public String getWithSession(String url, String refererPath) throws IOException {
        HttpGet req = buildGet(url, refererPath);
        req.setHeader("Accept", "application/json, text/plain, */*");
        req.setHeader("X-Requested-With", "XMLHttpRequest");
        try (CloseableHttpResponse resp = http.execute(req)) {
            int status = resp.getCode();
            log.info("[NSE] {} → HTTP {}", url, status);
            if (status == 200) {
                try {
                    return EntityUtils.toString(resp.getEntity(), StandardCharsets.UTF_8);
                } catch (ParseException e) {
                    throw new IOException("Failed to parse HTTP body from: " + url, e);
                }
            }
            EntityUtils.consume(resp.getEntity());
            log.warn("[NSE] Session API HTTP {} for: {}", status, url);
            return null;
        }
    }

    // ── Date utilities ────────────────────────────────────────────────────────

    public static boolean isWeekend(LocalDate d) {
        return d.getDayOfWeek() == DayOfWeek.SATURDAY
            || d.getDayOfWeek() == DayOfWeek.SUNDAY;
    }

    /** Next calendar day that is not Saturday or Sunday. */
    public static LocalDate nextTradingDay(LocalDate d) {
        LocalDate next = d.plusDays(1);
        while (isWeekend(next)) next = next.plusDays(1);
        return next;
    }

    /** Previous calendar day that is not Saturday or Sunday. */
    public static LocalDate prevTradingDay(LocalDate d) {
        LocalDate prev = d.minusDays(1);
        while (isWeekend(prev)) prev = prev.minusDays(1);
        return prev;
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    private void doGet(String url) throws IOException {
        try (CloseableHttpResponse resp = http.execute(buildGet(url, null))) {
            EntityUtils.consume(resp.getEntity());
        }
    }

    private HttpGet buildGet(String url, String refererPath) {
        HttpGet req = new HttpGet(url);
        req.setHeader("User-Agent", UA);
        req.setHeader("Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8");
        req.setHeader("Accept-Language", "en-US,en;q=0.9");
        req.setHeader("Referer",
                refererPath != null ? NSE_BASE + "/" + refererPath : NSE_BASE + "/");
        req.setHeader("Connection", "keep-alive");
        return req;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @Override
    public void close() throws IOException {
        http.close();
    }
}
