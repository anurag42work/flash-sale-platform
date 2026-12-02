package com.flashsale.common.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.BackOffExecution;

/** Incident 008: a busy connection pool is retried for minutes, everything else keeps the 3-attempt default. */
class KafkaErrorHandlingTest {

    @Test
    void busyPoolIsRetriedEveryTwoSecondsForFiveMinutes() {
        // How it reaches the error handler: listener exception -> Spring's DB exception -> Hikari's timeout.
        Exception exception = new RuntimeException("Listener failed", new DataAccessResourceFailureException(
                "Could not open JDBC Connection", new SQLTransientConnectionException("Connection is not available")));

        BackOff backOff = KafkaErrorHandling.backOffFor(exception);

        assertThat(backOff).isNotNull();
        BackOffExecution execution = backOff.start();
        int retries = 0;
        long waitedMillis = 0;
        for (long next = execution.nextBackOff(); next != BackOffExecution.STOP; next = execution.nextBackOff()) {
            assertThat(next).isEqualTo(2_000);
            retries++;
            waitedMillis += next;
        }
        assertThat(retries).isEqualTo(150);
        assertThat(waitedMillis).isEqualTo(5 * 60 * 1000);
    }

    @Test
    void otherFailuresUseTheDefaultBackOff() {
        assertThat(KafkaErrorHandling.backOffFor(new IllegalStateException("payment-service bug"))).isNull();
        assertThat(KafkaErrorHandling.backOffFor(new DataAccessResourceFailureException("database down"))).isNull();
    }
}
