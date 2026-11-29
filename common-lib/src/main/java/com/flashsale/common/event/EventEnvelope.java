package com.flashsale.common.event;

import java.time.Instant;
import java.util.UUID;

/**
 * What every event on Kafka looks like (JSON). The envelope fields are the same for all event types.
 *
 * @param eventId    unique per event; consumers use it to drop duplicates (delivery is at-least-once)
 * @param type       e.g. "OrderCreated"; tells the consumer how to read {@code data}
 * @param version    schema version of {@code data}; bump it on a breaking change so consumers can handle both
 * @param occurredAt when the business fact happened (not when it was published)
 * @param data       the event itself, e.g. {@link OrderCreated}
 */
public record EventEnvelope<T>(UUID eventId, String type, int version, Instant occurredAt, T data) {

    /**
     * Checks the envelope fields every consumer relies on.
     *
     * @param expectedType     the type this topic carries
     * @param supportedVersion the newest version of {@code data} this consumer understands. A newer one (a producer
     *                         deployed with a breaking change before its consumers) is rejected instead of being read
     *                         with the old schema, which could silently drop or misread fields (Day 2 review).
     * @return this, for chaining
     * @throws InvalidEventException if a field is missing, or the type or version is not one this consumer handles
     */
    public EventEnvelope<T> requireValid(String expectedType, int supportedVersion) {
        if (eventId == null) {
            throw new InvalidEventException("eventId is missing");
        }
        if (!expectedType.equals(type)) {
            throw new InvalidEventException("type must be " + expectedType + ", was " + type);
        }
        if (version < 1 || version > supportedVersion) {
            throw new InvalidEventException("unsupported " + type + " version " + version + " (this consumer reads 1.."
                    + supportedVersion + ")");
        }
        if (data == null) {
            throw new InvalidEventException("data is missing in event " + eventId);
        }
        return this;
    }
}
