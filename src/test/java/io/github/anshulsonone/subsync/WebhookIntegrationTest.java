package io.github.anshulsonone.subsync;

import io.github.anshulsonone.subsync.sim.SimulatorController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Boots the app on a random port and drives the real webhook endpoints over HTTP. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebhookIntegrationTest {

    @Autowired
    TestRestTemplate http;

    private SimulatorController.State scenario(String id) {
        return http.postForObject("/api/sim/scenario/" + id, null, SimulatorController.State.class);
    }

    private static List<String> outcomes(SimulatorController.State s) {
        return s.deliveries().reversed().stream().map(d -> d.httpStatus() + " " + d.outcome()).toList();
    }

    @Test
    void duplicateDelivery() {
        assertThat(outcomes(scenario("duplicate"))).containsExactly("200 APPLIED", "200 REPEATED");
    }

    @Test
    void outOfOrderEventsLeaveTheNewestStateInPlace() {
        SimulatorController.State s = scenario("out-of-order");
        assertThat(outcomes(s)).containsExactly("200 APPLIED", "200 IGNORED", "200 IGNORED");
        assertThat(s.paid()).isTrue();
    }

    @Test
    void paidTwiceIsFlaggedAndTheGuardRefusesAThirdPurchase() {
        SimulatorController.State s = scenario("paid-twice");
        assertThat(outcomes(s)).containsExactly("200 APPLIED", "200 FLAGGED");
        assertThat(s.subscription()).containsEntry("source", "stripe");
        assertThat(s.flags()).extracting(f -> f.get("type")).containsExactly("paid_twice");
        assertThat(s.guard().allowed()).isFalse();
    }

    @Test
    void forgedAndReplayedRequestsAreRejectedAndOnlyTheGenuineOneApplies() {
        assertThat(outcomes(scenario("forged")))
                .containsExactly("400 REJECTED", "400 REJECTED", "401 REJECTED", "200 APPLIED");
    }

    @Test
    void aCrashMidApplyReturns500AndTheRetrySucceeds() {
        SimulatorController.State s = scenario("retry");
        assertThat(outcomes(s)).containsExactly("500 ERROR", "200 APPLIED");
        assertThat(s.paid()).isTrue();
    }

    @Test
    void lifecyclesEndExpired() {
        assertThat(scenario("ios-lifecycle").paid()).isFalse();
        SimulatorController.State stripe = scenario("stripe-lifecycle");
        assertThat(outcomes(stripe)).containsOnly("200 APPLIED");
        assertThat(stripe.subscription()).containsEntry("status", "expired");
    }

    @Test
    void unsignedStripeAndUnauthenticatedRevenueCatCallsAreRefused() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> stripe = http.postForEntity("/webhooks/stripe", new HttpEntity<>("{}", h), String.class);
        ResponseEntity<String> rc = http.postForEntity("/webhooks/revenuecat", new HttpEntity<>("{\"event\":{}}", h), String.class);
        assertThat(stripe.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rc.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void podRaceSendsOnceWithTheLockAndOncePerPodWithout() {
        assertThat(http.postForObject("/api/sim/race?pods=24&useLock=true", null, SimulatorController.Race.class).sends())
                .isEqualTo(1);
        assertThat(http.postForObject("/api/sim/race?pods=24&useLock=false", null, SimulatorController.Race.class).sends())
                .isEqualTo(24);
    }

}
