package io.github.anshulsonone.subsync.sim;

import io.github.anshulsonone.subsync.engine.PurchaseGuard;
import io.github.anshulsonone.subsync.engine.SchedulerLock;
import io.github.anshulsonone.subsync.engine.StripeSignatureVerifier;
import io.github.anshulsonone.subsync.engine.Subscriptions;
import io.github.anshulsonone.subsync.store.InMemoryEntitlementStore;
import io.github.anshulsonone.subsync.web.DeliveryLog;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Drives the webhook endpoints over real HTTP, exactly as Stripe and RevenueCat would, so every delivery goes
 * through signature checks, parsing and status codes.
 */
@RestController
@RequestMapping("/api/sim")
public class SimulatorController {

    public static final String USER = "u-ana";
    private static final Duration MONTH = Duration.ofDays(30);

    private final InMemoryEntitlementStore store;
    private final DeliveryLog deliveries;
    private final PurchaseGuard guard;
    private final SchedulerLock lock;
    private final StripeSignatureVerifier signer;
    private final WebServerApplicationContext server;
    private final String rcAuthorization;
    private final Clock clock;
    private RestClient http;

    public SimulatorController(InMemoryEntitlementStore store, DeliveryLog deliveries, PurchaseGuard guard,
                               SchedulerLock lock, StripeSignatureVerifier signer, WebServerApplicationContext server,
                               @Value("${revenuecat.webhook-authorization:}") String rcAuthorization, Clock clock) {
        this.store = store;
        this.deliveries = deliveries;
        this.guard = guard;
        this.lock = lock;
        this.signer = signer;
        this.server = server;
        this.rcAuthorization = rcAuthorization;
        this.clock = clock;
    }

    // ---- state ----------------------------------------------------------------------------------------------

    public record State(Map<String, Object> subscription, boolean paid, PurchaseGuard.Decision guard,
                        List<Map<String, Object>> flags, List<DeliveryLog.Delivery> deliveries, int processedEvents) {
    }

    @GetMapping("/state")
    public State state() {
        Map<String, Object> sub = store.readSubscription(USER);
        return new State(sub, Subscriptions.isPaid(sub, clock), guard.canPurchase(USER), store.flags(),
                deliveries.all(), store.claimedEventCount());
    }

    @PostMapping("/reset")
    public State reset() {
        store.clear();
        deliveries.clear();
        lock.clear();
        return state();
    }

    // ---- single events --------------------------------------------------------------------------------------

    /**
     * @param provider   stripe | revenuecat
     * @param type       provider event type
     * @param store      APP_STORE | PLAY_STORE (RevenueCat)
     * @param plan       monthly | yearly
     * @param ageMinutes how long ago the event happened (to test ordering)
     * @param eventId    reuse an id to simulate a duplicate delivery
     * @param tamper     modify the body after signing / send a wrong Authorization header
     */
    public record SendRequest(String provider, String type, String store, String plan, Integer ageMinutes,
                              String eventId, Boolean tamper, Boolean cancelAtPeriodEnd, Boolean sandbox) {
    }

