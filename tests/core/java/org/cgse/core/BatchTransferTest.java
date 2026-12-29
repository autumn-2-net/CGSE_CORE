// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Random;

/** Compare compressed periods with primitive prefix balances. No count search or price ranking. */
public final class BatchTransferTest {
    private static final PlanStep SOURCE = new PlanStep.Batch("up", 1), SINK = new PlanStep.Batch("down", 1);

    private static final class Ledger {
        final long supply, debit, credit;
        long up, down;

        Ledger(long supply, long debit, long credit) {
            this.supply = supply;
            this.debit = debit;
            this.credit = credit;
        }

        void execute(PlanStep word) {
            if (word instanceof PlanStep.Batch batch) {
                if (batch.recipe().equals("up")) up += batch.runs();
                else for (int i = 0; i < batch.runs(); i++) {
                    long available = credit + supply * up - debit * ++down;
                    if (available < 0 || up != 0 && available >= supply)
                        throw new AssertionError("Wrong prefix " + this + " at " + up + "/" + down);
                }
            } else if (word instanceof PlanStep.Repeat r) {
                for (int i = 0; i < r.times(); i++) execute(r.body());
            } else ((PlanStep.Sequence) word).children().forEach(this::execute);
        }

        @Override public String toString() { return supply + "/" + debit + " opening=" + credit; }
    }

    private record Runs(BigInteger up, BigInteger down) {
        Runs add(Runs next) { return new Runs(up.add(next.up), down.add(next.down)); }
    }

    private static Runs count(PlanStep word, Map<PlanStep, Runs> seen) {
        var hit = seen.get(word);
        if (hit != null) return hit;
        Runs runs;
        if (word instanceof PlanStep.Batch batch) {
            var n = BigInteger.valueOf(batch.runs());
            runs = batch.recipe().equals("up") ? new Runs(n, BigInteger.ZERO) : new Runs(BigInteger.ZERO, n);
        } else if (word instanceof PlanStep.Repeat r) {
            var n = BigInteger.valueOf(r.times());
            var body = count(r.body(), seen);
            runs = new Runs(n.multiply(body.up), n.multiply(body.down));
        } else {
            runs = new Runs(BigInteger.ZERO, BigInteger.ZERO);
            for (var child : ((PlanStep.Sequence) word).children()) runs = runs.add(count(child, seen));
        }
        seen.put(word, runs);
        return runs;
    }

    public static void main(String[] args) {
        var budget = new PlanningBudget(0, 2_000_000, () -> false);
        var rng = new Random(9425703);
        for (int n = 0; n < 5000; n++) {
            int supply = 1 + rng.nextInt(40), debit = 1 + rng.nextInt(40);
            int up = rng.nextInt(120), down = rng.nextInt(120), credit = rng.nextInt(160);
            var edge = new BatchTransfer(BigInteger.valueOf(supply), BigInteger.valueOf(debit));
            var word = edge.arrange(SOURCE, BigInteger.valueOf(up), SINK, BigInteger.valueOf(down),
                    BigInteger.valueOf(credit), budget, ignored -> true);
            var physical = new Ledger(supply, debit, Math.max(credit, debit * down - supply * up));
            physical.execute(word);
            if (up != physical.up || down != physical.down) throw new AssertionError("Changed count vector");
        }
        // Consecutive Fibonacci rates incur many quotients. A physical word
        // may share immutable subprograms even when the firing count is huge.
        BigInteger a = BigInteger.ONE, b = BigInteger.ONE;
        for (int i = 0; i < 80; i++) { var after = a.add(b); a = b; b = after; }
        var horizon = BigInteger.ONE.shiftLeft(160);
        var rate = new BatchTransfer(a, b);
        var word = rate.arrange(SOURCE, b.multiply(horizon), SINK, a.multiply(horizon), BigInteger.ONE,
                budget, ignored -> true);
        var seen = new IdentityHashMap<PlanStep, Runs>();
        var expected = new Runs(b.multiply(horizon), a.multiply(horizon));
        if (!expected.equals(count(word, seen)) || seen.size() >= 1000) throw new AssertionError("Expanded repeats");
        var aggregate = rate.balanced(SOURCE, SINK, budget, ignored -> false);
        if (!new Runs(b, a).equals(count(aggregate, seen))) throw new AssertionError("Declined order dropped runs");
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked");
    }
}
