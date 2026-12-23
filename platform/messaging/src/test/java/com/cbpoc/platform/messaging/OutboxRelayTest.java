package com.cbpoc.platform.messaging;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.cbpoc.platform.testsupport.PostgresContainers;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.jooq.impl.DefaultConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class OutboxRelayTest {

    static final PostgreSQLContainer POSTGRES = PostgresContainers.newPostgres();
    static DSLContext dsl;
    static TransactionTemplate tx;

    final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);

    @BeforeAll
    static void start() throws Exception {
        POSTGRES.start();
        var ds = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        dsl = DSL.using(new DefaultConfiguration().set(SQLDialect.POSTGRES)
                .set(new DataSourceConnectionProvider(new TransactionAwareDataSourceProxy(ds))));
        dsl.execute(Files.readString(Path.of("src/main/resources/db/platform/messaging-tables.sql")));
    }

    @AfterAll
    static void stop() {
        POSTGRES.stop();
    }

    @BeforeEach
    void threeRows() {
        dsl.execute("DELETE FROM outbox");
        for (String k : List.of("k1", "k2", "k3")) {
            dsl.execute("INSERT INTO outbox (aggregate_id, topic, key, payload) VALUES (?, 't', ?, '{}'::jsonb)", k, k);
        }
    }

    @Test
    void publishesInIdOrderAndOnlyOnce() {
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.completedFuture(null));
        var relay = new OutboxRelay(dsl, tx, kafka);

        assertThat(relay.publishBatch()).isEqualTo(3);
        assertThat(relay.publishBatch()).isZero();

        InOrder order = inOrder(kafka);
        order.verify(kafka).send(eq("t"), eq("k1"), anyString());
        order.verify(kafka).send(eq("t"), eq("k2"), anyString());
        order.verify(kafka).send(eq("t"), eq("k3"), anyString());
    }

    @Test
    void failedSendStopsTheBatchAndIsRetriedLater() {
        when(kafka.send(eq("t"), eq("k1"), anyString())).thenReturn(CompletableFuture.completedFuture(null));
        when(kafka.send(eq("t"), eq("k2"), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(kafka.send(eq("t"), eq("k3"), anyString())).thenReturn(CompletableFuture.completedFuture(null));
        var relay = new OutboxRelay(dsl, tx, kafka);

        assertThat(relay.publishBatch()).isEqualTo(1);
        verify(kafka, never()).send(eq("t"), eq("k3"), anyString());

        assertThat(relay.publishBatch()).isEqualTo(2);
        assertThat(dsl.fetchValue("SELECT count(*) FROM outbox WHERE published_at IS NULL")).isEqualTo(0L);
    }

    @Test
    void onlyOneRelayIsActivePerDatabase() {
        var relay = new OutboxRelay(dsl, tx, kafka);
        var otherSession = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        new TransactionTemplate(new DataSourceTransactionManager(otherSession)).executeWithoutResult(status -> {
            DSL.using(new TransactionAwareDataSourceProxy(otherSession), SQLDialect.POSTGRES)
                    .fetch("SELECT pg_advisory_xact_lock(?)", OutboxRelay.RELAY_LOCK_KEY);
            assertThat(relay.publishBatch()).isZero();
        });
        verify(kafka, never()).send(anyString(), anyString(), anyString());
    }
}
