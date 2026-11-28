package io.github.anshulsonone.subsync.engine;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A cheap distributed lock for scheduled jobs, built on "create document, fail if it exists".
 * <p>
 * Every replica of an autoscaled deployment runs the same cron. Without coordination, a per-user notification job
 * sends one copy per pod. Each run claims a key for its period (e.g. {@code "dailyDigest_2026-11-01"}); exactly one
 * caller across all pods gets {@code true}. Any failure to confirm the claim is treated as "don't run":
 * occasionally skipping a send is far less noticeable than sending it twice.
 * <p>
 * Production uses a Firestore {@code create()}; this in-memory version uses {@code putIfAbsent}, which has the same
 * atomic create-if-absent semantics.
 */
public class SchedulerLock {

    private final Map<String, Claim> claims = new ConcurrentHashMap<>();

    public record Claim(String owner, Instant claimedAt) {
    }

    public boolean tryClaim(String lockKey, String owner) {
        try {
            return claims.putIfAbsent(lockKey, new Claim(owner, Instant.now())) == null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public Claim holder(String lockKey) {
        return claims.get(lockKey);
    }

    public void clear() {
        claims.clear();
    }
}
