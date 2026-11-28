package io.github.anshulsonone.subsync.engine;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Verifies the {@code Stripe-Signature} header the way Stripe specifies:
 * {@code t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>}.
 * <ul>
 *   <li>The HMAC is computed over the <b>raw</b> body bytes. Re-serialised JSON would not match.</li>
 *   <li>Compared in constant time, so the signature can't be guessed byte by byte from response timing.</li>
 *   <li>Rejected if the timestamp is more than the tolerance from now, which stops replay of captured requests.</li>
 *   <li>Any of several {@code v1} entries may match (Stripe sends more than one while a secret is being rolled).</li>
 * </ul>
 */
public class StripeSignatureVerifier {

    public static final long DEFAULT_TOLERANCE_SECONDS = 300;

    public static class InvalidSignatureException extends RuntimeException {
        public InvalidSignatureException(String message) {
            super(message);
        }
    }

    private final byte[] secret;
    private final long toleranceSeconds;
    private final Clock clock;

    public StripeSignatureVerifier(String secret, long toleranceSeconds, Clock clock) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.toleranceSeconds = toleranceSeconds;
        this.clock = clock;
    }

    public void verify(String payload, String header) {
        if (header == null || header.isBlank()) throw new InvalidSignatureException("Missing Stripe-Signature header");
        Long timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if ("t".equals(kv[0])) {
                try {
                    timestamp = Long.parseLong(kv[1]);
                } catch (NumberFormatException e) {
                    throw new InvalidSignatureException("Malformed timestamp");
                }
            } else if ("v1".equals(kv[0])) {
                signatures.add(kv[1]);
            }
        }
        if (timestamp == null || signatures.isEmpty()) throw new InvalidSignatureException("Malformed signature header");

        byte[] expected = hmac(timestamp + "." + payload).getBytes(StandardCharsets.UTF_8);
        boolean match = false;
        for (String s : signatures) {
            match |= MessageDigest.isEqual(expected, s.getBytes(StandardCharsets.UTF_8));
        }
        if (!match) throw new InvalidSignatureException("Signature does not match the payload");

        long age = Math.abs(clock.instant().getEpochSecond() - timestamp);
        if (age > toleranceSeconds) {
            throw new InvalidSignatureException("Timestamp is " + age + "s old (tolerance " + toleranceSeconds + "s): possible replay");
        }
    }

    /** Builds a valid header; used by the simulator and tests. */
    public String sign(String payload, long timestamp) {
        return "t=" + timestamp + ",v1=" + hmac(timestamp + "." + payload);
    }

    private String hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
