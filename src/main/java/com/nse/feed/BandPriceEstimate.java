package com.nse.feed;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Calculates indicative circuit prices when NSE absolute upper/lower prices
 * are not available in the source data. These values are estimates only:
 * exchange tick-size rounding and any symbol-specific rules are not inferred.
 */
public final class BandPriceEstimate {
    private BandPriceEstimate() {}

    public static Result calculate(String previousClose, double bandPct) {
        if (previousClose == null || previousClose.isBlank()
                || !Double.isFinite(bandPct) || bandPct <= 0.0) {
            return Result.unavailable();
        }
        try {
            BigDecimal close = new BigDecimal(previousClose.trim().replace(",", ""));
            if (close.signum() <= 0) return Result.unavailable();
            BigDecimal pct = BigDecimal.valueOf(bandPct)
                    .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP);
            BigDecimal lower = close.multiply(BigDecimal.ONE.subtract(pct))
                    .setScale(2, RoundingMode.HALF_UP);
            BigDecimal upper = close.multiply(BigDecimal.ONE.add(pct))
                    .setScale(2, RoundingMode.HALF_UP);
            return new Result(lower.toPlainString(), upper.toPlainString(), "ESTIMATED");
        } catch (NumberFormatException ex) {
            return Result.unavailable();
        }
    }

    public static final class Result {
        private final String lower;
        private final String upper;
        private final String status;

        private Result(String lower, String upper, String status) {
            this.lower = lower;
            this.upper = upper;
            this.status = status;
        }

        public String getLower() { return lower; }
        public String getUpper() { return upper; }
        public String getStatus() { return status; }

        private static Result unavailable() {
            return new Result("", "", "UNAVAILABLE");
        }
    }
}
