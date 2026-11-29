package com.flashsale.common.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EventEnvelopeTest {

    @Test
    void validEnvelopePasses() {
        EventEnvelope<String> envelope = new EventEnvelope<>(UUID.randomUUID(), "OrderCreated", 1, Instant.now(), "x");

        assertThat(envelope.requireValid("OrderCreated", 1)).isSameAs(envelope);
    }

    @Test
    void missingEventIdWrongTypeOrMissingDataAreInvalid() {
        assertThatThrownBy(() -> new EventEnvelope<>(null, "OrderCreated", 1, Instant.now(), "x")
                .requireValid("OrderCreated", 1))
                .isInstanceOf(InvalidEventException.class).hasMessageContaining("eventId");
        assertThatThrownBy(() -> new EventEnvelope<>(UUID.randomUUID(), "PaymentFailed", 1, Instant.now(), "x")
                .requireValid("OrderCreated", 1))
                .isInstanceOf(InvalidEventException.class).hasMessageContaining("type");
        assertThatThrownBy(() -> new EventEnvelope<>(UUID.randomUUID(), null, 1, Instant.now(), "x")
                .requireValid("OrderCreated", 1))
                .isInstanceOf(InvalidEventException.class).hasMessageContaining("type");
        assertThatThrownBy(() -> new EventEnvelope<>(UUID.randomUUID(), "OrderCreated", 1, Instant.now(), null)
                .requireValid("OrderCreated", 1))
                .isInstanceOf(InvalidEventException.class).hasMessageContaining("data");
    }

    /** Day 2 review: a newer schema than the consumer knows is rejected, not read with the old one. */
    @Test
    void versionNewerThanTheConsumerSupportsOrBelowOneIsInvalid() {
        assertThatThrownBy(() -> new EventEnvelope<>(UUID.randomUUID(), "OrderCreated", 2, Instant.now(), "x")
                .requireValid("OrderCreated", 1))
                .isInstanceOf(InvalidEventException.class).hasMessageContaining("unsupported OrderCreated version 2");
        assertThatThrownBy(() -> new EventEnvelope<>(UUID.randomUUID(), "OrderCreated", 0, Instant.now(), "x")
                .requireValid("OrderCreated", 1))
                .isInstanceOf(InvalidEventException.class).hasMessageContaining("version 0");
    }

    @Test
    void olderVersionsStillSupportedPass() {
        EventEnvelope<String> v1 = new EventEnvelope<>(UUID.randomUUID(), "OrderCreated", 1, Instant.now(), "x");

        assertThat(v1.requireValid("OrderCreated", 2)).isSameAs(v1); // a consumer that reads 1..2 accepts version 1
    }
}
