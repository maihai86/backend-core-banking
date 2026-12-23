package com.cbpoc.ledger.application;

import org.postgresql.util.PSQLException;

import java.sql.SQLException;
import java.util.Optional;

/** Reads SQLState / constraint name from any wrapping (Spring DataAccessException, jOOQ DataAccessException). */
final class SqlErrors {

    static final String UNIQUE_VIOLATION = "23505";
    static final String FOREIGN_KEY_VIOLATION = "23503";
    static final String NUMERIC_OUT_OF_RANGE = "22003";

    private SqlErrors() {
    }

    static Optional<String> sqlState(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof SQLException s && s.getSQLState() != null) {
                return Optional.of(s.getSQLState());
            }
        }
        return Optional.empty();
    }

    static Optional<String> constraint(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof PSQLException p && p.getServerErrorMessage() != null) {
                return Optional.ofNullable(p.getServerErrorMessage().getConstraint());
            }
        }
        return Optional.empty();
    }
}
