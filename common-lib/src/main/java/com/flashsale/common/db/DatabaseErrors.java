package com.flashsale.common.db;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Set;

/**
 * Recognises "the database is temporarily unreachable" in an exception's cause chain, so the services can answer
 * 503 + Retry-After instead of 500 (incidents 008 and 017). Plain JDK types only: no Spring, Hikari or driver classes.
 *
 * <p>The same failure arrives wrapped differently depending on where it hits (CannotCreateTransactionException,
 * JpaSystemException, DataAccessResourceFailureException, ...), so the check walks the whole cause chain and looks
 * at the JDBC exception at its root, not at the wrapper types.
 */
public final class DatabaseErrors {

    /**
     * Postgres "operator intervention" codes that end a session: admin_shutdown (restart / pg_terminate_backend),
     * crash_shutdown, cannot_connect_now (server starting up or shutting down).
     */
    private static final Set<String> SERVER_ENDED_SESSION = Set.of("57P01", "57P02", "57P03");

    /** Hikari's text for a pooled connection that is already closed. Pinned by order-service DatabaseConnectionLostIT. */
    static final String HIKARI_CONNECTION_CLOSED = "Connection is closed";

    private DatabaseErrors() {
    }

    /**
     * Incident 008: every connection was busy and Hikari gave up after its connection-timeout. The database is fine;
     * the service is overloaded.
     */
    public static boolean poolTimedOut(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLTransientConnectionException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Incident 017: the connection died under a running request (database restarting, network cut). Recognised by
     * <ul>
     *   <li>SQLState class {@code 08} (connection exception), e.g. 08006 "An I/O error occurred while sending to the
     *       backend";</li>
     *   <li>SQLState 57P01-57P03 (the server ended the session);</li>
     *   <li>Hikari's "Connection is closed", which has NO SQLState. Measured: when the connection dies inside a
     *       transaction, the rollback fails on it and that error replaces the first one, so this is often all that
     *       is left.</li>
     * </ul>
     * Any other SQL error (constraint violation, syntax, ...) is not a lost connection: it stays a 500.
     */
    public static boolean connectionLost(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && (state.startsWith("08") || SERVER_ENDED_SESSION.contains(state))) {
                    return true;
                }
                if (state == null && HIKARI_CONNECTION_CLOSED.equals(sql.getMessage())) {
                    return true;
                }
            }
        }
        return false;
    }
}
