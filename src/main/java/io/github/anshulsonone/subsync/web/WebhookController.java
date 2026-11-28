package io.github.anshulsonone.subsync.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.anshulsonone.subsync.engine.Result;
import io.github.anshulsonone.subsync.engine.RevenueCatEventHandler;
import io.github.anshulsonone.subsync.engine.StripeEventHandler;
import io.github.anshulsonone.subsync.engine.StripeSignatureVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Public webhook endpoints. Neither provider is a signed-in user, so each request authenticates itself:
 * Stripe with an HMAC signature over the raw body, RevenueCat with a shared Authorization value.
 * <p>
 * Status codes matter: 2xx tells the provider "done, don't resend"; 5xx makes it retry with backoff. So a bad
 * signature is a 400 (retrying won't help), and a failure while applying is a 500 (the claim was released, so the
 * retry will be processed).
 */
@RestController
@RequestMapping("/webhooks")
public class WebhookController {

    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);

    private final StripeSignatureVerifier stripeVerifier;
    private final StripeEventHandler stripe;
    private final RevenueCatEventHandler revenueCat;
    private final DeliveryLog deliveries;
    private final String revenueCatAuthorization;
    private final ObjectMapper json = new ObjectMapper();

    public WebhookController(StripeSignatureVerifier stripeVerifier, StripeEventHandler stripe,
                             RevenueCatEventHandler revenueCat, DeliveryLog deliveries,
                             @Value("${revenuecat.webhook-authorization:}") String revenueCatAuthorization) {
        this.stripeVerifier = stripeVerifier;
        this.stripe = stripe;
        this.revenueCat = revenueCat;
        this.deliveries = deliveries;
        this.revenueCatAuthorization = revenueCatAuthorization == null ? "" : revenueCatAuthorization;
    }

    @PostMapping("/stripe")
    public ResponseEntity<String> stripe(@RequestBody String payload,
                                         @RequestHeader(value = "Stripe-Signature", required = false) String signature) {
        JsonNode event = parse(payload);
        String type = event == null ? null : event.path("type").asText(null);
        String id = event == null ? null : event.path("id").asText(null);
        try {
            stripeVerifier.verify(payload, signature);
        } catch (StripeSignatureVerifier.InvalidSignatureException e) {
            deliveries.add("stripe", type, id, 400, "REJECTED", e.getMessage());
            return ResponseEntity.badRequest().body("invalid signature");
        }
        if (event == null) {
            deliveries.add("stripe", null, null, 400, "REJECTED", "Body is not JSON");
            return ResponseEntity.badRequest().body("bad request");
        }
        return apply("stripe", type, id, () -> stripe.handle(event));
    }

    @PostMapping("/revenuecat")
    public ResponseEntity<String> revenueCat(@RequestHeader(value = "Authorization", required = false) String authorization,
                                             @RequestBody String body) {
        JsonNode root = parse(body);
        JsonNode event = root == null ? null : root.get("event");
        String type = event == null ? null : event.path("type").asText(null);
        String id = event == null ? null : event.path("id").asText(null);
        if (!sameSecret(revenueCatAuthorization, authorization)) {
            deliveries.add("revenuecat", type, id, 401, "REJECTED", "Authorization header does not match");
            return ResponseEntity.status(401).body("unauthorized");
        }
        if (event == null || !event.isObject()) {
            deliveries.add("revenuecat", null, null, 400, "REJECTED", "No event object in body");
            return ResponseEntity.badRequest().body("bad request");
        }
        return apply("revenuecat", type, id, () -> revenueCat.handle(event));
    }

    private ResponseEntity<String> apply(String provider, String type, String id, java.util.function.Supplier<Result> fn) {
        try {
            Result r = fn.get();
            deliveries.add(provider, type, id, 200, r.outcome().name(), r.reason());
            return ResponseEntity.ok(r.outcome().name());
        } catch (RuntimeException e) {
            log.error("{} event {} failed: {}", provider, id, e.toString());
            deliveries.add(provider, type, id, 500, "ERROR", e.getMessage() + ". Claim released, the provider will retry");
            return ResponseEntity.internalServerError().body("retry");
        }
    }

    /** Constant-time comparison; an unset secret accepts nothing. */
    static boolean sameSecret(String expected, String given) {
        if (expected.isEmpty() || given == null) return false;
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    private JsonNode parse(String body) {
        try {
            return json.readTree(body);
        } catch (Exception e) {
            return null;
        }
    }
}
