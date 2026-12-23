package com.cbpoc.payment.domain;

/** Assumed limits of 03 in VND. T0 may not pay at all. */
public record TierLimits(long perTransaction, long perDay, long perMonth) {

    public static TierLimits of(String kycTier) {
        return switch (kycTier) {
            case "T1" -> new TierLimits(5_000_000L, 20_000_000L, 100_000_000L);
            case "T2" -> new TierLimits(100_000_000L, 500_000_000L, 2_000_000_000L);
            case "T3" -> new TierLimits(500_000_000L, 2_000_000_000L, 10_000_000_000L);
            default -> new TierLimits(0, 0, 0);
        };
    }
}
