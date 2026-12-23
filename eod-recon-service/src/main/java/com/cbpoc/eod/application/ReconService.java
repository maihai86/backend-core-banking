package com.cbpoc.eod.application;

import java.time.Clock;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.cbpoc.eod.domain.RailOrder;
import com.cbpoc.eod.domain.RailOrder.Status;
import com.cbpoc.eod.domain.StatementLine;
import com.cbpoc.eod.domain.StatementLine.Direction;
import com.cbpoc.eod.domain.SuspenseEntry;
import com.cbpoc.eod.domain.Verdict;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository.Break;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository.Key;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository.StoredLine;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Layer 2 of 04: the bank's statement against our orders. Books are never adjusted to fit. The only entries made here
 * without a person move money nobody claims into suspense (E9), and back out when its order turns up after all.
 */
@Service
public class ReconService {

    private static final Logger log = LoggerFactory.getLogger(ReconService.class);
    private static final Pattern REF = Pattern.compile("[\\x21-\\x7E]{1,128}");

    private final ReconRepository repo;
    private final Payments payments;
    private final Ledger ledger;
    private final Clock clock;
    private final String knownSource;
    private final int lookbackDays;
    private final int graceDays;

    public ReconService(ReconRepository repo, Payments payments, Ledger ledger, MeterRegistry metrics, Clock clock,
                        @Value("${cbpoc.recon.source}") String knownSource,
                        @Value("${cbpoc.recon.lookback-days}") int lookbackDays,
                        @Value("${cbpoc.recon.grace-days}") int graceDays) {
        this.repo = repo;
        this.payments = payments;
        this.ledger = ledger;
        this.clock = clock;
        this.knownSource = knownSource;
        this.lookbackDays = lookbackDays;
        this.graceDays = graceDays;
        for (String status : List.of("OPEN", "PARKED")) {
            Gauge.builder("recon.breaks", repo, r -> r.count(status)).tag("status", status)
                    .description("breaks nobody has resolved yet").register(metrics);
        }
    }

    /** Safe to repeat: the same statement again re-evaluates whatever is still open. */
    public List<Break> reconcile(String source, LocalDate date, List<StatementLine> lines, String receivedFrom) {
        validate(source, date, lines);
        return repo.exclusively(() -> {
            if (!repo.saveStatement(source, date, lines, receivedFrom)) {
                throw new EodException("STATEMENT_CHANGED", "another statement of " + source + " for " + date
                        + " has already been processed");
            }
            // First finish what an interrupted run began: a break that looks OPEN may already be parked in the ledger.
            park(source);
            compareLines(source);
            findMissingAtTheBank(source, date);
            park(source);
            return repo.unresolved();
        });
    }

    private void compareLines(String source) {
        List<StoredLine> lines = repo.unmatchedLines(source);
        var orders = lookup(source, lines.stream().map(l -> l.line().ref()).toList());
        for (StoredLine stored : lines) {
            StatementLine line = stored.line();
            Key key = new Key(source, line.direction(), line.ref());
            if (stored.repeated()) {
                repo.open(key, "DUPLICATE", line.amount(), line.currency(), line.valueDate(),
                        "the reference is on the statement more than once");
                continue;
            }
            RailOrder order = orders.get(key);
            Verdict verdict = Verdict.of(line, order);
            if (verdict == Verdict.WAITING) {
                continue;
            }
            if (verdict != Verdict.MISSING_INTERNAL && repo.wasReleased(key)) {
                // Suspense money was already given to a customer, then the order arrived and credited it again.
                repo.open(key, "PAID_TWICE", line.amount(), line.currency(), line.valueDate(),
                        "released from suspense and also credited by payment " + order.paymentId());
                log.error("RECON BREAK: {} was paid out twice", key);
                continue;
            }
            if (!resolveOthers(key, verdict.name())) {
                continue;                                // keep the line open, so that PAID_TWICE can still be found
            }
            if (verdict == Verdict.MATCHED) {
                repo.matched(stored.id());
            } else {
                repo.open(key, verdict.name(), line.amount(), line.currency(), line.valueDate(), order == null
                        ? "no payment has this reference" : "payment %s is %s with %d %s".formatted(order.paymentId(),
                        order.status(), order.amount(), order.currency()));
            }
        }
    }

