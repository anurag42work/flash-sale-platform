package com.flashsale.common.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;

/**
 * The chains below are the ones measured in order-service DatabaseConnectionLostIT and seen in failure drill 5,
 * with plain RuntimeExceptions standing in for the Spring/Hibernate wrappers (common-lib has neither).
 */
class DatabaseErrorsTest {

    @Test
    void poolTimeoutAnywhereInTheChainIsABusyPool() {
        Throwable chain = new RuntimeException("Could not open JPA EntityManager for transaction",
                new SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out"));

        assertThat(DatabaseErrors.poolTimedOut(chain)).isTrue();
        assertThat(DatabaseErrors.connectionLost(chain)).isFalse();
    }

    @Test
    void rollbackOnAClosedConnectionIsALostConnection() {
        // Measured (IT, drill 5): JpaSystemException -> TransactionException -> SQLException without SQLState.
        Throwable chain = new RuntimeException("Unable to rollback against JDBC Connection",
                new RuntimeException("Unable to rollback against JDBC Connection",
                        new SQLException("Connection is closed")));

        assertThat(DatabaseErrors.connectionLost(chain)).isTrue();
    }

    @Test
    void ioErrorToTheServerIsALostConnection() {
        assertThat(DatabaseErrors.connectionLost(wrapped(
                new SQLException("An I/O error occurred while sending to the backend.", "08006")))).isTrue();
        assertThat(DatabaseErrors.connectionLost(wrapped(
                new SQLException("Connection attempt failed.", "08001")))).isTrue();
    }

    @Test
    void sessionEndedByTheServerIsALostConnection() {
        for (String state : new String[] {"57P01", "57P02", "57P03"}) {
            assertThat(DatabaseErrors.connectionLost(wrapped(new SQLException("FATAL: ...", state))))
                    .as(state).isTrue();
        }
    }

    @Test
    void otherSqlErrorsAreNot() {
        assertThat(DatabaseErrors.connectionLost(wrapped(new SQLException("duplicate key value", "23505")))).isFalse();
        assertThat(DatabaseErrors.connectionLost(wrapped(new SQLException("syntax error", "42601")))).isFalse();
        assertThat(DatabaseErrors.connectionLost(wrapped(new SQLException("query canceled", "57014")))).isFalse();
        // The Hikari text only counts without an SQLState (a driver message that merely contains it does not).
        assertThat(DatabaseErrors.connectionLost(wrapped(new SQLException("Connection is closed", "42000")))).isFalse();
        assertThat(DatabaseErrors.connectionLost(new IllegalStateException("not SQL at all"))).isFalse();
        assertThat(DatabaseErrors.connectionLost(null)).isFalse();
    }

    private static Throwable wrapped(SQLException root) {
        return new RuntimeException("JDBC exception executing SQL", new RuntimeException("wrapper", root));
    }
}
