package com.cbpoc.ledger.application;

import com.cbpoc.ledger.domain.BalanceKey;
import com.cbpoc.ledger.domain.BucketedLine;
import com.cbpoc.ledger.domain.LedgerAccount;
import com.cbpoc.ledger.domain.OutcomeRules;
import com.cbpoc.ledger.domain.PostRequest;
import com.cbpoc.ledger.domain.PostRequestValidator;
import com.cbpoc.ledger.domain.PostResult;
import com.cbpoc.ledger.domain.PostingLine;
import com.cbpoc.ledger.domain.RequestHash;
import com.cbpoc.ledger.domain.Side;
import com.cbpoc.ledger.infrastructure.persistence.BalanceRepository;
import com.cbpoc.ledger.infrastructure.persistence.DayGate;
import com.cbpoc.ledger.infrastructure.persistence.ExistingEntry;
import com.cbpoc.ledger.infrastructure.persistence.JournalRepository;
import com.cbpoc.ledger.infrastructure.persistence.LedgerAccountRepository;
import com.cbpoc.ledger.infrastructure.persistence.PostingRepository;
import com.cbpoc.ledger.infrastructure.persistence.StoredEntry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** The only writer of journal_entries / postings / balances (principle D4). Algorithm = 01 "Ghi sổ: thuật toán post()". */
@Service
public class PostingService {

    static final int MAX_ATTEMPTS = 5;
    private static final Set<String> RETRYABLE_STATES = Set.of("40001", "40P01");

    private final LedgerAccountRepository accountRepo;
    private final JournalRepository journalRepo;
    private final BalanceRepository balanceRepo;
    private final PostingRepository postingRepo;
    private final DayGate dayGate;
    private final TransactionTemplate tx;
    private final Counter retries;

    public PostingService(LedgerAccountRepository accountRepo, JournalRepository journalRepo,
                          BalanceRepository balanceRepo, PostingRepository postingRepo, DayGate dayGate,
                          TransactionTemplate tx, MeterRegistry meterRegistry) {
        this.accountRepo = accountRepo;
        this.journalRepo = journalRepo;
        this.balanceRepo = balanceRepo;
        this.postingRepo = postingRepo;
        this.dayGate = dayGate;
        this.tx = tx;
        this.retries = Counter.builder("ledger.post.retries")
                .description("post() attempts retried after 40001/40P01 or no OPEN day")
                .register(meterRegistry);
    }

    public PostResult post(PostRequest req) {
        Map<String, LedgerAccount> snapshot = accountRepo.findByCodes(codesOf(req));
        Optional<String> problem = PostRequestValidator.validate(req, snapshot)
                .or(() -> req.reversesEntryId() == null ? Optional.empty() : reversalProblem(req));
        if (problem.isPresent()) {
            return new PostResult.Rejected(problem.get());
        }
        String hash = RequestHash.of(req);
        Optional<ExistingEntry> existing = journalRepo.findByTransactionId(req.transactionId());   // fast path
        if (existing.isPresent()) {
            return duplicateOrConflict(existing.get(), hash);
        }
        for (int attempt = 1; ; attempt++) {
            // A retry re-reads the accounts (step 6 throws RetrySignal when the snapshot's bucket_count / normal_side
            // no longer match the row read under the balance locks).
            Map<String, LedgerAccount> accounts = attempt == 1 ? snapshot : accountRepo.findByCodes(codesOf(req));
            try {
                return tx.execute(status -> postInTx(req, accounts, hash));
            } catch (InsufficientFundsSignal s) {
                return new PostResult.InsufficientFunds(s.accountCode());
            } catch (RejectSignal r) {
                return new PostResult.Rejected(r.getMessage());
            } catch (ArithmeticException overflow) {             // Math.addExact in the step 4 delta merge
                return new PostResult.Rejected("amount overflow");
            } catch (RuntimeException e) {                       // the transaction has been rolled back
                String state = SqlErrors.sqlState(e).orElse("");
                if (SqlErrors.UNIQUE_VIOLATION.equals(state)) {
                    return onUniqueViolation(req, hash, e);
                }
                if (SqlErrors.FOREIGN_KEY_VIOLATION.equals(state)) {   // reverses_entry_id raced a missing entry
                    return new PostResult.Rejected("entry " + req.reversesEntryId() + " not found");
                }
                if (SqlErrors.NUMERIC_OUT_OF_RANGE.equals(state)) {    // balances column would overflow BIGINT
                    return new PostResult.Rejected("amount overflow");
                }
                boolean retryable = e instanceof RetrySignal || RETRYABLE_STATES.contains(state);
                if (!retryable || attempt == MAX_ATTEMPTS) {
                    throw e;
                }
                retries.increment();
                backoffWithJitter(attempt);
            }
        }
    }

