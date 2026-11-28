package io.github.anshulsonone.subsync.sim;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Builds realistic Stripe and RevenueCat webhook payloads (field names as the providers send them). */
public final class EventFactory {

    private static final ObjectMapper JSON = new ObjectMapper();

    private EventFactory() {
    }

    /**
     * @param store       APP_STORE or PLAY_STORE
     * @param product     store product id, e.g. inforead_monthly
     * @param at          when the event happened (drives ordering)
     * @param validFor    how long access lasts from {@code at} (expiration_at_ms)
     */
    public static String revenueCat(String id, String type, String userId, String store, String product,
                                    Instant at, Duration validFor, String environment) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", id == null ? UUID.randomUUID().toString().toUpperCase() : id);
        e.put("type", type);
        e.put("app_user_id", userId);
        e.put("store", store);
        e.put("environment", environment == null ? "PRODUCTION" : environment);
        e.put("product_id", product);
        e.put("original_transaction_id", ("PLAY_STORE".equals(store) ? "GPA." : "2000000") + Math.abs(userId.hashCode()));
        e.put("event_timestamp_ms", at.toEpochMilli());
        if (validFor != null) e.put("expiration_at_ms", at.plus(validFor).toEpochMilli());
        return write(Map.of("api_version", "1.0", "event", e));
    }

    public static String stripe(String id, String type, String userId, String subscriptionId, String status,
                                boolean cancelAtPeriodEnd, String interval, Instant at, Duration validFor) {
        Map<String, Object> sub = new LinkedHashMap<>();
        sub.put("id", subscriptionId);
        sub.put("object", "subscription");
        sub.put("status", status);
        sub.put("cancel_at_period_end", cancelAtPeriodEnd);
        sub.put("current_period_end", at.plus(validFor).getEpochSecond());
        sub.put("metadata", Map.of("user_id", userId));
        sub.put("items", Map.of("object", "list", "data",
                List.of(Map.of("price", Map.of("recurring", Map.of("interval", interval))))));
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", id == null ? "evt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24) : id);
        e.put("object", "event");
        e.put("type", type);
        e.put("created", at.getEpochSecond());
        e.put("data", Map.of("object", sub));
        return write(e);
    }

    static String write(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
