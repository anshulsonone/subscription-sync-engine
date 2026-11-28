package io.github.anshulsonone.subsync.store;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Thread-safe in-memory store. {@link #failNextWrites} injects failures to demonstrate retry handling. */
public class InMemoryEntitlementStore implements EntitlementStore {

    private final Map<String, Map<String, Object>> claimedEvents = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> subscriptions = new ConcurrentHashMap<>();
    private final List<Map<String, Object>> flags = Collections.synchronizedList(new ArrayList<>());
    private final Set<String> users = ConcurrentHashMap.newKeySet();
    private final AtomicInteger failNextWrites = new AtomicInteger();

    public InMemoryEntitlementStore(Set<String> users) {
        this.users.addAll(users);
    }

    @Override
    public boolean claimEvent(String eventId, Map<String, Object> meta) {
        return claimedEvents.putIfAbsent(eventId, new HashMap<>(meta)) == null;
    }

    @Override
    public void releaseEvent(String eventId) {
        claimedEvents.remove(eventId);
    }

    @Override
    public boolean userExists(String userId) {
        return users.contains(userId);
    }

    @Override
    public Map<String, Object> readSubscription(String userId) {
        Map<String, Object> s = subscriptions.get(userId);
        return s == null ? null : new LinkedHashMap<>(s);
    }

    @Override
    public void writeSubscription(String userId, Map<String, Object> fields) {
        if (failNextWrites.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new IllegalStateException("simulated database outage");
        }
        subscriptions.compute(userId, (k, old) -> {
            Map<String, Object> merged = old == null ? new LinkedHashMap<>() : new LinkedHashMap<>(old);
            merged.putAll(fields);
            merged.put("updatedAt", Instant.now().toString());
            return merged;
        });
    }

    @Override
    public void writeFlag(String type, Map<String, Object> data) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("type", type);
        f.putAll(data);
        f.put("raisedAt", Instant.now().toString());
        flags.add(f);
    }

    @Override
    public List<Map<String, Object>> flags() {
        synchronized (flags) {
            return List.copyOf(flags);
        }
    }

    public void failNextWrites(int n) {
        failNextWrites.set(n);
    }

    public int claimedEventCount() {
        return claimedEvents.size();
    }

    public void clear() {
        claimedEvents.clear();
        subscriptions.clear();
        flags.clear();
        failNextWrites.set(0);
    }
}
