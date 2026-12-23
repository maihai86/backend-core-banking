package com.cbpoc.eod.infrastructure.persistence;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import com.cbpoc.eod.application.EodException;
import com.cbpoc.eod.domain.Accrual;
import com.cbpoc.eod.domain.Movement;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class EodRepository {

    private static final long RUN_LOCK_KEY = 7_340_200L;

    public record Run(LocalDate businessDate, LocalDate nextDate, int rateBps, String status, String lastError) {
    }

    /** openingUnits: carried over. units: earned in this run, of which backValueUnits belong to days of earlier runs. */
    public record Earned(String accountCode, BigInteger openingUnits, BigInteger units, BigInteger backValueUnits) {
    }

    public record ToPost(String accountCode, long amount) {
    }

    private final JdbcTemplate jdbc;

    public EodRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * One run at a time over all instances. A session lock instead of a RUNNING flag: the database releases it when the
     * process dies, so a crashed run never has to be unlocked by hand.
     */
    public <T> T exclusively(Supplier<T> work) {
        try (Connection lock = jdbc.getDataSource().getConnection(); var statement = lock.createStatement()) {
            try (var rs = statement.executeQuery("SELECT pg_try_advisory_lock(" + RUN_LOCK_KEY + ")")) {
                rs.next();
                if (!rs.getBoolean(1)) {
                    throw new EodException("ALREADY_RUNNING", "another EOD run is in progress");
                }
            }
            try {
                return work.get();
            } finally {
                statement.execute("SELECT pg_advisory_unlock(" + RUN_LOCK_KEY + ")");
            }
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("EOD lock", e);
        }
    }

    public boolean isHoliday(LocalDate day) {
        return exists("SELECT 1 FROM holidays WHERE day = ?", day);
    }

    public Optional<Run> find(LocalDate day) {
        return jdbc.query("SELECT * FROM eod_runs WHERE business_date = ?", (r, i) -> new Run(day,
                r.getObject("next_date", LocalDate.class), r.getInt("rate_bps"), r.getString("status"),
                r.getString("last_error")), day).stream().findFirst();
    }

    /** Keeps next_date and rate_bps of the first attempt. */
    public Run start(LocalDate day, LocalDate nextDate, int rateBps) {
        jdbc.update("""
                INSERT INTO eod_runs (business_date, next_date, rate_bps, status) VALUES (?, ?, ?, 'RUNNING')
                ON CONFLICT (business_date) DO UPDATE SET status = 'RUNNING', last_error = NULL
                """, day, nextDate, rateBps);
        return find(day).orElseThrow();
    }

    public void finish(LocalDate day, String status, String error) {
        jdbc.update("UPDATE eod_runs SET status = ?, last_error = ?, finished_at = now() WHERE business_date = ?",
                status, error, day);
    }

    public Optional<LocalDate> firstIncompleteBefore(LocalDate day) {
        return jdbc.queryForList("SELECT business_date FROM eod_runs WHERE business_date < ? AND status <> 'COMPLETED' "
                + "ORDER BY business_date LIMIT 1", LocalDate.class, day).stream().findFirst();
    }

    public boolean isDone(LocalDate day, String step) {
        return exists("SELECT 1 FROM eod_steps WHERE business_date = ? AND step = ?", day, step);
    }

    public void done(LocalDate day, String step) {
        jdbc.update("INSERT INTO eod_steps (business_date, step) VALUES (?, ?)", day, step);
    }

    /** The source is frozen, so a page loaded twice holds the same rows. */
    public void saveMovements(LocalDate day, List<Movement> page) {
        jdbc.batchUpdate("INSERT INTO movements (account_code, booking_date, value_date, net) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT DO NOTHING", page, page.size(), (ps, m) -> {
                    ps.setString(1, m.accountCode());
                    ps.setDate(2, Date.valueOf(day));
                    ps.setDate(3, Date.valueOf(m.valueDate()));
                    ps.setLong(4, m.net());
                });
    }

    /**
     * Balance x days x rate, summed per movement: every movement counts for each calendar day it was on the account.
     * This run covers the days after the previous run up to and including `day`. A movement booked today with an older
     * value date also counts for days of earlier runs; those runs stay as they are, the correction is part of this one.
     */
    public List<Earned> earned(LocalDate day, int rateBps) {
        return jdbc.query("""
                WITH p AS (SELECT ?::date AS day, ?::numeric AS rate,
                                  (SELECT max(business_date) FROM eod_runs WHERE business_date < ?) AS prev),
                days AS (
                  SELECT m.account_code, m.net,
                         -- no previous run: everything since the value date is new
                         greatest(p.day - greatest(m.value_date, coalesce(p.prev + 1, m.value_date)) + 1, 0) AS new_days,
                         CASE WHEN m.booking_date = p.day AND m.value_date <= p.prev
                              THEN p.prev - m.value_date + 1 ELSE 0 END AS back_days
                  FROM movements m CROSS JOIN p WHERE m.booking_date <= p.day
                )
                SELECT d.account_code,
                       coalesce((SELECT a.opening_units + a.units - a.capitalized::numeric * ? FROM accrual_runs a, p
                                 WHERE a.account_code = d.account_code AND a.business_date = p.prev), 0) AS opening,
                       sum(d.net::numeric * (d.new_days + d.back_days)) * p.rate AS units,
                       sum(d.net::numeric * d.back_days) * p.rate AS back_units
                FROM days d CROSS JOIN p
                GROUP BY d.account_code, p.rate
                ORDER BY d.account_code
                """, (r, i) -> new Earned(r.getString("account_code"), integer(r.getBigDecimal("opening")),
                integer(r.getBigDecimal("units")), integer(r.getBigDecimal("back_units"))),
                day, rateBps, day, Accrual.UNITS_PER_VND.longValueExact());
    }

    public void saveAccrual(LocalDate day, Earned e, Accrual a) {
        jdbc.update("""
                INSERT INTO accrual_runs (account_code, business_date, opening_units, units, back_value_units,
                                          posted_amount, capitalized) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """, e.accountCode(), day, new BigDecimal(a.openingUnits()), new BigDecimal(a.units()),
                new BigDecimal(e.backValueUnits()), a.posted(), a.capitalized());
    }

    public List<ToPost> unpostedAccruals(LocalDate day) {
        return toPost("posted_amount", "accrual_entry_id", day);
    }

    public List<ToPost> unpostedCapitalizations(LocalDate day) {
        return toPost("capitalized", "capital_entry_id", day);
    }

    public void accrualPosted(LocalDate day, String account, long entryId) {
        jdbc.update("UPDATE accrual_runs SET accrual_entry_id = ? WHERE business_date = ? AND account_code = ?",
                entryId, day, account);
    }

    public void capitalizationPosted(LocalDate day, String account, long entryId) {
        jdbc.update("UPDATE accrual_runs SET capital_entry_id = ? WHERE business_date = ? AND account_code = ?",
                entryId, day, account);
    }

    private List<ToPost> toPost(String amount, String entryId, LocalDate day) {
        // Positive first: a negative accrual needs the payable account to hold enough.
        return jdbc.query("SELECT account_code, %1$s FROM accrual_runs WHERE business_date = ? AND %1$s <> 0 AND %2$s IS NULL "
                .formatted(amount, entryId) + "ORDER BY %s < 0, account_code".formatted(amount),
                (r, i) -> new ToPost(r.getString(1), r.getLong(2)), day);
    }

    private boolean exists(String sql, Object... args) {
        return !jdbc.queryForList(sql, args).isEmpty();
    }

    private static BigInteger integer(BigDecimal value) {
        return value.toBigIntegerExact();
    }
}
