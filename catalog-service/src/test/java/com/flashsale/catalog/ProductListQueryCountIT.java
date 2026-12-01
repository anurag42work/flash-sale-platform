package com.flashsale.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManagerFactory;
import java.util.List;
import java.util.Map;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Incident 006, the product side: proves the product list has NO N+1. Product has no associations, so a page is the
 * page query + the count query, whatever the page size. Kept as a guard: an association added later (e.g. stock in
 * the list) must not silently add one query per product. Counted with Hibernate's statistics.
 */
@Import(TestcontainersConfiguration.class)
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class ProductListQueryCountIT {

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    EntityManagerFactory entityManagerFactory;

    @BeforeEach
    void fiftyProducts() {
        jdbc.update("""
                INSERT INTO products (sku, name, price)
                SELECT 'QC-' || g, 'Query count product ' || g, 9.99 FROM generate_series(1, 50) AS g
                ON CONFLICT (sku) DO NOTHING
                """);
        jdbc.update("""
                INSERT INTO inventory (product_id, available)
                SELECT id, 10 FROM products WHERE sku LIKE 'QC-%' ON CONFLICT (product_id) DO NOTHING
                """);
    }

    @Test
    void onePageOfProductsIsThePageQueryPlusTheCountQuery() {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        Map<?, ?> page = rest.getForObject("/api/products?size=50", Map.class);

        long statements = statistics.getPrepareStatementCount();
        System.out.printf("%n=== INCIDENT 006: GET /api/products?size=50 -> %d SQL statements (expected <= 2) ===%n%n",
                statements);
        assertThat((List<?>) page.get("content")).hasSize(50);
        assertThat(statements).isLessThanOrEqualTo(2);
    }
}
