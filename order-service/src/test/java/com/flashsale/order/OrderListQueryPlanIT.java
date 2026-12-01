package com.flashsale.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Incident 007: the order list must not read the whole orders table. Asserts on Postgres' query PLAN, not on time:
 * with the same data and statistics the plan is the same on every machine, a time limit would be flaky.
 *
 * <p>The two statements are what Spring Data/Hibernate run for {@code findByUserIdOrderByCreatedAtDesc(userId,
 * PageRequest.of(0, 20))}: the page query and its count query, copied from Hibernate's logged SQL (2026-12-01) with
 * the parameters filled in. The third statement of the request (items of the page, incident 006) looks up by primary
 * key and needs no new index.
 */
@Import(TestcontainersConfiguration.class)
@DirtiesContext
@SpringBootTest
class OrderListQueryPlanIT {

    private static final int USERS = 500;
    private static final int ORDERS = 50_000; // 100 per user

    private static final String PAGE = """
            select o1_0.id, o1_0.created_at, o1_0.failure_reason, o1_0.status, o1_0.total_amount, o1_0.updated_at,
                   o1_0.user_id
            from orders o1_0
            where o1_0.user_id = '%s'
            order by o1_0.created_at desc
            fetch first 20 rows only""";

    private static final String COUNT = "select count(o1_0.id) from orders o1_0 where o1_0.user_id = '%s'";

    @Autowired
    JdbcClient jdbc;

    /** Marks this run's rows, so they can be deleted again (the Postgres container is reused between runs). */
    private final String run = UUID.randomUUID().toString();

    @BeforeEach
    void manyUsersWithManyOrders() {
        jdbc.sql("""
                insert into orders (id, user_id, status, total_amount, created_at, updated_at)
                select gen_random_uuid(), md5(:run || (g % :users))::uuid, 'CONFIRMED', 10.00,
                       now() - g * interval '1 second', now()
                from generate_series(1, :orders) g""")
                .param("run", run).param("users", USERS).param("orders", ORDERS)
                .update();
        // Fresh statistics, as autovacuum would have on a real database: the planner chooses by them.
        jdbc.sql("analyze orders").update();
    }

    @AfterEach
    void deleteThisRunsOrders() {
        jdbc.sql("delete from orders where user_id in (select md5(:run || n)::uuid from generate_series(0, :max) n)")
                .param("run", run).param("max", USERS - 1)
                .update();
        jdbc.sql("analyze orders").update();
    }

    @Test
    void thePageQueryDoesNotScanTheWholeTable() {
        String plan = explain(PAGE);
        assertThat(plan).doesNotContain("Seq Scan on orders");
    }

    @Test
    void theCountQueryDoesNotScanTheWholeTable() {
        String plan = explain(COUNT);
        assertThat(plan).doesNotContain("Seq Scan on orders");
    }

    private String explain(String sqlTemplate) {
        String user = jdbc.sql("select md5(:run || 0)::uuid::text").param("run", run).query(String.class).single();
        List<String> lines = jdbc.sql("explain " + sqlTemplate.formatted(user)).query(String.class).list();
        String plan = String.join("\n", lines);
        System.out.printf("%n=== INCIDENT 007: plan with %d orders ===%n%s%n%n", ORDERS, plan);
        return plan;
    }
}