    /**
     * Reversal (01 E8): a new entry with every posting mirrored and reverses_entry_id set; same buckets. Order-bound
     * entries and reversals are refused by {@link #reversalProblem} inside post(): order money goes through the
     * order's _REVERSE step (01 E5) so step 3 and journal_one_step_per_order apply.
     */
    public PostResult reverse(long entryId, UUID transactionId, String createdBy) {
        Optional<StoredEntry> original = journalRepo.findStored(entryId);
        if (original.isEmpty()) {
            return new PostResult.Rejected("entry " + entryId + " not found");
        }
        return post(new PostRequest(transactionId, "REVERSAL", null, original.get().valueDate(), entryId,
                createdBy, mirror(original.get())));
    }

    /**
     * The _REVERSE step of an order (01 E5). The ledger builds the mirror and the entry type itself, so a caller cannot
     * get them wrong, and post() applies SETTLE xor REVERSE because order_ref is set.
     */
    public PostResult reverseOrder(long entryId, String orderRef, UUID transactionId, String createdBy) {
        Optional<StoredEntry> original = journalRepo.findStored(entryId);
        if (original.isEmpty() || !orderRef.equals(original.get().orderRef())) {
            return new PostResult.Rejected("entry " + entryId + " does not belong to order " + orderRef);
        }
        return post(new PostRequest(transactionId, OutcomeRules.reverseStepOf(original.get().entryType()), orderRef,
                original.get().valueDate(), entryId, createdBy, mirror(original.get())));
    }

    public Optional<String> entryType(long entryId) {
        return journalRepo.findStored(entryId).map(StoredEntry::entryType);
    }

    private static List<PostingLine> mirror(StoredEntry original) {
        return original.lines().stream()
                .map(l -> new PostingLine(l.accountCode(), l.side() == Side.DR ? Side.CR : Side.DR,
                        l.amount(), l.currency(), l.bucketHint()))
                .toList();
    }

    private PostResult postInTx(PostRequest req, Map<String, LedgerAccount> accounts, String hash) {
        // 1. Day gate: shared advisory lock as the FIRST statement, then read the OPEN day with a plain SELECT.
        dayGate.enterShared();
        LocalDate day = dayGate.openDay().orElseThrow(() -> new RetrySignal("no OPEN business day"));
        // 2. Claim transaction_id BEFORE any balance lock.
        long entryId = journalRepo.insert(req, day, hash);
        // 3. One order, one outcome: SETTLE xor REVERSE for the same order_ref.
        if (req.orderRef() != null) {
            journalRepo.lockOrder(req.orderRef());
            Optional<String> opposite = OutcomeRules.oppositeOf(req.entryType());
            if (opposite.isPresent() && journalRepo.existsForOrder(req.orderRef(), opposite.get())) {
                throw new RejectSignal("order " + req.orderRef() + " already has " + opposite.get());
            }
        }
        // 4. Signed delta by normal side, grouped by (account, bucket) in the global lock order.
        Map<Long, LedgerAccount> byId = new HashMap<>();
        accounts.values().forEach(a -> byId.put(a.id(), a));
        List<BucketedLine> lines = new ArrayList<>();
        TreeMap<BalanceKey, Long> deltas = new TreeMap<>();
        for (PostingLine l : req.lines()) {
            LedgerAccount acc = accounts.get(l.accountCode());
            long delta = l.side() == acc.normalSide() ? l.amount() : -l.amount();
            int bucket = chooseBucket(acc, l, req);
            lines.add(new BucketedLine(l, acc.id(), bucket));
            deltas.merge(new BalanceKey(acc.id(), bucket), delta, Math::addExact);
        }
        // 5. Lock balances rows in ascending (ledger_account_id, bucket_no).
        int locked = balanceRepo.lockInOrder(deltas.keySet());
        if (locked != deltas.size()) {
            throw new IllegalStateException("missing balances rows for " + deltas.keySet());
        }
        // 6. Re-read the accounts AFTER holding the balance locks (freeze/close lock the same rows first); step 7 decides
        //    on these in-tx values, never on the pre-tx snapshot.
        Map<Long, LedgerAccount> current = accountRepo.reloadInTx(byId.keySet());
        for (LedgerAccount now : current.values()) {
            if (!"ACTIVE".equals(now.status())) {
                throw new RejectSignal("account " + now.code() + " is " + now.status());
            }
            LedgerAccount then = byId.get(now.id());
            if (now.bucketCount() != then.bucketCount() || now.normalSide() != then.normalSide()) {
                throw new RetrySignal("account " + now.code() + " changed after the snapshot");
            }
        }
        // 7. Conditional update: decreases need available >= amount unless allow_negative.
        for (var e : deltas.entrySet()) {
            LedgerAccount acc = current.get(e.getKey().accountId());
            long d = e.getValue();
            if (d < 0 && balanceRepo.decrease(e.getKey(), -d, acc.allowNegative()) == 0) {
                throw new InsufficientFundsSignal(acc.code());
            }
            if (d > 0 && balanceRepo.increase(e.getKey(), d) == 0) {
                throw new IllegalStateException("missing balance row " + e.getKey());   // a bug, not lack of funds
            }
        }
        // 8. Postings: own bucket_no per line, booking_date = the entry's booking_date.
        postingRepo.insertBatch(entryId, day, lines);
        return new PostResult.Posted(entryId, balanceRepo.availableByCode(byId.keySet()));
    }   // 9. Commit: the DEFERRABLE constraint trigger postings_balanced checks the entry here.

