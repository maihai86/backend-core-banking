package com.cbpoc.ledger;

import com.cbpoc.platform.testsupport.PostgresContainers;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Mirrors application-local.yml: the app connects as ledger_svc (created by changeset 001, INSERT/SELECT only on the
 * journal) while Liquibase migrates as the container superuser. No @ServiceConnection: it would make the app connect
 * as the superuser and hide missing grants.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    public static final String APP_USER = "ledger_svc";

    @Bean
    PostgreSQLContainer postgres() {
        return PostgresContainers.newPostgres();
    }

    /** Business tests act as a caller with every ledger scope; LedgerSecurityTest covers who may do what. */
    @Bean
    MockMvcBuilderCustomizer authenticatedByDefault() {
        return builder -> builder.defaultRequest(get("/").with(jwt()
                .jwt(token -> token.claim("azp", "test-client"))
                .authorities(new SimpleGrantedAuthority("SCOPE_ledger:post"),
                        new SimpleGrantedAuthority("SCOPE_ledger:accounts"),
                        new SimpleGrantedAuthority("SCOPE_ledger:eod"))));
    }

    @Bean
    DynamicPropertyRegistrar ledgerDatabaseProperties(PostgreSQLContainer postgres) {
        return properties -> {
            properties.add("spring.datasource.url", postgres::getJdbcUrl);
            properties.add("spring.datasource.username", () -> APP_USER);
            properties.add("spring.datasource.password", () -> APP_USER);
            properties.add("spring.liquibase.url", postgres::getJdbcUrl);
            properties.add("spring.liquibase.user", postgres::getUsername);
            properties.add("spring.liquibase.password", postgres::getPassword);
        };
    }

    /**
     * Superuser access for tests that intentionally do privileged setup (raw journal writes, business-day changes,
     * pg_stat_activity). Not a bean, so the app's DataSource auto-configuration is untouched.
     */
    public static DataSource superuserDataSource(PostgreSQLContainer postgres) {
        return new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    public static JdbcTemplate superuserJdbc(PostgreSQLContainer postgres) {
        return new JdbcTemplate(superuserDataSource(postgres));
    }
}
