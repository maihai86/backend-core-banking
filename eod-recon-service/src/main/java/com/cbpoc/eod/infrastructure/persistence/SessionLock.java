package com.cbpoc.eod.infrastructure.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Supplier;

import com.cbpoc.eod.application.EodException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * One holder at a time over all instances. A session lock instead of a RUNNING flag: the database releases it when the
 * process dies, so a crashed run never has to be unlocked by hand.
 */
final class SessionLock {

    static final long EOD = 7_340_200L;
    static final long RECON = 7_340_201L;

    private SessionLock() {
    }

    static <T> T hold(JdbcTemplate jdbc, long key, Supplier<T> work) {
        try (Connection lock = jdbc.getDataSource().getConnection(); var statement = lock.createStatement()) {
            try (var rs = statement.executeQuery("SELECT pg_try_advisory_lock(" + key + ")")) {
                rs.next();
                if (!rs.getBoolean(1)) {
                    throw new EodException("ALREADY_RUNNING", "another run is in progress, try again");
                }
            }
            try {
                return work.get();
            } finally {
                statement.execute("SELECT pg_advisory_unlock(" + key + ")");
            }
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("run lock", e);
        }
    }
}
