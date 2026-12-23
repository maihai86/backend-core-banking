package com.cbpoc.platform.testsupport;

import java.time.Duration;

import org.testcontainers.postgresql.PostgreSQLContainer;

/** Single place that pins the Postgres image used by every test in the POC (same as docker/compose.yml). */
public final class PostgresContainers {

    public static final String IMAGE = "postgres:18-alpine";

    /** initdb + restart takes ~50 s on Docker Desktop for Windows; the 60 s default leaves no margin. */
    static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(3);

    private PostgresContainers() {
    }

    public static PostgreSQLContainer newPostgres() {
        return new PostgreSQLContainer(IMAGE).withStartupTimeout(STARTUP_TIMEOUT);
    }
}
