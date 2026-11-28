package io.github.anshulsonone.subsync.engine;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.anshulsonone.subsync.store.EntitlementStore;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Turns RevenueCat webhook events (App Store and Google Play purchases) into the user's single subscription record,
 * so an in-app purchase counts exactly like a web one.
 * <ul>
 *   <li><b>Idempotent</b> on the event id: duplicate deliveries are skipped, and a failed apply releases the claim
 *       so RevenueCat's retry is processed.</li>
 *   <li><b>Order-safe</b>: an event older than the last one applied from the same store is ignored.</li>
 *   <li><b>Never overwrites a live Stripe subscription</b>: a store purchase on top of one means the person paid
 *       twice, so it's flagged for an admin to refund instead. A store expiry can't end a Stripe subscription.</li>
 * </ul>
 */
public class RevenueCatEventHandler {

    private static final Set<String> GRANTING = Set.of("INITIAL_PURCHASE", "RENEWAL", "UNCANCELLATION",
            "REFUND_REVERSED", "SUBSCRIPTION_EXTENDED", "TEMPORARY_ENTITLEMENT_GRANT");
    private static final Set<String> ENDING_SOON = Set.of("CANCELLATION", "SUBSCRIPTION_PAUSED");

    private final EntitlementStore store;
    private final boolean acceptSandbox;
    private final Clock clock;

    public RevenueCatEventHandler(EntitlementStore store, boolean acceptSandbox, Clock clock) {
        this.store = store;
        this.acceptSandbox = acceptSandbox;
        this.clock = clock;
    }

    /** "Monthly" or "Yearly" for one of our store product ids, or null for anything else. */
    static String planOf(String productId) {
        if (productId == null) return null;
        String id = productId.toLowerCase();
        if (id.contains("year") || id.contains("annual")) return "Yearly";
        return id.contains("month") ? "Monthly" : null;
    }

    static String sourceOf(String store) {
        if ("APP_STORE".equals(store) || "MAC_APP_STORE".equals(store) || "TEST_STORE".equals(store)) return "apple";
        return "PLAY_STORE".equals(store) ? "google" : null;
    }

    public Result handle(JsonNode event) {
        String type = text(event, "type");
        String eventId = text(event, "id");
        if (type == null || eventId == null) return Result.ignored("Event without a type or id");
        String userId = text(event, "app_user_id");
        String environment = "SANDBOX".equalsIgnoreCase(text(event, "environment")) ? "sandbox" : "production";

        Map<String, Object> claim = new HashMap<>();
        claim.put("provider", "revenuecat");
        claim.put("type", type);
        claim.put("userId", userId);
        if (!store.claimEvent("rc:" + eventId, claim)) return Result.repeated();
        try {
            return apply(event, type, userId, environment);
        } catch (RuntimeException e) {
            store.releaseEvent("rc:" + eventId); // RevenueCat retries; let the retry run
            throw e;
        }
    }

    private Result apply(JsonNode event, String type, String userId, String environment) {
        if ("TEST".equals(type)) return Result.ignored("Dashboard test event");
        if (userId == null || userId.startsWith("$RCAnonymousID")) return Result.ignored("Anonymous app user");
        if ("TRANSFER".equals(type)) {
            store.writeFlag("revenuecat_transfer", Map.of("userId", userId));
            return Result.flagged("A subscription moved between accounts: an admin should check it");
        }
        if ("sandbox".equals(environment) && !acceptSandbox) return Result.ignored("Sandbox event in production mode");
        if (!store.userExists(userId)) return Result.ignored("Unknown user " + userId);

        String source = sourceOf(text(event, "store"));
        String productId = "PRODUCT_CHANGE".equals(type) && text(event, "new_product_id") != null
                ? text(event, "new_product_id") : text(event, "product_id");
        String plan = planOf(productId);
        Long eventMs = millis(event, "event_timestamp_ms");
        Long expiresMs = millis(event, "expiration_at_ms");

        String status;
        if (GRANTING.contains(type)) status = Subscriptions.ACTIVE;
        else if (ENDING_SOON.contains(type)) status = Subscriptions.CANCELLED;
        else if ("EXPIRATION".equals(type)) status = Subscriptions.EXPIRED;
        else if ("PRODUCT_CHANGE".equals(type)) status = null; // plan only; dates come with the next renewal
        else if ("BILLING_ISSUE".equals(type)) return Result.ignored("Billing issue: access continues until expiry");
        else return Result.ignored(type + " is not an event we act on");
        if (source == null || plan == null) return Result.ignored("Unknown store or product");

        Map<String, Object> existing = store.readSubscription(userId);

        if ("INITIAL_PURCHASE".equals(type) && Subscriptions.isPaidVia(existing, "stripe", clock)) {
            Map<String, Object> flag = new HashMap<>();
            flag.put("userId", userId);
            flag.put("storeSource", source);
            flag.put("storeProductId", productId);
            flag.put("stripeSubscriptionId", existing.get("subscriptionId"));
            flag.put("stripeUntil", existing.get("subscriptionUntil"));
            store.writeFlag("paid_twice", flag);
            return Result.flagged("Bought through " + Subscriptions.describe(source)
                    + " while a Stripe subscription is live: paid twice, refund one");
        }
        if (existing != null && source.equals(existing.get("source")) && eventMs != null
                && existing.get("lastEventTimestampMs") instanceof Number last && eventMs < last.longValue()) {
            return Result.ignored("Older than the last applied event (arrived out of order)");
        }
        if (existing != null && !source.equals(Subscriptions.sourceOf(existing)) && "EXPIRATION".equals(type)
                && Subscriptions.isPaidVia(existing, "stripe", clock)) {
            return Result.ignored("A store subscription ending must not end a live Stripe one");
        }

        Map<String, Object> fields = new HashMap<>();
        fields.put("userId", userId);
        fields.put("source", source);
        fields.put("storeProductId", productId);
        fields.put("environment", environment);
        fields.put("subscriptionType", plan);
        String original = text(event, "original_transaction_id");
        if (original != null) fields.put("subscriptionId", original);
        if (status != null) fields.put("status", status);
        if (expiresMs != null && status != null) {
            fields.put("subscriptionUntil", Instant.ofEpochMilli(expiresMs).atZone(ZoneOffset.UTC).toLocalDate().toString());
        }
        if (eventMs != null) fields.put("lastEventTimestampMs", eventMs);
        store.writeSubscription(userId, fields);
        return Result.applied(type + " → " + (status == null ? "plan " + plan : status) + " via "
                + Subscriptions.describe(source));
    }

    private static String text(JsonNode e, String field) {
        JsonNode n = e.get(field);
        return n == null || n.isNull() || n.asText().isBlank() ? null : n.asText();
    }

    private static Long millis(JsonNode e, String field) {
        JsonNode n = e.get(field);
        return n == null || !n.canConvertToLong() ? null : n.asLong();
    }
}
