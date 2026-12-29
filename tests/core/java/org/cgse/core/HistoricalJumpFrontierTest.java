// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Migrated from JumpFrontierProbe-4d96fbb1a231 in tests/probes.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Check the selectable variables against the input rows after every actual move. */
public final class HistoricalJumpFrontierTest {
    public static void main(String[] args) {
        int solved = 0;
        for (int seed = 0; seed < 600; seed++) if (run(seed)) solved++;
        System.out.println("Jump frontier verified across 600 models, " + solved + " witnesses");
    }

    private static boolean run(int seed) {
        var random = new Random(33981 + seed);
        int n = 4 + random.nextInt(28);
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var planted = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = BigInteger.valueOf(random.nextInt(3));
            high[i] = low[i].add(BigInteger.valueOf(random.nextInt(4) == 0 ? 1 : 3 + random.nextInt(24)));
            planted[i] = low[i].add(BigInteger.valueOf(random.nextInt(high[i].subtract(low[i]).intValue() + 1)));
            if (seed % 8 == 0 && i % 3 == 0) high[i] = null;
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int r = 0; r < n * 2; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < 2 + random.nextInt(7); j++) {
                int id = random.nextInt(n);
                var a = BigInteger.valueOf(random.nextInt(13) - 6);
                if (seed % 7 == 0) a = a.multiply(BigInteger.TEN.pow(35));
                terms.put(id, a);
            }
            var rhs = BigInteger.valueOf(random.nextInt(5));
            for (var term : terms.entrySet()) rhs = rhs.add(term.getValue().multiply(planted[term.getKey()]));
            rows.add(new ExactLinearProgram.Constraint(terms, rhs));
        }
        var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
        var point = new CountJumpActivity(rows, low, high, budget, null);
        try (var jump = new CountJump(point)) {
            long stop = 2048L * 32;
            int last = -1;
            do {
                while (budget.nodes() < stop && !jump.step()) {
                    if (point.indexing() || !point.wideDomains || last == point.moves) continue;
                    last = point.moves;
                    check(point, seed);
                }
                if (jump.counts() != null) {
                    HistoricalCountAssertions.verify(rows, low, high, jump.counts());
                    return true;
                }
                if (budget.nodes() >= stop || !jump.paused()) return false;
                jump.resume();
            } while (true);
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leak at " + seed);
        }
    }

    private static void check(CountJumpActivity point, int seed) {
        var expected = new BitSet();
        for (int r = 0; r < point.rows.size(); r++) {
            var row = point.rows.get(r);
            var residual = row.upper().negate();
            for (var entry : row.terms().entrySet())
                residual = residual.add(entry.getValue().multiply(point.values[entry.getKey()]));
            if ((residual.signum() > 0) != point.violated.get(r)) throw new AssertionError("violation " + seed + "/" + r);
            if (residual.signum() <= 0) continue;
            for (var entry : row.terms().entrySet()) {
                int i = entry.getKey();
                if (entry.getValue().signum() != 0 && !point.lower[i].equals(point.upper[i])) expected.set(i);
            }
        }
        if (!expected.equals(point.candidates())) throw new AssertionError("frontier " + seed + "/" + point.moves);
    }
}
