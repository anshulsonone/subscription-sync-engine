package io.github.anshulsonone.subsync.store;

import java.util.List;
import java.util.Map;

/**
 * Persistence the sync engine needs. The contract mirrors a document database:
 * {@link #claimEvent} is a <i>create</i> that fails if the document already exists, which is what makes webhook
 * handling idempotent across retries, duplicate deliveries and multiple server replicas.
 */
public interface EntitlementStore {

    /** Atomically records that this event is being handled. False when it already was (a duplicate delivery). */
    boolean claimEvent(String eventId, Map<String, Object> meta);

    /** Undoes a claim when handling failed, so the provider's retry is processed instead of skipped. */
    void releaseEvent(String eventId);

    boolean userExists(String userId);

    /** The user's single subscription record, or null. */
    Map<String, Object> readSubscription(String userId);

    /** Merges fields into the user's subscription record. */
    void writeSubscription(String userId, Map<String, Object> fields);

    /** Raises something for an admin to look at (e.g. a user who paid twice). */
    void writeFlag(String type, Map<String, Object> data);

    List<Map<String, Object>> flags();
}
