package com.nse.feed;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Indicative circuit prices; never confuse estimates with NSE-published limits. */
public final class BandPriceEstimate {
    private BandPriceEstimate() {}

    public static Result resolve(String officialLower, String officialUpper,
                                 String previousClose, double bandPct) {
        boolean hasLower = validPrice(officialLower);
        boolean hasUpper = validPrice(officialUpper);
        if (hasLower && hasUpper)
            return new Result(officialLower.trim(), officialUpper.trim(), "OFFICIAL");
        if (hasLower || hasUpper)
            return new Result("", "", "PARTIAL_OFFICIAL_DATA");
        if (!Double.isFinite(bandPct) || bandPct <= 0.0)
            return new Result("", "", "NO_BAND_OR_UNAVAILABLE");
        if (!validPrice(previousClose))
            return new Result("", "", "UNAVAILABLE");
        try {
            BigDecimal close = new BigDecimal(previousClose.trim().replace(",", ""));
            BigDecimal pct = BigDecimal.valueOf(bandPct)
                    .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
            // Display estimate only; NSE tick-size and symbol-specific rounding are not inferred.
            BigDecimal lower = close.multiply(BigDecimal.ONE.subtract(pct))
                    .setScale(2, RoundingMode.HALF_UP);
            BigDecimal upper = close.multiply(BigDecimal.ONE.add(pct))
                    .setScale(2, RoundingMode.HALF_UP);
            return new Result(lower.toPlainString(), upper.toPlainString(), "ESTIMATED");
        } catch (NumberFormatException ex) {
            return new Result("", "", "UNAVAILABLE");
        }
    }

    private static boolean validPrice(String value) {
        if (value == null || value.isBlank()) return false;
        try { return new BigDecimal(value.trim().replace(",", "")).signum() > 0; }
        catch (NumberFormatException ex) { return false; }
    }

    public static final class Result {
        private final String lower, upper, status;
        private Result(String lower, String upper, String status) {
            this.lower = lower; this.upper = upper; this.status = status;
        }
        public String getLower() { return lower; }
        public String getUpper() { return upper; }
        public String getStatus() { return status; }
    }
}
