package com.cbpoc.eod.infrastructure.persistence;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import com.cbpoc.eod.domain.StatementLine;
import com.cbpoc.eod.domain.StatementLine.Direction;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
public class ReconRepository {

    public record Key(String source, Direction direction, String ref) {
    }

    /** repeated: an earlier line, of this or another statement, has the same reference. */
    public record StoredLine(long id, StatementLine line, boolean repeated) {
    }

    public record Break(long id, String source, Direction direction, String ref, String type, long amount,
                        String currency, LocalDate valueDate, String detail, String status, Long parkEntryId,
                        Long releaseEntryId, String resolution) {
    }

    public record Approval(long id, long breakId, String action, UUID creditorAccountId, String reason, String maker,
                           String checker, String status, String note) {
    }

    private static final String OF_KEY = " WHERE source = ? AND direction = ? AND ref = ? ";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public ReconRepository(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /** Statements and approvals exclude each other, so a release can never cross with the arrival of its order. */
    public <T> T exclusively(Supplier<T> work) {
        return SessionLock.hold(jdbc, SessionLock.RECON, work);
    }

    /** False when a different statement is stored for that day. */
    public boolean saveStatement(String source, LocalDate date, List<StatementLine> lines, String receivedFrom) {
        String checksum = sha256(lines.toString());
        return tx.execute(status -> {
            var id = jdbc.queryForList("INSERT INTO statements (source, statement_date, checksum, received_from) "
                    + "VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING id", Long.class, source, date, checksum,
                    receivedFrom);
            if (id.isEmpty()) {
                return checksum.equals(jdbc.queryForObject("SELECT checksum FROM statements WHERE source = ? "
                        + "AND statement_date = ?", String.class, source, date));
            }
            jdbc.batchUpdate("INSERT INTO statement_lines (statement_id, source, direction, ref, amount, currency, "
                    + "value_date) VALUES (?, ?, ?, ?, ?, ?, ?)", lines, 500, (ps, l) -> {
                        ps.setLong(1, id.getFirst());
                        ps.setString(2, source);
                        ps.setString(3, l.direction().name());
                        ps.setString(4, l.ref());
                        ps.setLong(5, l.amount());
                        ps.setString(6, l.currency());
                        ps.setDate(7, Date.valueOf(l.valueDate()));
                    });
            return true;
        });
    }

    public List<StoredLine> unmatchedLines(String source) {
        return jdbc.query("""
                SELECT l.*, EXISTS (SELECT 1 FROM statement_lines e WHERE e.source = l.source
                       AND e.direction = l.direction AND e.ref = l.ref AND e.id < l.id) AS repeated
                FROM statement_lines l WHERE l.source = ? AND NOT l.matched ORDER BY l.id
                """, (r, i) -> new StoredLine(r.getLong("id"), new StatementLine(r.getString("ref"),
                Direction.valueOf(r.getString("direction")), r.getLong("amount"), r.getString("currency"),
                r.getObject("value_date", LocalDate.class)), r.getBoolean("repeated")), source);
    }

    public void matched(long lineId) {
        jdbc.update("UPDATE statement_lines SET matched = TRUE WHERE id = ?", lineId);
    }

    public boolean hasLine(Key k) {
        return exists("SELECT 1 FROM statement_lines" + OF_KEY + "LIMIT 1", k.source(), k.direction().name(), k.ref());
    }

    /** Does nothing when the break is known, also when it has been resolved. */
    public void open(Key k, String type, long amount, String currency, LocalDate valueDate, String detail) {
        jdbc.update("""
                INSERT INTO recon_breaks (source, direction, ref, type, amount, currency, value_date, detail)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, k.source(), k.direction().name(), k.ref(), type, amount, currency, valueDate, detail);
    }

    public List<Break> unresolved() {
        return breaks("WHERE status <> 'RESOLVED' ORDER BY id");
    }

    public List<Break> unresolvedOf(Key k) {
        return breaks(OF_KEY + "AND status <> 'RESOLVED'", k.source(), k.direction().name(), k.ref());
    }

    public Optional<Break> findBreak(long id) {
        return breaks("WHERE id = ?", id).stream().findFirst();
    }

    /** Only money that came in: an outgoing transfer we do not know is a loss, and suspense cannot go negative. */
    public List<Break> toPark(String source) {
        return breaks("WHERE source = ? AND type = 'MISSING_INTERNAL' AND direction = 'IN' AND status = 'OPEN' "
                + "ORDER BY id", source);
    }

    public List<Key> openMissingExternal(String source) {
        return breaks("WHERE source = ? AND type = 'MISSING_EXTERNAL' AND status = 'OPEN'", source).stream()
                .map(b -> new Key(b.source(), b.direction(), b.ref())).toList();
    }

    public boolean wasReleased(Key k) {
        return exists("SELECT 1 FROM recon_breaks" + OF_KEY + "AND release_entry_id IS NOT NULL", k.source(),
                k.direction().name(), k.ref());
    }

    public void parked(long id, long entryId) {
        jdbc.update("UPDATE recon_breaks SET status = 'PARKED', park_entry_id = ? WHERE id = ? AND status = 'OPEN'",
                entryId, id);
    }

    public void resolve(long id, Long releaseEntryId, String resolution) {
        jdbc.update("UPDATE recon_breaks SET status = 'RESOLVED', release_entry_id = ?, resolution = ?, "
                + "resolved_at = now() WHERE id = ? AND status <> 'RESOLVED'", releaseEntryId, resolution, id);
    }

    public long count(String status) {
        return jdbc.queryForObject("SELECT count(*) FROM recon_breaks WHERE status = ?", Long.class, status);
    }

    public Approval propose(long breakId, String action, UUID creditor, String reason, String maker) {
        Long id = jdbc.queryForObject("INSERT INTO recon_approvals (break_id, action, creditor_account_id, reason, maker) "
                + "VALUES (?, ?, ?::uuid, ?, ?) RETURNING id", Long.class, breakId, action, creditor, reason, maker);
        return findApproval(id).orElseThrow();
    }

    public Optional<Approval> findApproval(long id) {
        return approvals("WHERE id = ?", id).stream().findFirst();
    }

    public List<Approval> pendingApprovals() {
        return approvals("WHERE status IN ('PENDING','APPROVED') ORDER BY id");
    }

    public boolean hasActiveApproval(long breakId) {
        return exists("SELECT 1 FROM recon_approvals WHERE break_id = ? AND status IN ('PENDING','APPROVED')", breakId);
    }

    public boolean hasApprovedAction(long breakId) {
        return exists("SELECT 1 FROM recon_approvals WHERE break_id = ? AND status = 'APPROVED'", breakId);
    }

    public void decide(long id, String status, String checker, String note) {
        jdbc.update("UPDATE recon_approvals SET status = ?, checker = ?, note = ?, decided_at = now() "
                + "WHERE id = ? AND status = 'PENDING'", status, checker, note, id);
    }

    public void executed(long id) {
        jdbc.update("UPDATE recon_approvals SET status = 'EXECUTED' WHERE id = ? AND status = 'APPROVED'", id);
    }

    public void refused(long id, String note) {
        jdbc.update("UPDATE recon_approvals SET status = 'REJECTED', note = ? WHERE id = ? AND status = 'APPROVED'",
                note, id);
    }

    private List<Approval> approvals(String where, Object... args) {
        return jdbc.query("SELECT * FROM recon_approvals " + where, (r, i) -> new Approval(r.getLong("id"),
                r.getLong("break_id"), r.getString("action"), r.getObject("creditor_account_id", UUID.class),
                r.getString("reason"), r.getString("maker"), r.getString("checker"), r.getString("status"),
                r.getString("note")), args);
    }

    private List<Break> breaks(String where, Object... args) {
        return jdbc.query("SELECT * FROM recon_breaks " + where, (r, i) -> toBreak(r), args);
    }

    private static Break toBreak(ResultSet r) throws SQLException {
        return new Break(r.getLong("id"), r.getString("source"), Direction.valueOf(r.getString("direction")),
                r.getString("ref"), r.getString("type"), r.getLong("amount"), r.getString("currency"),
                r.getObject("value_date", LocalDate.class), r.getString("detail"), r.getString("status"),
                r.getObject("park_entry_id", Long.class), r.getObject("release_entry_id", Long.class),
                r.getString("resolution"));
    }

    private boolean exists(String sql, Object... args) {
        return !jdbc.queryForList(sql, args).isEmpty();
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
