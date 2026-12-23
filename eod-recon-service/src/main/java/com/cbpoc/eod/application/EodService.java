package com.cbpoc.eod.application;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import com.cbpoc.eod.domain.Accrual;
import com.cbpoc.eod.domain.InterestEntry;
import com.cbpoc.eod.domain.Movement;
import com.cbpoc.eod.infrastructure.persistence.EodRepository;
import com.cbpoc.eod.infrastructure.persistence.EodRepository.Run;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * End of day (04). Steps run in order, each is safe to repeat, and a finished step is skipped. Posting is only stopped
 * for the moment of the cut-off; everything after it works on a set of postings that can no longer change.
 */
@Service
public class EodService {

    static final ZoneId BANK_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    static final String INTEREST_BEARING = "2101:CASA:";
    private static final Logger log = LoggerFactory.getLogger(EodService.class);

    private final Ledger ledger;
    private final EodRepository repo;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final int casaRateBps;

    public EodService(Ledger ledger, EodRepository repo, TransactionTemplate tx, Clock clock,
                      @Value("${cbpoc.eod.casa-rate-bps}") int casaRateBps) {
        this.ledger = ledger;
        this.repo = repo;
        this.tx = tx;
        this.clock = clock;
        this.casaRateBps = casaRateBps;
    }

    public Run run(LocalDate day) {
        if (day.isAfter(LocalDate.now(clock.withZone(BANK_ZONE)))) {
            throw new EodException("DAY_NOT_OVER", day + " is in the future");
        }
        return repo.exclusively(() -> {
            var known = repo.find(day);
            if (known.isPresent() && known.get().status().equals("COMPLETED")) {
                return known.get();
            }
            // Before the run is recorded, so a date the ledger does not know leaves nothing behind. It also comes before
            // the check for earlier days: customers' postings must not pile up on a day that is over.
            LocalDate next = known.isPresent() ? known.get().nextDate() : ledger.cutOff(day, nextBusinessDay(day));
            Run run = repo.start(day, next, casaRateBps);
            try {
                execute(run);
                repo.finish(day, "COMPLETED", null);
            } catch (RuntimeException e) {
                log.error("EOD {} stopped, run it again after fixing the cause", day, e);
                repo.finish(day, "FAILED", e.getMessage());
                throw e;
            }
            log.info("EOD {} completed, the open day is {}", day, run.nextDate());
            return repo.find(day).orElseThrow();
        });
    }

    private void execute(Run run) {
        LocalDate day = run.businessDate();
        repo.firstIncompleteBefore(day).ifPresent(earlier -> {
            throw new EodException("EARLIER_DAY_INCOMPLETE", "EOD of " + earlier + " must be completed first");
        });
        step(day, "CLOSE_DAY", () -> ledger.close(day));
        step(day, "LOAD_MOVEMENTS", () -> loadMovements(day));
        step(day, "CALCULATE_INTEREST", () -> tx.executeWithoutResult(status -> calculate(run)));
        step(day, "INTEREST_ACCRUAL", () -> repo.unpostedAccruals(day).forEach(p -> repo.accrualPosted(day,
                p.accountCode(), ledger.post(InterestEntry.accrual(p.accountCode(), day, p.amount())))));
        step(day, "CAPITALIZATION", () -> repo.unpostedCapitalizations(day).forEach(p -> repo.capitalizationPosted(day,
                p.accountCode(), ledger.post(InterestEntry.capitalization(p.accountCode(), day, p.amount())))));
    }

    private void step(LocalDate day, String step, Runnable work) {
        if (!repo.isDone(day, step)) {
            work.run();
            repo.done(day, step);
        }
    }

    private void loadMovements(LocalDate day) {
        List<Movement> page = ledger.movements(day, INTEREST_BEARING, null);
        while (!page.isEmpty()) {
            repo.saveMovements(day, page);
            page = ledger.movements(day, INTEREST_BEARING, page.getLast());
        }
    }

    private void calculate(Run run) {
        LocalDate day = run.businessDate();
        boolean capitalize = run.nextDate().getMonth() != day.getMonth();
        for (var e : repo.earned(day, run.rateBps())) {
            repo.saveAccrual(day, e, Accrual.of(e.openingUnits(), e.units(), capitalize));
        }
    }

    private LocalDate nextBusinessDay(LocalDate day) {
        LocalDate next = day.plusDays(1);
        while (next.getDayOfWeek() == DayOfWeek.SATURDAY || next.getDayOfWeek() == DayOfWeek.SUNDAY
                || repo.isHoliday(next)) {
            next = next.plusDays(1);
        }
        return next;
    }
}
