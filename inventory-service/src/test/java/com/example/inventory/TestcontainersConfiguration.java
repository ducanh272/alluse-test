package com.example.inventory;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Starts real Postgres and Kafka containers for tests. {@code @ServiceConnection} points the
 * datasource and Kafka properties at them, so tests don't need docker-compose to be running.
 * The image versions match docker-compose.yml.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    // Spring owns the container's lifecycle: Spring Boot stops it, and the bean is closed
    // when the test context shuts down. The IDE's "resource leak" warning is a false positive
    // because it can't see that withDatabaseName() returns the same container.
    @Bean
    @ServiceConnection
    @SuppressWarnings("resource")
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("inventory");
    }

    @Bean
    @ServiceConnection
    KafkaContainer kafkaContainer() {
        return new KafkaContainer("apache/kafka:4.4.0");
    }
}
