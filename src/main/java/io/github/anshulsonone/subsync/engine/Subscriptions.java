package io.github.anshulsonone.subsync.engine;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;

/** Shared rules about the single subscription record every "is this user paid?" check reads. */
public final class Subscriptions {

    public static final String ACTIVE = "active";
    public static final String CANCELLED = "cancelled";
    public static final String EXPIRED = "expired";

    private Subscriptions() {
    }

    /** "stripe", "apple" or "google". Old records without a source were Stripe. */
    public static String sourceOf(Map<String, Object> record) {
        Object s = record == null ? null : record.get("source");
        return s == null || s.toString().isBlank() ? "stripe" : s.toString();
    }

    /**
     * Paid = active, or cancelled but still inside the paid period. A cancelled subscription keeps access until
     * {@code subscriptionUntil}; only an expiry or that date passing ends it.
     */
    public static boolean isPaid(Map<String, Object> record, Clock clock) {
        if (record == null) return false;
        Object status = record.get("status");
        Object until = record.get("subscriptionUntil");
        Object type = record.get("subscriptionType");
        boolean paidStatus = ACTIVE.equals(status) || CANCELLED.equals(status);
        return paidStatus && !"Free".equalsIgnoreCase(String.valueOf(type)) && until != null
                && until.toString().compareTo(LocalDate.now(clock).toString()) >= 0;
    }

    public static boolean isPaidVia(Map<String, Object> record, String source, Clock clock) {
        return isPaid(record, clock) && source.equals(sourceOf(record));
    }

    public static String describe(String source) {
        return switch (source) {
            case "apple" -> "the App Store";
            case "google" -> "Google Play";
            default -> "the website (Stripe)";
        };
    }
}
