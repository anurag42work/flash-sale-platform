package com.flashsale.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Incident 017 (failure drill 5, Postgres restarted under load): the two ways a database connection died under a
 * running request, reproduced against a real Postgres + Hikari, to read what each one really carries (SQLState,
 * message, cause chain) instead of guessing. The fix recognises a lost connection by exactly these facts, so they
 * are pinned here: if a driver or Hikari upgrade changes them, this test says so.
 * <ul>
 *   <li>"Connection is closed": a pooled connection that was already closed is used again (drill 5: 3 of 4).</li>
 *   <li>"FATAL: terminating connection due to administrator command": the server ends the session, as Postgres
 *       does to every session when it shuts down (drill 5: 1 of 4). pg_terminate_backend sends the same signal.</li>
 * </ul>
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class DatabaseConnectionLostIT {

    @Autowired
    DataSource dataSource;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void connectionUsedAfterItWasClosed() throws Exception {
        Connection connection = dataSource.getConnection();
        connection.close();

        SQLException e = catchThrowableOfType(SQLException.class, connection::createStatement);
        print("connection used after close", e);

        // Measured: Hikari's closed proxy throws a plain SQLException WITHOUT an SQLState. So this case can only be
        // recognised by its message; this test fails if a Hikari upgrade changes the text.
        assertThat(e.getMessage()).isEqualTo("Connection is closed");
        assertThat(e.getSQLState()).isNull();
    }

    @Test
    void sessionTerminatedByTheServer() throws Exception {
        SQLException e;
        try (Connection victim = dataSource.getConnection(); Connection admin = dataSource.getConnection()) {
            int pid = backendPid(victim);
            try (Statement terminate = admin.createStatement()) {
                terminate.execute("SELECT pg_terminate_backend(" + pid + ")");
            }
            e = catchThrowableOfType(SQLException.class, () -> {
                try (Statement statement = victim.createStatement()) {
                    statement.execute("SELECT 1");
                }
            });
        }
        print("session terminated by the server", e);

        // Measured, and it depends on timing: Postgres sends "FATAL: terminating connection due to administrator
        // command" and closes the socket. If the driver reads that message first, it reports 57P01 (admin_shutdown;
        // GitHub runner, and drill 5 on the VM). If its next send hits the closed socket first, it reports an I/O
        // error, 08006 (class 08 = connection exception; the laptop, Docker Desktop on Windows). Both are real and
        // both mean "connection lost"; the fix handles both.
        assertThat(e.getSQLState()).isIn("57P01", "08006");
    }

    /**
     * The drill's case end to end: the session dies inside a transaction. The query fails, Hikari marks the
     * connection broken, the rollback then fails on it, and the rollback error replaces the first one (Spring logs
     * "Application exception overridden by rollback exception"). The chain the handler sees is printed.
     */
    @Test
    void sessionTerminatedInsideATransaction() {
        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(status -> {
            Integer pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            terminate(pid);
            jdbc.queryForObject("SELECT 1", Integer.class);
        }));

        System.out.printf("%n=== INCIDENT 017 (session terminated inside a transaction), cause chain:%n");
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            System.out.printf("    %s: %s%s%n", t.getClass().getName(), t.getMessage(),
                    t instanceof SQLException sql ? " [SQLState " + sql.getSQLState() + "]" : "");
            for (Throwable s : t.getSuppressed()) {
                System.out.printf("      suppressed %s: %s%n", s.getClass().getName(), s.getMessage());
            }
        }
        System.out.printf("===%n%n");

        // Measured, and identical to drill 5's log: the first error (08006) is gone (not even suppressed); what is
        // left is the rollback's "Connection is closed" without an SQLState.
        assertThat(thrown).isInstanceOf(JpaSystemException.class)
                .hasMessage("Unable to rollback against JDBC Connection")
                .rootCause().isExactlyInstanceOf(SQLException.class).hasMessage("Connection is closed");
        assertThat(((SQLException) rootCause(thrown)).getSQLState()).isNull();
    }

    private static Throwable rootCause(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    private void terminate(int pid) {
        try (Connection admin = dataSource.getConnection(); Statement statement = admin.createStatement()) {
            statement.execute("SELECT pg_terminate_backend(" + pid + ")");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int backendPid(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void print(String what, SQLException e) {
        System.out.printf("%n=== INCIDENT 017 (%s): %s, SQLState %s, message \"%s\" ===%n%n", what,
                e.getClass().getName(), e.getSQLState(), e.getMessage());
    }
}
