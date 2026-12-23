package com.cbpoc.ledger.application;

import com.cbpoc.ledger.domain.ValueDateMovement;
import com.cbpoc.ledger.infrastructure.persistence.BusinessDayRepository;
import com.cbpoc.ledger.infrastructure.persistence.DayGate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;

/** Life of a booking day: OPEN -> CLOSING (cut-off) -> CLOSED (self-check passed, snapshot written). */
@Service
public class BusinessDayService {

    public sealed interface Result {
        /** The day has the requested state, now or since an earlier call. */
        record Done() implements Result {
        }

        /** nextDay is the day that really follows, which may differ from the one asked for in a repeated call. */
        record CutOff(LocalDate nextDay) implements Result {
        }

        record Refused(String reason) implements Result {
        }

        record CheckFailed(List<String> problems) implements Result {
        }
    }

    public static class DayNotClosedException extends RuntimeException {
        DayNotClosedException(LocalDate day) {
            super(day + " is not CLOSED, its postings can still change");
        }
    }

    private final BusinessDayRepository days;
    private final DayGate dayGate;
    private final TransactionTemplate tx;
    private final TransactionTemplate snapshotTx;

    public BusinessDayService(BusinessDayRepository days, DayGate dayGate, PlatformTransactionManager transactions) {
        this.days = days;
        this.dayGate = dayGate;
        this.tx = new TransactionTemplate(transactions);
        this.snapshotTx = new TransactionTemplate(transactions);
        this.snapshotTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /** After this returns no posting can be booked on the day any more; posting goes on, booked on nextDay. */
    public Result cutOff(LocalDate day, LocalDate nextDay) {
        if (!nextDay.isAfter(day)) {
            return new Result.Refused("nextDay must be after " + day);
        }
        return tx.execute(status -> {
            days.enterExclusive();
            if (days.move(day, "OPEN", "CLOSING")) {
                days.open(nextDay);
                return new Result.CutOff(nextDay);
            }
            return days.status(day).isPresent() ? new Result.CutOff(days.dayAfter(day))
                    : new Result.Refused(day + " is not a business day of the ledger; the open day is "
                            + dayGate.openDay().map(LocalDate::toString).orElse("missing"));
        });
    }

    /** Check, snapshot and CLOSED commit together, so a CLOSED day always has a snapshot that passed the check. */
    public Result close(LocalDate day) {
        return snapshotTx.execute(status -> {
            String current = days.status(day).orElse("missing");
            if (current.equals("CLOSED")) {
                return new Result.Done();
            }
            if (!current.equals("CLOSING")) {
                return new Result.Refused(day + " is " + current + ", cut-off comes first");
            }
            var earlier = days.firstUnclosedBefore(day);
            if (earlier.isPresent()) {
                return new Result.Refused(earlier.get() + " must be closed first");
            }
            List<String> problems = days.selfCheck(day);
            if (!problems.isEmpty()) {
                return new Result.CheckFailed(problems);
            }
            days.writeSnapshots(day);
            days.move(day, "CLOSING", "CLOSED");
            return new Result.Done();
        });
    }

    /** Only for a CLOSED day: the answer is then the same for ever, which makes interest reproducible. */
    public List<ValueDateMovement> movements(LocalDate day, String accountPrefix, String afterCode,
                                             LocalDate afterValueDate, int limit) {
        if (!days.status(day).equals(java.util.Optional.of("CLOSED"))) {
            throw new DayNotClosedException(day);
        }
        return days.movements(day, accountPrefix, afterCode, afterValueDate, limit);
    }
}
