package com.cbpoc.account;

import com.cbpoc.platform.testsupport.KafkaContainers;
import com.cbpoc.platform.testsupport.PostgresContainers;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The app connects as account_svc and Liquibase as the superuser, so a missing GRANT fails the test (same as ledger). */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    @Bean
    PostgreSQLContainer postgres() {
        return PostgresContainers.newPostgres();
    }

    @Bean
    KafkaContainer kafka() {
        return KafkaContainers.newKafka();
    }

    @Bean
    DynamicPropertyRegistrar infrastructureProperties(PostgreSQLContainer postgres, KafkaContainer kafka) {
        return properties -> {
            properties.add("spring.datasource.url", postgres::getJdbcUrl);
            properties.add("spring.datasource.username", () -> "account_svc");
            properties.add("spring.datasource.password", () -> "account_svc");
            properties.add("spring.liquibase.url", postgres::getJdbcUrl);
            properties.add("spring.liquibase.user", postgres::getUsername);
            properties.add("spring.liquibase.password", postgres::getPassword);
            properties.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        };
    }
}
