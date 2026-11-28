package io.github.anshulsonone.subsync.web;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** Every webhook delivery the endpoints received, newest first, for the demo's timeline. */
public class DeliveryLog {

    public record Delivery(long seq, String at, String provider, String eventType, String eventId, int httpStatus,
                           String outcome, String reason, String note) {
    }

    private static final int MAX = 200;
    private final Deque<Delivery> deliveries = new ArrayDeque<>();
    private long seq;

    public synchronized void add(String provider, String eventType, String eventId, int status, String outcome,
                                 String reason) {
        deliveries.addFirst(new Delivery(++seq, Instant.now().toString(), provider, eventType, eventId, status, outcome,
                reason, null));
        while (deliveries.size() > MAX) deliveries.removeLast();
    }

    /** Attaches the simulator's description of what it sent to the most recent delivery. */
    public synchronized void annotateLatest(String note) {
        Delivery d = deliveries.pollFirst();
        if (d != null) {
            deliveries.addFirst(new Delivery(d.seq(), d.at(), d.provider(), d.eventType(), d.eventId(), d.httpStatus(),
                    d.outcome(), d.reason(), note));
        }
    }

    public synchronized List<Delivery> all() {
        return new ArrayList<>(deliveries);
    }

    public synchronized void clear() {
        deliveries.clear();
    }
}
