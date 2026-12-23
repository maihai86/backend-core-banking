package com.cbpoc.ledger.property;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

/**
 * kind 0..4 = retry (exact copy of the previous request), 5..14 = deposit E1, 15..99 = transfer E2.
 * Transfers with an even kind carry a fee to 4101:Fee-Income.
 */
public record Scenario(int accounts, List<Long> funding, List<Scenario.Op> ops) {

    public record Op(int kind, int from, int to, long amount, long fee) {
    }

    /** Deterministic generator used only by the JUnit fallback (Step 5b). */
    public static Scenario random(long seed, int opCount) {
        var rnd = new SplittableRandom(seed);
        int n = rnd.nextInt(4, 13);
        var funding = new ArrayList<Long>(n);
        for (int i = 0; i < n; i++) {
            funding.add(rnd.nextLong(0, 2_000_001));
        }
        var ops = new ArrayList<Op>(opCount);
        for (int i = 0; i < opCount; i++) {
            ops.add(new Op(rnd.nextInt(0, 100), rnd.nextInt(0, n), rnd.nextInt(0, n),
                    rnd.nextLong(1, 300_001), rnd.nextLong(0, 2_001)));
        }
        return new Scenario(n, funding, ops);
    }
}
