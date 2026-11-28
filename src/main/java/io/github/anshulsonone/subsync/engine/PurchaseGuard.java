package io.github.anshulsonone.subsync.engine;

import io.github.anshulsonone.subsync.store.EntitlementStore;

import java.time.Clock;
import java.util.Map;

/**
 * One subscription per account, whichever way it was bought. Asked before any checkout starts (web or app), so the
 * double-payment flags in the webhook handlers are a last line of defence, not the main one.
 */
public class PurchaseGuard {

    public record Decision(boolean allowed, String reason, String source, String until) {
    }

    private final EntitlementStore store;
    private final Clock clock;

    public PurchaseGuard(EntitlementStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public Decision canPurchase(String userId) {
        Map<String, Object> current = store.readSubscription(userId);
        if (!Subscriptions.isPaid(current, clock)) return new Decision(true, null, null, null);
        String source = Subscriptions.sourceOf(current);
        Object until = current.get("subscriptionUntil");
        return new Decision(false, "You already have a subscription, bought through " + Subscriptions.describe(source)
                + (until == null ? "." : ", paid until " + until + "."), source, until == null ? null : until.toString());
    }
}