    /** The first days are only "waiting for the file": cut-off times of the two sides differ. */
    private void findMissingAtTheBank(String source, LocalDate date) {
        var known = repo.openMissingExternal(source);
        var now = lookup(source, known.stream().map(Key::ref).toList());
        for (Key key : known) {
            RailOrder order = now.get(key);
            if (order != null && !order.status().expectsStatementLine()) {
                resolveOthers(key, "");                  // reversed in the meantime: nothing is missing any more
            }
        }
        var orders = payments.byValueDate(source, date.minusDays(lookbackDays), date.minusDays(graceDays));
        for (RailOrder order : orders) {
            Key key = new Key(source, order.direction(), order.ref());
            if (order.status().expectsStatementLine() && !repo.hasLine(key)) {
                repo.open(key, "MISSING_EXTERNAL", order.amount(), order.currency(), order.valueDate(),
                        "payment %s is %s but on no statement".formatted(order.paymentId(), order.status()));
            }
        }
    }

    /** Breaks of this movement with another explanation than the current one are over. False: one could not be ended. */
    private boolean resolveOthers(Key key, String currentType) {
        boolean all = true;
        for (Break b : repo.unresolvedOf(key)) {
            if (b.type().equals(currentType) || b.type().equals("DUPLICATE")) {
                continue;
            }
            if (repo.hasApprovedAction(b.id())) {
                all = false;                             // a release may already be in the ledger, let it finish first
                continue;
            }
            if (b.status().equals("PARKED")) {
                ledger.reverseOrder(b.parkEntryId(), SuspenseEntry.unparkId(b.id()), SuspenseEntry.orderRef(b.id()));
            }
            repo.resolve(b.id(), null, b.status().equals("PARKED") ? "order arrived later, taken out of suspense"
                    : "no longer true at a later reconciliation");
        }
        return all;
    }

    private void park(String source) {
        for (Break b : repo.toPark(source)) {
            repo.parked(b.id(), ledger.post(SuspenseEntry.park(b.id(), b.amount(), b.valueDate())));
            log.warn("{} {} of {} parked in suspense, break {}", b.amount(), b.currency(), b.ref(), b.id());
        }
    }

    /** Orders that count as an answer for a reference. */
    private Map<Key, RailOrder> lookup(String source, List<String> refs) {
        var found = new HashMap<Key, RailOrder>();
        if (!refs.isEmpty()) {
            payments.byRefs(source, new HashSet<>(refs))
                    .forEach(o -> found.put(new Key(source, o.direction(), o.ref()), o));
        }
        return found;
    }

    /** True when the order exists after all, so the money must not be released from suspense by hand. */
    boolean orderHasArrived(Break b) {
        RailOrder order = lookup(b.source(), List.of(b.ref())).get(new Key(b.source(), b.direction(), b.ref()));
        return order != null && order.status() != Status.REJECTED;
    }

    private void validate(String source, LocalDate date, List<StatementLine> lines) {
        if (!knownSource.equals(source) || date == null || lines == null
                || date.isAfter(LocalDate.now(clock.withZone(EodService.BANK_ZONE)))) {
            throw new EodException("INVALID_REQUEST", "a known source, a past or present statementDate and lines are "
                    + "required");
        }
        for (StatementLine l : lines) {
            if (l == null || l.ref() == null || !REF.matcher(l.ref()).matches() || l.direction() == null
                    || l.amount() <= 0 || !"VND".equals(l.currency()) || l.valueDate() == null
                    || l.valueDate().isAfter(date)) {
                throw new EodException("INVALID_REQUEST", "invalid statement line: " + l);
            }
        }
    }
}
