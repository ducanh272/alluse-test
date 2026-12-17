package com.example.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaAdmin;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class InventoryServiceApplicationTests {

    @Autowired
    DataSource dataSource;

    @Autowired
    KafkaAdmin kafkaAdmin;

    @Test
    void contextLoads() {
        // Starting the context runs Flyway and Hibernate schema validation against Postgres.
    }

    @Test
    void connectsToPostgres() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            assertThat(connection.getMetaData().getDatabaseProductName()).isEqualTo("PostgreSQL");
        }
    }

    @Test
    void connectsToKafka() {
        assertThat(kafkaAdmin.clusterId()).isNotBlank();
    }
}
