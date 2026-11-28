package io.github.anshulsonone.subsync.engine;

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

class StripeTest {

    static final Instant NOW = Instant.parse("2026-11-01T12:00:00Z");
    static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    static final Duration MONTH = Duration.ofDays(30);
    final ObjectMapper json = new ObjectMapper();

    InMemoryEntitlementStore store;
    StripeEventHandler handler;
    StripeSignatureVerifier verifier = new StripeSignatureVerifier("whsec_test", 300, CLOCK);

    @BeforeEach
    void setUp() {
        store = new InMemoryEntitlementStore(Set.of("u1"));
        handler = new StripeEventHandler(store, CLOCK);
    }

    Result send(String id, String type, String status, boolean cancelAtEnd, Instant at) throws Exception {
        return handler.handle(json.readTree(EventFactory.stripe(id, type, "u1", "sub_1", status, cancelAtEnd, "month", at, MONTH)));
    }

    // ---- handler ----------------------------------------------------------------------------------------

    @Test
    void lifecycleCreatedCancelledAtPeriodEndDeleted() throws Exception {
        send(null, "customer.subscription.created", "active", false, NOW.minusSeconds(300));
        assertThat(store.readSubscription("u1")).containsEntry("status", "active").containsEntry("source", "stripe");
        send(null, "customer.subscription.updated", "active", true, NOW.minusSeconds(200));
        assertThat(store.readSubscription("u1")).containsEntry("status", "cancelled");
        assertThat(Subscriptions.isPaid(store.readSubscription("u1"), CLOCK)).isTrue();
        send(null, "customer.subscription.deleted", "canceled", false, NOW.minusSeconds(100));
        assertThat(store.readSubscription("u1")).containsEntry("status", "expired");
    }

    @Test
    void idempotentAndOrderSafe() throws Exception {
        assertThat(send("evt_1", "customer.subscription.created", "active", false, NOW).outcome()).isEqualTo(APPLIED);
        assertThat(send("evt_1", "customer.subscription.created", "active", false, NOW).outcome()).isEqualTo(REPEATED);
        assertThat(send("evt_0", "customer.subscription.deleted", "canceled", false, NOW.minusSeconds(3600)).outcome())
                .isEqualTo(IGNORED);
        assertThat(store.readSubscription("u1")).containsEntry("status", "active");
    }

    @Test
    void stripeCheckoutOnTopOfALiveStoreSubscriptionIsFlagged() throws Exception {
        store.writeSubscription("u1", Map.of("source", "google", "status", "active", "subscriptionType", "Yearly",
                "subscriptionUntil", "2027-06-01"));
        assertThat(send(null, "customer.subscription.created", "active", false, NOW).outcome()).isEqualTo(FLAGGED);
        assertThat(store.readSubscription("u1")).containsEntry("source", "google");
        assertThat(store.flags()).extracting(f -> f.get("type")).containsExactly("paid_twice");
    }

    @Test
    void purchaseGuardBlocksASecondSubscriptionFromAnySource() throws Exception {
        PurchaseGuard guard = new PurchaseGuard(store, CLOCK);
        assertThat(guard.canPurchase("u1").allowed()).isTrue();
        send(null, "customer.subscription.created", "active", false, NOW);
        PurchaseGuard.Decision d = guard.canPurchase("u1");
        assertThat(d.allowed()).isFalse();
        assertThat(d.source()).isEqualTo("stripe");
        assertThat(d.reason()).contains("paid until 2026-12-01");
    }

    // ---- signature --------------------------------------------------------------------------------------

    @Test
    void aCorrectSignatureVerifies() {
        String body = "{\"id\":\"evt\"}";
        verifier.verify(body, verifier.sign(body, NOW.getEpochSecond()));
    }

    @Test
    void anyOfSeveralV1SignaturesMayMatchDuringSecretRotation() {
        String body = "{\"id\":\"evt\"}";
        String good = verifier.sign(body, NOW.getEpochSecond());
        verifier.verify(body, good.replace("v1=", "v1=deadbeef,v1="));
    }

    @Test
    void aChangedBodyIsRejected() {
        String body = "{\"amount\":100}";
        String header = verifier.sign(body, NOW.getEpochSecond());
        assertThatThrownBy(() -> verifier.verify("{\"amount\":1}", header)).hasMessageContaining("does not match");
    }

    @Test
    void aReplayedOldSignatureIsRejected() {
        String body = "{}";
        String header = verifier.sign(body, NOW.minusSeconds(301).getEpochSecond());
        assertThatThrownBy(() -> verifier.verify(body, header)).hasMessageContaining("replay");
    }

    @Test
    void aSignatureMadeWithAnotherSecretIsRejected() {
        String body = "{}";
        String header = new StripeSignatureVerifier("whsec_other", 300, CLOCK).sign(body, NOW.getEpochSecond());
        assertThatThrownBy(() -> verifier.verify(body, header)).isInstanceOf(StripeSignatureVerifier.InvalidSignatureException.class);
    }

    @Test
    void missingOrMalformedHeadersAreRejected() {
        for (String h : new String[]{null, "", "v1=abc", "t=notanumber,v1=abc", "t=123"}) {
            assertThatThrownBy(() -> verifier.verify("{}", h)).isInstanceOf(StripeSignatureVerifier.InvalidSignatureException.class);
        }
    }
}
