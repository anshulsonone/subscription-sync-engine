package io.github.anshulsonone.subsync.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.anshulsonone.subsync.sim.EventFactory;
import io.github.anshulsonone.subsync.store.InMemoryEntitlementStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;

import static io.github.anshulsonone.subsync.engine.Result.Outcome.APPLIED;
import static io.github.anshulsonone.subsync.engine.Result.Outcome.FLAGGED;
import static io.github.anshulsonone.subsync.engine.Result.Outcome.IGNORED;
import static io.github.anshulsonone.subsync.engine.Result.Outcome.REPEATED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RevenueCatEventHandlerTest {

    static final Instant NOW = Instant.parse("2026-11-01T12:00:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    static final Duration MONTH = Duration.ofDays(30);
    final ObjectMapper json = new ObjectMapper();

    InMemoryEntitlementStore store;
    RevenueCatEventHandler handler;

    @BeforeEach
    void setUp() {
        store = new InMemoryEntitlementStore(Set.of("u1"));
        handler = new RevenueCatEventHandler(store, false, CLOCK);
    }

    JsonNode rc(String id, String type, String storeName, Instant at, Duration valid) throws Exception {
        return json.readTree(EventFactory.revenueCat(id, type, "u1", storeName, "inforead_monthly", at, valid, null)).get("event");
    }

    Result send(String type, Instant at, Duration valid) throws Exception {
        return handler.handle(rc(null, type, "APP_STORE", at, valid));
    }

    Map<String, Object> sub() {
        return store.readSubscription("u1");
    }

    @Test
    void purchaseGrantsAccessThroughTheExpiryDate() throws Exception {
        assertThat(send("INITIAL_PURCHASE", NOW, MONTH).outcome()).isEqualTo(APPLIED);
        assertThat(sub()).containsEntry("status", "active").containsEntry("source", "apple")
                .containsEntry("subscriptionType", "Monthly").containsEntry("subscriptionUntil", "2026-12-01");
        assertThat(Subscriptions.isPaid(sub(), CLOCK)).isTrue();
    }

    @Test
    void cancellationKeepsAccessUntilThePeriodEndsThenExpiryRemovesIt() throws Exception {
        send("INITIAL_PURCHASE", NOW.minusSeconds(300), MONTH);
        send("CANCELLATION", NOW.minusSeconds(200), MONTH);
        assertThat(sub()).containsEntry("status", "cancelled");
        assertThat(Subscriptions.isPaid(sub(), CLOCK)).isTrue();
        send("EXPIRATION", NOW.minusSeconds(100), Duration.ZERO);
        assertThat(Subscriptions.isPaid(sub(), CLOCK)).isFalse();
    }

    @Test
    void duplicateDeliveryIsSkipped() throws Exception {
        JsonNode e = rc("EVT-1", "INITIAL_PURCHASE", "APP_STORE", NOW, MONTH);
        assertThat(handler.handle(e).outcome()).isEqualTo(APPLIED);
        assertThat(handler.handle(e).outcome()).isEqualTo(REPEATED);
    }

    @Test
    void anOlderEventArrivingLateIsIgnored() throws Exception {
        send("RENEWAL", NOW, Duration.ofDays(60));
        assertThat(send("EXPIRATION", NOW.minus(Duration.ofDays(2)), Duration.ZERO).outcome()).isEqualTo(IGNORED);
        assertThat(sub()).containsEntry("status", "active");
    }

    @Test
    void storePurchaseOnTopOfLiveStripeIsFlaggedNotApplied() throws Exception {
        store.writeSubscription("u1", Map.of("source", "stripe", "status", "active", "subscriptionType", "Monthly",
                "subscriptionUntil", "2026-12-15", "subscriptionId", "sub_1"));
        Result r = send("INITIAL_PURCHASE", NOW, MONTH);
        assertThat(r.outcome()).isEqualTo(FLAGGED);
        assertThat(sub()).containsEntry("source", "stripe");
        assertThat(store.flags()).singleElement().satisfies(f -> {
            assertThat(f).containsEntry("type", "paid_twice").containsEntry("stripeSubscriptionId", "sub_1");
        });
    }

    @Test
    void anExpiredStripeRecordDoesNotBlockAStorePurchase() throws Exception {
        store.writeSubscription("u1", Map.of("source", "stripe", "status", "expired", "subscriptionType", "Monthly",
                "subscriptionUntil", "2026-10-01"));
        assertThat(send("INITIAL_PURCHASE", NOW, MONTH).outcome()).isEqualTo(APPLIED);
        assertThat(sub()).containsEntry("source", "apple");
    }

    @Test
    void storeExpiryCannotEndALiveStripeSubscription() throws Exception {
        store.writeSubscription("u1", Map.of("source", "stripe", "status", "active", "subscriptionType", "Monthly",
                "subscriptionUntil", "2026-12-15"));
        assertThat(handler.handle(rc(null, "EXPIRATION", "PLAY_STORE", NOW, Duration.ZERO)).outcome()).isEqualTo(IGNORED);
        assertThat(sub()).containsEntry("status", "active");
    }

    @Test
    void failureWhileApplyingReleasesTheClaimSoTheRetryIsProcessed() throws Exception {
        JsonNode e = rc("EVT-2", "INITIAL_PURCHASE", "APP_STORE", NOW, MONTH);
        store.failNextWrites(1);
        assertThatThrownBy(() -> handler.handle(e)).isInstanceOf(IllegalStateException.class);
        assertThat(handler.handle(e).outcome()).isEqualTo(APPLIED);
    }

    @Test
    void sandboxEventsAreIgnoredInProductionButAcceptedWhenEnabled() throws Exception {
        String payload = EventFactory.revenueCat(null, "INITIAL_PURCHASE", "u1", "APP_STORE", "inforead_monthly", NOW, MONTH, "SANDBOX");
        assertThat(handler.handle(json.readTree(payload).get("event")).outcome()).isEqualTo(IGNORED);
        RevenueCatEventHandler sandbox = new RevenueCatEventHandler(store, true, CLOCK);
        String again = EventFactory.revenueCat(null, "INITIAL_PURCHASE", "u1", "APP_STORE", "inforead_monthly", NOW, MONTH, "SANDBOX");
        assertThat(sandbox.handle(json.readTree(again).get("event")).outcome()).isEqualTo(APPLIED);
    }

    @Test
    void transferBetweenAccountsIsFlagged() throws Exception {
        assertThat(send("TRANSFER", NOW, null).outcome()).isEqualTo(FLAGGED);
        assertThat(store.flags()).extracting(f -> f.get("type")).containsExactly("revenuecat_transfer");
    }

    @Test
    void productChangeUpdatesThePlanButNotTheStatus() throws Exception {
        send("CANCELLATION", NOW.minusSeconds(100), MONTH);
        JsonNode change = json.readTree(EventFactory.revenueCat(null, "PRODUCT_CHANGE", "u1", "APP_STORE",
                "inforead_monthly", NOW, MONTH, null)).get("event");
        ((com.fasterxml.jackson.databind.node.ObjectNode) change).put("new_product_id", "inforead_yearly");
        assertThat(handler.handle(change).outcome()).isEqualTo(APPLIED);
        assertThat(sub()).containsEntry("subscriptionType", "Yearly").containsEntry("status", "cancelled");
    }

    @Test
    void unknownUsersAnonymousUsersAndUnknownProductsAreIgnored() throws Exception {
        String unknown = EventFactory.revenueCat(null, "INITIAL_PURCHASE", "u-nobody", "APP_STORE", "inforead_monthly", NOW, MONTH, null);
        String anon = EventFactory.revenueCat(null, "INITIAL_PURCHASE", "$RCAnonymousID:abc", "APP_STORE", "inforead_monthly", NOW, MONTH, null);
        String product = EventFactory.revenueCat(null, "INITIAL_PURCHASE", "u1", "APP_STORE", "some_consumable", NOW, MONTH, null);
        for (String p : new String[]{unknown, anon, product}) {
            assertThat(handler.handle(json.readTree(p).get("event")).outcome()).isEqualTo(IGNORED);
        }
        assertThat(sub()).isNull();
    }

    @Test
    void planAndSourceMapping() {
        assertThat(RevenueCatEventHandler.planOf("inforead_annual")).isEqualTo("Yearly");
        assertThat(RevenueCatEventHandler.planOf("com.x.monthly")).isEqualTo("Monthly");
        assertThat(RevenueCatEventHandler.planOf("coins_100")).isNull();
        assertThat(RevenueCatEventHandler.sourceOf("PLAY_STORE")).isEqualTo("google");
        assertThat(RevenueCatEventHandler.sourceOf("STRIPE")).isNull();
    }
}