    /** P1 minimal form (multi-bucket lookup by order_ref / reverses_entry_id from 01 comes with hot accounts). */
    static int chooseBucket(LedgerAccount acc, PostingLine line, PostRequest req) {
        if (acc.bucketCount() == 1) {
            return 0;
        }
        if (line.bucketHint() != null) {
            return line.bucketHint();
        }
        return Math.floorMod(req.transactionId().hashCode(), acc.bucketCount());
    }

    /** Pre-tx check of reverses_entry_id (entries are immutable, so reading the committed original is safe). */
    private Optional<String> reversalProblem(PostRequest req) {
        long id = req.reversesEntryId();
        Optional<StoredEntry> found = journalRepo.findStored(id);
        if (found.isEmpty()) {
            return Optional.of("entry " + id + " not found");
        }
        StoredEntry original = found.get();
        if (original.reversesEntryId() != null) {
            return Optional.of("entry " + id + " is itself a reversal");
        }
        if (original.orderRef() != null) {
            String step = OutcomeRules.reverseStepOf(original.entryType());
            if (!original.orderRef().equals(req.orderRef()) || !step.equals(req.entryType())) {
                return Optional.of("entry " + id + " belongs to order " + original.orderRef()
                        + "; reverse it through the order's " + step + " step");
            }
        }
        if (!mirrorKeys(original.lines(), true).equals(mirrorKeys(req.lines(), false))) {
            return Optional.of("lines are not an exact mirror of entry " + id);
        }
        return Optional.empty();
    }

    /** Order-independent multiset of (account, side, amount, currency); flip = view the lines as their mirror. */
    private static List<String> mirrorKeys(List<PostingLine> lines, boolean flip) {
        return lines.stream()
                .map(l -> {
                    Side side = flip ? (l.side() == Side.DR ? Side.CR : Side.DR) : l.side();
                    return l.accountCode() + "|" + side + "|" + l.amount() + "|" + l.currency();
                })
                .sorted()
                .toList();
    }

    private PostResult onUniqueViolation(PostRequest req, String hash, RuntimeException e) {
        Optional<ExistingEntry> original = journalRepo.findByTransactionId(req.transactionId());
        if (original.isPresent()) {
            return duplicateOrConflict(original.get(), hash);
        }
        String constraint = SqlErrors.constraint(e).orElse("");
        return switch (constraint) {
            case "journal_reversed_once" -> new PostResult.Rejected("entry " + req.reversesEntryId() + " already reversed");
            case "journal_one_step_per_order" -> new PostResult.Rejected("order " + req.orderRef() + " already has " + req.entryType());
            default -> throw e;
        };
    }

    private static PostResult duplicateOrConflict(ExistingEntry existing, String hash) {
        return existing.requestHash().equals(hash)
                ? new PostResult.Duplicate(existing.id())
                : new PostResult.Conflict(existing.id());
    }

    private static List<String> codesOf(PostRequest req) {
        if (req.lines() == null) {
            return List.of();
        }
        return req.lines().stream().map(PostingLine::accountCode).distinct().toList();
    }

    private static void backoffWithJitter(int attempt) {
        long millis = 5L * (1L << attempt) + ThreadLocalRandom.current().nextLong(5);
        try {
            Thread.sleep(Duration.ofMillis(millis));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while backing off", ie);
        }
    }
}
