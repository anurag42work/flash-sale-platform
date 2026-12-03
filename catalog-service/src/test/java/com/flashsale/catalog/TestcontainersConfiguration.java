package com.flashsale.catalog;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Real Postgres, Kafka and Redis for integration tests. @ServiceConnection points the datasource / Kafka clients /
 * Redis client at them. withReuse keeps the Postgres container between runs when ~/.testcontainers.properties has
 * testcontainers.reuse.enable=true (see README); otherwise a fresh one is started.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** One Kafka per test JVM, shared by every Spring test context (fits the 3 GB Docker limit). */
    public static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1")
            .withEnv("KAFKA_HEAP_OPTS", "-Xmx256m -Xms256m");

    /** One Redis per test JVM (product cache, incident 009), same version as compose.yml. Small: 32 MB max. */
    public static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4.12-alpine")
            .withCommand("redis-server", "--maxmemory", "32mb", "--save", "", "--appendonly", "no")
            .withExposedPorts(6379);

    @Bean
    @ServiceConnection
    PostgreSQLContainer<?> postgres() {
        return new PostgreSQLContainer<>("postgres:16.16-alpine")
                // Test data is throwaway: trade durability for speed and memory.
                .withCommand("postgres", "-c", "fsync=off", "-c", "shared_buffers=32MB")
                .withReuse(true);
    }

    // destroyMethod "": do not stop the shared broker when the first context closes.
    @Bean(destroyMethod = "")
    @ServiceConnection
    KafkaContainer kafka() {
        return KAFKA;
    }

    @Bean(destroyMethod = "")
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        return REDIS;
    }
}
