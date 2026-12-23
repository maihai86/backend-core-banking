package com.cbpoc.eod;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import com.cbpoc.eod.application.EodService;
import com.cbpoc.eod.infrastructure.persistence.EodRepository;
import com.cbpoc.platform.testsupport.PostgresContainers;
import com.zaxxer.hikari.HikariDataSource;
import liquibase.integration.spring.SpringLiquibase;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** One scenario in its own new database. The service connects as eod_svc, so a missing GRANT fails the test. */
final class World implements AutoCloseable {

    static final Clock CLOCK = Clock.fixed(Instant.parse("2028-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final PostgreSQLContainer POSTGRES = PostgresContainers.newPostgres();
    private static final AtomicInteger COUNT = new AtomicInteger();

    final FakeLedger ledger;
    final EodRepository repo;
    final JdbcTemplate jdbc;
    final EodService eod;
    private final TransactionTemplate tx;
    private final HikariDataSource pool = new HikariDataSource();

    World(LocalDate firstDay) throws Exception {
        if (COUNT.get() == 0) {
            POSTGRES.start();
            create("migrated");
            var liquibase = new SpringLiquibase();
            liquibase.setDataSource(admin(url("migrated")));
            liquibase.setChangeLog("classpath:db/changelog/db.changelog-root.xml");
            liquibase.setResourceLoader(new DefaultResourceLoader());
            liquibase.afterPropertiesSet();
        }
        String name = "eod_" + COUNT.incrementAndGet();
        create(name + " TEMPLATE migrated");
        pool.setJdbcUrl(url(name));
        pool.setUsername("eod_svc");
        pool.setPassword("eod_svc");
        pool.setMaximumPoolSize(3);
        jdbc = new JdbcTemplate(pool);
        tx = new TransactionTemplate(new JdbcTransactionManager(pool));
        repo = new EodRepository(jdbc);
        ledger = new FakeLedger(firstDay);
        eod = serviceWithRate(500);
    }

    EodService serviceWithRate(int bps) {
        return new EodService(ledger, repo, tx, CLOCK, bps);
    }

    long posted(String account, LocalDate day) {
        return jdbc.queryForObject("SELECT posted_amount FROM accrual_runs WHERE account_code = ? AND business_date = ?",
                Long.class, "2101:CASA:" + account, day);
    }

    private static void create(String database) {
        new JdbcTemplate(admin(POSTGRES.getJdbcUrl())).execute("CREATE DATABASE " + database);
    }

    private static String url(String database) {
        return "jdbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432), database);
    }

    private static DriverManagerDataSource admin(String url) {
        return new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @Override
    public void close() {
        pool.close();
    }
}
