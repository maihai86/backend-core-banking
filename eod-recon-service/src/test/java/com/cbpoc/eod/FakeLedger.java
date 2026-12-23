package com.cbpoc.eod;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

import com.cbpoc.eod.application.EodException;
import com.cbpoc.eod.application.Ledger;
import com.cbpoc.eod.domain.LedgerEntry;
import com.cbpoc.eod.domain.Movement;

import static org.assertj.core.api.Assertions.assertThat;

/** In-memory ledger with the contract of the real one (MoneyFlowIT runs against that), pages of 2, faults on demand. */
class FakeLedger implements Ledger {

    record Booked(LocalDate bookingDate, String account, LocalDate valueDate, long net) {
    }

    private static final Comparator<Movement> ORDER =
            Comparator.comparing(Movement::accountCode).thenComparing(Movement::valueDate);

    LocalDate openDay;
    final TreeMap<LocalDate, String> days = new TreeMap<>();
    final List<Booked> booked = new ArrayList<>();
    final Map<UUID, LedgerEntry> entries = new LinkedHashMap<>();
    boolean selfCheckFails;
    String unknownAccount;
    int calls;
    /** Number of the call that fails, before the work or (responseLost) after it was done. */
    int failAt = -1;
    boolean responseLost;

    FakeLedger(LocalDate firstDay) {
        openDay = firstDay;
        days.put(firstDay, "OPEN");
    }

    void customer(String account, LocalDate valueDate, long net) {
        booked.add(new Booked(openDay, "2101:CASA:" + account, valueDate, net));
    }

    private <T> T call(Supplier<T> work) {
        boolean fail = calls++ == failAt;
        if (fail && !responseLost) {
            throw new IllegalStateException("ledger is down");
        }
        T result = work.get();
        if (fail) {
            throw new IllegalStateException("response lost");
        }
        return result;
    }

    @Override
    public LocalDate cutOff(LocalDate day, LocalDate nextDay) {
        return call(() -> {
            if (!days.containsKey(day)) {
                throw new EodException("LEDGER_REJECTED", "the open day is " + openDay);
            }
            if (day.equals(openDay)) {
                days.put(day, "CLOSING");
                days.put(nextDay, "OPEN");
                openDay = nextDay;
            }
            return days.higherKey(day);
        });
    }

    @Override
    public void close(LocalDate day) {
        call(() -> {
            if (selfCheckFails) {
                throw new EodException("LEDGER_SELF_CHECK_FAILED", "balances do not match");
            }
            return days.put(day, "CLOSED");
        });
    }

    @Override
    public List<Movement> movements(LocalDate day, String accountPrefix, Movement after) {
        return call(() -> {
            if (!"CLOSED".equals(days.get(day))) {
                throw new EodException("LEDGER_DAY_NOT_CLOSED", day.toString());
            }
            var net = new TreeMap<Movement, Long>(ORDER);
            booked.stream().filter(b -> b.bookingDate().equals(day) && b.account().startsWith(accountPrefix))
                    .forEach(b -> net.merge(new Movement(b.account(), b.valueDate(), 0), b.net(), Long::sum));
            return net.entrySet().stream()
                    .map(e -> new Movement(e.getKey().accountCode(), e.getKey().valueDate(), e.getValue()))
                    .filter(m -> after == null || ORDER.compare(m, after) > 0).limit(2).toList();
        });
    }

    @Override
    public void reverseOrder(long entryId, UUID transactionId, String orderRef) {
        call(() -> {
            var original = new ArrayList<>(entries.values()).get((int) entryId - 1);
            assertThat(original.orderRef()).isEqualTo(orderRef);
            var type = original.entryType().substring(0, original.entryType().lastIndexOf('_')) + "_REVERSE";
            return book(new LedgerEntry(transactionId, type, orderRef, original.valueDate(), original.lines().stream()
                    .map(l -> new LedgerEntry.Line(l.accountCode(), l.side().equals("DR") ? "CR" : "DR", l.amount(),
                            l.currency())).toList()));
        });
    }

    @Override
    public long post(LedgerEntry entry) {
        return call(() -> book(entry));
    }

    /** Refuses unknown accounts, a second SETTLE or REVERSE of an order, and both together, like post(). */
    private long book(LedgerEntry entry) {
            var earlier = entries.putIfAbsent(entry.transactionId(), entry);
            if (earlier != null && !earlier.equals(entry)) {
                throw new EodException("LEDGER_CONFLICT", "same transaction id, other content");
            }
            if (earlier == null && (entry.lines().stream().anyMatch(l -> l.accountCode().equals(unknownAccount))
                    || (entry.orderRef() != null && !entry.entryType().endsWith("_PARK") && entries.values().stream()
                    .filter(e -> entry.orderRef().equals(e.orderRef()) && !e.entryType().endsWith("_PARK")).count() > 1))) {
                entries.remove(entry.transactionId());
                throw new EodException("LEDGER_REJECTED", "unknown account or order already finished");
            }
            if (earlier == null) {
                for (var l : entry.lines()) {
                    // Liability accounts grow on the credit side; 5101 is not looked at.
                    booked.add(new Booked(openDay, l.accountCode(), entry.valueDate(),
                            l.side().equals("CR") ? l.amount() : -l.amount()));
                }
            }
            return new ArrayList<>(entries.keySet()).indexOf(entry.transactionId()) + 1L;
    }

    long balance(String account) {
        return booked.stream().filter(b -> b.account().equals(account)).mapToLong(Booked::net).sum();
    }
}
