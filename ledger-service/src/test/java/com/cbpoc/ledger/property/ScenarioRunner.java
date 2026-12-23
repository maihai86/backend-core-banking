package com.cbpoc.ledger.property;

import com.cbpoc.ledger.application.LedgerAccountService;
import com.cbpoc.ledger.application.PostingService;
import com.cbpoc.ledger.domain.AccountType;
import com.cbpoc.ledger.domain.PostRequest;
import com.cbpoc.ledger.domain.PostResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

import static com.cbpoc.ledger.Fixtures.deposit;
import static com.cbpoc.ledger.Fixtures.transfer;

/** Runs one scenario: opens fresh CASA accounts, funds them, then fires all requests from N virtual-thread workers. */
public final class ScenarioRunner {

    public record Outcome(List<String> casaCodes, Map<UUID, List<PostResult>> resultsByTx) {
    }

    private final LedgerAccountService accounts;
    private final PostingService posting;

    public ScenarioRunner(LedgerAccountService accounts, PostingService posting) {
        this.accounts = accounts;
        this.posting = posting;
    }

    public Outcome run(Scenario s, int workers) throws InterruptedException {
        String prefix = "2101:CASA:P" + UUID.randomUUID().toString().substring(0, 8) + "-";
        List<String> codes = IntStream.range(0, s.accounts()).mapToObj(i -> prefix + i).toList();
        for (String code : codes) {
            accounts.open(code, AccountType.LIABILITY, "VND", code, false);
        }
        for (int i = 0; i < codes.size(); i++) {
            long amount = s.funding().get(i);
            if (amount > 0) {
                PostResult r = posting.post(deposit(UUID.randomUUID(), codes.get(i), amount));
                if (!(r instanceof PostResult.Posted)) {
                    throw new AssertionError("initial funding failed: " + r);
                }
            }
        }

        List<PostRequest> requests = new ArrayList<>(s.ops().size());
        for (int i = 0; i < s.ops().size(); i++) {
            Scenario.Op op = s.ops().get(i);
            if (op.kind() < 5 && i > 0) {
                requests.add(requests.get(i - 1));              // concurrent retry: same transaction_id, same payload
                continue;
            }
            int from = op.from();
            int to = op.to() == from ? (from + 1) % codes.size() : op.to();
            if (op.kind() < 15) {
                requests.add(deposit(UUID.randomUUID(), codes.get(to), op.amount()));
            } else {
                long fee = op.kind() % 2 == 0 ? op.fee() : 0;
                requests.add(transfer(UUID.randomUUID(), codes.get(from), codes.get(to), op.amount(), fee));
            }
        }

        Queue<PostRequest> queue = new ConcurrentLinkedQueue<>(requests);
        Map<UUID, List<PostResult>> results = new ConcurrentHashMap<>();
        Queue<Throwable> errors = new ConcurrentLinkedQueue<>();
        List<Thread> threads = new ArrayList<>(workers);
        for (int w = 0; w < workers; w++) {
            threads.add(Thread.ofVirtual().name("ledger-worker-" + w).start(() -> {
                PostRequest r;
                while ((r = queue.poll()) != null) {
                    try {
                        PostResult res = posting.post(r);
                        results.computeIfAbsent(r.transactionId(), k -> new CopyOnWriteArrayList<>()).add(res);
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }
            }));
        }
        for (Thread t : threads) {
            t.join();
        }
        if (!errors.isEmpty()) {
            throw new AssertionError("post() threw " + errors.size() + " exceptions", errors.peek());
        }
        return new Outcome(codes, results);
    }
}