    @PostMapping("/send")
    public State send(@RequestBody SendRequest r) {
        Instant at = clock.instant().minus(Duration.ofMinutes(r.ageMinutes() == null ? 0 : r.ageMinutes()));
        boolean yearly = "yearly".equalsIgnoreCase(r.plan());
        Duration valid = yearly ? Duration.ofDays(365) : MONTH;
        if ("revenuecat".equals(r.provider())) {
            String product = yearly ? "inforead_yearly" : "inforead_monthly";
            String payload = EventFactory.revenueCat(r.eventId(), r.type(), USER,
                    r.store() == null ? "APP_STORE" : r.store(), product, at,
                    "EXPIRATION".equals(r.type()) ? Duration.ZERO : valid, Boolean.TRUE.equals(r.sandbox()) ? "SANDBOX" : null);
            postRevenueCat(payload, Boolean.TRUE.equals(r.tamper()) ? "Bearer guessed-secret" : rcAuthorization,
                    Boolean.TRUE.equals(r.tamper()) ? "wrong Authorization header" : null);
        } else if ("stripe".equals(r.provider())) {
            String status = "customer.subscription.deleted".equals(r.type()) ? "canceled" : "active";
            String payload = EventFactory.stripe(r.eventId(), r.type(), USER, "sub_" + Math.abs(USER.hashCode()), status,
                    Boolean.TRUE.equals(r.cancelAtPeriodEnd()), yearly ? "year" : "month", at, valid);
            String header = signer.sign(payload, clock.instant().getEpochSecond());
            if (Boolean.TRUE.equals(r.tamper())) {
                postStripe(payload.replace("\"month\"", "\"year\""), header, "body changed after signing");
            } else {
                postStripe(payload, header, null);
            }
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "provider must be stripe or revenuecat");
        }
        return state();
    }

    // ---- scripted scenarios ---------------------------------------------------------------------------------

    public record ScenarioInfo(String id, String title, String description) {
    }

    @GetMapping("/scenarios")
    public List<ScenarioInfo> scenarios() {
        return List.of(
                new ScenarioInfo("ios-lifecycle", "App Store lifecycle", "Purchase → renewal → cancel (still paid) → expiry."),
                new ScenarioInfo("stripe-lifecycle", "Stripe lifecycle", "Created → cancel at period end → deleted."),
                new ScenarioInfo("duplicate", "Duplicate delivery", "The same RevenueCat event delivered twice (a network retry)."),
                new ScenarioInfo("out-of-order", "Out-of-order events", "A renewal arrives before the purchase it follows."),
                new ScenarioInfo("paid-twice", "Paid twice", "Live Stripe subscription, then an App Store purchase."),
                new ScenarioInfo("store-expiry", "Store expiry vs Stripe", "A Google Play expiry must not end a live Stripe plan."),
                new ScenarioInfo("forged", "Forged & replayed", "Tampered body, replayed signature, wrong RevenueCat secret."),
                new ScenarioInfo("retry", "Crash → retry", "Database fails mid-apply; the provider's retry succeeds."));
    }

    @PostMapping("/scenario/{id}")
    public State scenario(@PathVariable String id) {
        reset();
        Instant now = clock.instant();
        switch (id) {
            case "ios-lifecycle" -> {
                rc("INITIAL_PURCHASE", "APP_STORE", now.minus(Duration.ofHours(4)), MONTH, null, "Day 0: bought monthly in the iOS app");
                rc("RENEWAL", "APP_STORE", now.minus(Duration.ofHours(3)), Duration.ofDays(60), null, "Renewed for another month");
                rc("CANCELLATION", "APP_STORE", now.minus(Duration.ofHours(2)), Duration.ofDays(60), null, "Turned off auto-renew: keeps access until the paid period ends");
                rc("EXPIRATION", "APP_STORE", now.minus(Duration.ofHours(1)), Duration.ofDays(-1), null, "Paid period over");
            }
            case "stripe-lifecycle" -> {
                stripe("customer.subscription.created", "active", false, now.minus(Duration.ofHours(3)), null, "Checkout completed on the web");
                stripe("customer.subscription.updated", "active", true, now.minus(Duration.ofHours(2)), null, "Cancelled in the billing portal (at period end)");
                stripe("customer.subscription.deleted", "canceled", false, now.minus(Duration.ofHours(1)), null, "Period ended");
            }
            case "duplicate" -> {
                String rcId = UUID.randomUUID().toString().toUpperCase();
                rc("INITIAL_PURCHASE", "APP_STORE", now.minus(Duration.ofMinutes(5)), MONTH, rcId, "First delivery");
                rc("INITIAL_PURCHASE", "APP_STORE", now.minus(Duration.ofMinutes(5)), MONTH, rcId, "Same event again (network retry)");
            }
            case "out-of-order" -> {
                rc("RENEWAL", "APP_STORE", now.minus(Duration.ofMinutes(10)), Duration.ofDays(60), null, "Newer renewal delivered first");
                rc("INITIAL_PURCHASE", "APP_STORE", now.minus(Duration.ofDays(30)), MONTH, null, "Older purchase arrives late");
                rc("EXPIRATION", "APP_STORE", now.minus(Duration.ofDays(1)), Duration.ZERO, null, "Stale expiry arrives late");
            }
            case "paid-twice" -> {
                stripe("customer.subscription.created", "active", false, now.minus(Duration.ofHours(1)), null, "Subscribed on the web");
                rc("INITIAL_PURCHASE", "APP_STORE", now.minus(Duration.ofMinutes(5)), MONTH, null, "Then bought again in the iOS app");
            }
            case "store-expiry" -> {
                stripe("customer.subscription.created", "active", false, now.minus(Duration.ofHours(1)), null, "Live Stripe subscription");
                rc("EXPIRATION", "PLAY_STORE", now.minus(Duration.ofMinutes(5)), Duration.ZERO, null, "An old Google Play subscription expires");
            }
            case "forged" -> {
                String good = EventFactory.stripe(null, "customer.subscription.created", USER, "sub_x", "active", false,
                        "month", now, MONTH);
                postStripe(good.replace("\"month\"", "\"year\""), signer.sign(good, now.getEpochSecond()),
                        "Body changed after signing (month → year)");
                postStripe(good, signer.sign(good, now.minus(Duration.ofMinutes(20)).getEpochSecond()),
                        "Valid signature captured 20 minutes ago and replayed");
                postRevenueCat(EventFactory.revenueCat(null, "INITIAL_PURCHASE", USER, "APP_STORE", "inforead_yearly",
                        now, Duration.ofDays(365), null), "Bearer guessed-secret", "RevenueCat call with a guessed secret");
                postStripe(good, signer.sign(good, now.getEpochSecond()), "The genuine event, correctly signed");
            }
            case "retry" -> {
                String rcId = UUID.randomUUID().toString().toUpperCase();
                store.failNextWrites(1);
                rc("INITIAL_PURCHASE", "APP_STORE", now.minus(Duration.ofMinutes(3)), MONTH, rcId, "Database write fails mid-apply");
                rc("INITIAL_PURCHASE", "APP_STORE", now.minus(Duration.ofMinutes(3)), MONTH, rcId, "RevenueCat retries the same event");
            }
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown scenario");
        }
        return state();
    }

    // ---- scheduler lock race --------------------------------------------------------------------------------

    public record Pod(String name, boolean won, int sent, long waitedMicros) {
    }

    public record Race(String lockKey, boolean useLock, int sends, List<Pod> pods) {
    }

    /** N pods fire the same cron at the same instant; each sends the daily digest if it should. */
    @PostMapping("/race")
    public Race race(@RequestParam(defaultValue = "8") int pods, @RequestParam(defaultValue = "true") boolean useLock)
            throws InterruptedException {
        int n = Math.max(2, Math.min(32, pods));
        String key = "dailyDigest_" + java.time.LocalDate.now(clock) + "_run" + UUID.randomUUID().toString().substring(0, 4);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger sends = new AtomicInteger();
        List<Pod> results = java.util.Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(n);
        for (int i = 0; i < n; i++) {
            String name = "api-" + Integer.toHexString(0x5f3a + i * 977) + "-" + (char) ('a' + i % 26) + (i / 26);
            pool.submit(() -> {
                try {
                    start.await();
                    long t = System.nanoTime();
                    boolean run = !useLock || lock.tryClaim(key, name);
                    long waited = (System.nanoTime() - t) / 1000;
                    if (run) sends.incrementAndGet();
                    results.add(new Pod(name, useLock && run, run ? 1 : 0, waited));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        pool.awaitTermination(5, TimeUnit.SECONDS);
        List<Pod> sorted = new ArrayList<>(results);
        sorted.sort(java.util.Comparator.comparing(Pod::name));
        return new Race(key, useLock, sends.get(), sorted);
    }

    // ---- helpers --------------------------------------------------------------------------------------------

    private void rc(String type, String storeName, Instant at, Duration valid, String id, String note) {
        String product = "inforead_monthly";
        postRevenueCat(EventFactory.revenueCat(id, type, USER, storeName, product, at, valid, null), rcAuthorization, note);
    }

    private void stripe(String type, String status, boolean cancelAtPeriodEnd, Instant at, String id, String note) {
        String payload = EventFactory.stripe(id, type, USER, "sub_" + Math.abs(USER.hashCode()), status, cancelAtPeriodEnd,
                "month", at, MONTH);
        postStripe(payload, signer.sign(payload, clock.instant().getEpochSecond()), note);
    }

    private void postStripe(String payload, String signature, String note) {
        client().post().uri("/webhooks/stripe").header("Stripe-Signature", signature)
                .header("Content-Type", "application/json").body(payload)
                .retrieve().onStatus(s -> true, (req, res) -> { }).toBodilessEntity();
        if (note != null) deliveries.annotateLatest(note);
    }

    private void postRevenueCat(String payload, String authorization, String note) {
        client().post().uri("/webhooks/revenuecat").header("Authorization", authorization)
                .header("Content-Type", "application/json").body(payload)
                .retrieve().onStatus(s -> true, (req, res) -> { }).toBodilessEntity();
        if (note != null) deliveries.annotateLatest(note);
    }

    private RestClient client() {
        if (http == null) {
            http = RestClient.builder().baseUrl("http://127.0.0.1:" + server.getWebServer().getPort()).build();
        }
        return http;
    }
}
