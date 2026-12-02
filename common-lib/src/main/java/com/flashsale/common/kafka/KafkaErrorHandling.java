package com.flashsale.common.kafka;

import com.flashsale.common.event.InvalidEventException;
import java.sql.SQLTransientConnectionException;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Shared consumer error policy (incident 004). Used by every service with a Kafka listener.
 *
 * <ul>
 *   <li>A failing record is tried {@value #ATTEMPTS} times: at once, after 1 s, after 2 s more. The partition waits
 *       meanwhile, so events of one order stay in order.</li>
 *   <li>Then it is published to {@code <topic>.DLT} (same key, same partition number) with headers describing the
 *       error and the original topic/partition/offset, and the consumer moves on. Nothing is lost:
 *       {@code scripts/dlt.sh} lists and replays.</li>
 *   <li>Bad data ({@link InvalidEventException} and whatever the caller adds, e.g. Jackson's parse exception) is never
 *       retried: retrying can't fix it and would only delay the healthy records behind it.</li>
 *   <li>A busy database (no free pool connection, incident 008) is retried every 2 s for up to 5 minutes: the record
 *       is fine, the service is only overloaded.</li>
 * </ul>
 */
public final class KafkaErrorHandling {

    public static final String DLT_SUFFIX = ".DLT";
    static final int ATTEMPTS = 3;
    static final long DB_BUSY_INTERVAL_MS = 2_000;
    /** 150 retries x 2 s = 5 minutes (plus up to 2 s per attempt waiting for a connection). */
    static final long DB_BUSY_MAX_RETRIES = 150;

    private KafkaErrorHandling() {
    }

    /**
     * @param template    used to publish to the DLT
     * @param notRetryable extra exception types that mean "bad data" in this service (checked along the cause chain)
     */
    @SafeVarargs
    public static DefaultErrorHandler deadLetterErrorHandler(KafkaOperations<?, ?> template,
            Class<? extends Exception>... notRetryable) {
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(ATTEMPTS - 1);
        backOff.setInitialInterval(1_000);
        backOff.setMultiplier(2.0);
        // Explicit destination: Spring Kafka 3.x defaults to "<topic>-dlt"; we name it ourselves and keep the partition.
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, exception) -> new TopicPartition(record.topic() + DLT_SUFFIX, record.partition()));
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(InvalidEventException.class);
        handler.addNotRetryableExceptions(notRetryable);
        // Database busy (incident 008): its own, longer back-off; null = the 3-attempt default above.
        handler.setBackOffFunction((record, exception) -> backOffFor(exception));
        // A record that first failed on a busy pool and then on something else starts over with the matching back-off.
        handler.setResetStateOnExceptionChange(true);
        return handler;
    }

    /**
     * Incident 008: Hikari gives up after 2 s when every connection is busy (SQLTransientConnectionException). With the
     * default 3 attempts a stock release or payment result would land on the DLT after ~9 s of a busy pool, although
     * nothing is wrong with the record. Instead: try again every 2 s for up to 5 minutes, then the DLT. The partition
     * waits meanwhile (order kept). Package-private for the test.
     */
    static BackOff backOffFor(Exception exception) {
        for (Throwable t = exception; t != null; t = t.getCause()) {
            if (t instanceof SQLTransientConnectionException) {
                return new FixedBackOff(DB_BUSY_INTERVAL_MS, DB_BUSY_MAX_RETRIES);
            }
        }
        return null;
    }

    /** The DLT for a topic. Same partition count, because the recoverer keeps the original partition number. */
    public static NewTopic deadLetterTopic(String topic, int partitions, int replicas) {
        return TopicBuilder.name(topic + DLT_SUFFIX).partitions(partitions).replicas(replicas).build();
    }
}
