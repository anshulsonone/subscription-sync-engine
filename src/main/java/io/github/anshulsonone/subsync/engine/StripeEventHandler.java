package io.github.anshulsonone.subsync.engine;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.anshulsonone.subsync.store.EntitlementStore;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

/**
 * Applies Stripe subscription webhooks to the same record the store purchases use, with the same guarantees as
 * {@link RevenueCatEventHandler}: idempotent on the event id, order-safe on {@code created}, and never silently
 * overwriting a live App Store / Google Play subscription (that's flagged as a double payment).
 * <p>
 * Handles {@code customer.subscription.created | updated | deleted}. The user id travels in the subscription's
 * {@code metadata.user_id}, set when checkout starts.
 */
public class StripeEventHandler {

    private final EntitlementStore store;
    private final Clock clock;

    public StripeEventHandler(EntitlementStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public Result handle(JsonNode event) {
        String eventId = event.path("id").asText(null);
        String type = event.path("type").asText(null);
        if (eventId == null || type == null) return Result.ignored("Event without a type or id");
        if (!store.claimEvent("stripe:" + eventId, Map.of("provider", "stripe", "type", type))) return Result.repeated();
        try {
            return apply(event, type);
        } catch (RuntimeException e) {
            store.releaseEvent("stripe:" + eventId); // Stripe retries with backoff; let the retry run
            throw e;
        }
    }

    private Result apply(JsonNode event, String type) {
        if (!type.startsWith("customer.subscription.")) return Result.ignored(type + " is not an event we act on");
        JsonNode sub = event.path("data").path("object");
        String userId = sub.path("metadata").path("user_id").asText(null);
        if (userId == null) return Result.ignored("Subscription without metadata.user_id");
        if (!store.userExists(userId)) return Result.ignored("Unknown user " + userId);

        long eventMs = event.path("created").asLong() * 1000;
        String interval = sub.path("items").path("data").path(0).path("price").path("recurring").path("interval").asText("");
        String plan = "year".equals(interval) ? "Yearly" : "month".equals(interval) ? "Monthly" : null;
        if (plan == null) return Result.ignored("Unknown price interval");

        String stripeStatus = sub.path("status").asText("");
        boolean cancelAtPeriodEnd = sub.path("cancel_at_period_end").asBoolean(false);
        String status;
        if ("customer.subscription.deleted".equals(type) || "canceled".equals(stripeStatus)
                || "incomplete_expired".equals(stripeStatus) || "unpaid".equals(stripeStatus)) {
            status = Subscriptions.EXPIRED;
        } else if ("active".equals(stripeStatus) || "trialing".equals(stripeStatus) || "past_due".equals(stripeStatus)) {
            status = cancelAtPeriodEnd ? Subscriptions.CANCELLED : Subscriptions.ACTIVE;
        } else {
            return Result.ignored("Subscription status " + stripeStatus + " grants nothing yet");
        }

        Map<String, Object> existing = store.readSubscription(userId);
        String existingSource = existing == null ? null : Subscriptions.sourceOf(existing);
        boolean storeLive = existing != null && !"stripe".equals(existingSource) && Subscriptions.isPaid(existing, clock);

        if ("customer.subscription.created".equals(type) && storeLive && !Subscriptions.EXPIRED.equals(status)) {
            Map<String, Object> flag = new HashMap<>();
            flag.put("userId", userId);
            flag.put("storeSource", existingSource);
            flag.put("stripeSubscriptionId", sub.path("id").asText());
            flag.put("storeUntil", existing.get("subscriptionUntil"));
            store.writeFlag("paid_twice", flag);
            return Result.flagged("Stripe subscription started while one from " + Subscriptions.describe(existingSource)
                    + " is live: paid twice, refund one");
        }
        if (storeLive) {
            return Result.ignored("A live store subscription owns this record; Stripe changes don't replace it");
        }
        if (existing != null && "stripe".equals(existingSource)
                && existing.get("lastEventTimestampMs") instanceof Number last && eventMs < last.longValue()) {
            return Result.ignored("Older than the last applied event (arrived out of order)");
        }

        Map<String, Object> fields = new HashMap<>();
        fields.put("userId", userId);
        fields.put("source", "stripe");
        fields.put("subscriptionId", sub.path("id").asText());
        fields.put("subscriptionType", plan);
        fields.put("status", status);
        long periodEnd = sub.path("current_period_end").asLong(0);
        if (periodEnd > 0) {
            fields.put("subscriptionUntil", Instant.ofEpochSecond(periodEnd).atZone(ZoneOffset.UTC).toLocalDate().toString());
        }
        fields.put("lastEventTimestampMs", eventMs);
        store.writeSubscription(userId, fields);
        return Result.applied(type.substring("customer.subscription.".length()) + " → " + status + " via Stripe");
    }
}
