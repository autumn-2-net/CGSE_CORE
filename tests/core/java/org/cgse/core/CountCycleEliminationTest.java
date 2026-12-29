// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Corrupt one inequality of a balanced weighted ring, then remove or repair it. */
public final class CountCycleEliminationTest {
    private static int checks;
    public static void main(String[] args) {
        expandingIntermediate();
        for (int n : new int[] {3, 4, 6, 8}) for (int variant = 0; variant < 12; variant++) {
            var scale = variant % 3 == 0 ? BigInteger.ONE.shiftLeft(96) : BigInteger.valueOf(1 + variant);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            int[] primes = {2, 3, 5, 7, 11, 13, 17, 19};
            for (int i = 0; i < n; i++) rows.add(new ExactLinearProgram.Constraint(Map.of(i, scale.multiply(BigInteger.valueOf(primes[i])),
                    (i + 1) % n, scale.multiply(BigInteger.valueOf(-primes[(i + 1) % n]))),
                    i == n - 1 ? BigInteger.ONE.negate() : BigInteger.ZERO));
            Collections.shuffle(rows, new Random(variant));
            var low = new BigInteger[n]; var high = new BigInteger[n]; Arrays.fill(low, BigInteger.ZERO);
            var cut = contradiction(rows);
            check(cut != null, "Failed to eliminate a damaged " + n + "-row ring");
            var axioms = rows.stream().map(CountProof::row).toList();
            var step = new CountProof.Combination(cut.parents(), cut.divisor(), CountProof.row(cut.row()));
            check(CountProof.verify(new CountProof.Derivation("ring", n, axioms, List.of(step)), 1_000_000)
                    == CountProof.Verdict.VERIFIED, "Invalid exact cycle combination");
            var altered = new CountProof.Row(cut.row().terms(), cut.row().upper().subtract(BigInteger.ONE));
            var tampered = new CountProof.Combination(cut.parents(), cut.divisor(), altered);
            check(CountProof.verify(new CountProof.Derivation("ring", n, axioms, List.of(tampered)), 1_000_000)
                    == CountProof.Verdict.INVALID, "Unjustified stronger feedback bound replayed");
            // Summing all original rows gives 0 <= -1. Removing any link or
            // restoring its upper bound to zero removes that contradiction.
            var fixed = new ArrayList<ExactLinearProgram.Constraint>();
            rows.forEach(r -> fixed.add(new ExactLinearProgram.Constraint(r.terms(), BigInteger.ZERO)));
            check(contradiction(fixed) == null,
                    "Balanced cycle acquired a false conflict");
            if (n <= 6) for (int removed = 0; removed < n; removed++) {
                var broken = new ArrayList<>(rows); broken.remove(removed);
                check(contradiction(broken) == null, "Open chain acquired a false conflict");
            }
            var budget = new PlanningBudget(0, 200_000, 32L << 20, () -> false, System::nanoTime);
            try (var search = new CountLcg(rows, low, high, budget, true)) {
                while (!search.step()) {}
                check(search.infeasible(), "Lazy bounds still walk around the inconsistent ring: " + budget.diagnostics());
                check(CountProof.verify(search.certificate(), 1_000_000) == CountProof.Verdict.VERIFIED, "Unverified LCG conclusion");
            }
            check(budget.reservedBytes() == 0, "Cycle proof workspace leaked");
        }
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var limited = new PlanningBudget(0, 200_000, 32L << 20, cancelled::get, System::nanoTime);
        try (var session = new CountCycleElimination(limited)) {
            for (int i = 0; i < 3; i++)
                session.add(i, i, new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE.negate(),
                        (i + 1) % 3, BigInteger.ONE), BigInteger.ZERO));
            session.step();
            cancelled.set(true);
            try {
                while (!session.step()) {}
                throw new AssertionError("Cancellation was swallowed");
            } catch (java.util.concurrent.CancellationException expected) { checks++; }
        }
        check(limited.reservedBytes() == 0, "Cancelled derivation retained");
        System.out.println("CountCycleEliminationTest PASS: checks=" + checks);
    }
    private static CountLpLearning.Cut contradiction(List<ExactLinearProgram.Constraint> rows) {
        return cuts(rows).stream().filter(c -> c.row().terms().isEmpty() && c.row().upper().signum() < 0)
                .findFirst().orElse(null);
    }

    static List<CountLpLearning.Cut> cuts(List<ExactLinearProgram.Constraint> rows) {
        var budget = new PlanningBudget(0, 2_000_000, 32L << 20, () -> false, System::nanoTime);
        var result = new ArrayList<CountLpLearning.Cut>();
        try (var session = new CountCycleElimination(budget)) {
            for (int id = 0; id < rows.size(); id++) {
                var row = rows.get(id);
                for (var e : row.terms().entrySet())
                    if (e.getValue().signum() < 0) check(session.add(e.getKey(), id, row), "Rejected loop pivot");
            }
            boolean done;
            do {
                done = session.step();
                if (session.proposal() != null) result.add(session.proposal());
            } while (!done);
        }
        check(budget.reservedBytes() == 0, "Pivot work retained");
        return result;
    }

    private static void expandingIntermediate() {
        var one = BigInteger.ONE;
        var rows = new ArrayList<>(List.of(
                new ExactLinearProgram.Constraint(Map.of(1, BigInteger.valueOf(3), 2, one.negate(), 3, one.negate()), BigInteger.ZERO),
                new ExactLinearProgram.Constraint(Map.of(2, one, 4, one, 5, BigInteger.TWO.negate()), BigInteger.valueOf(4)),
                new ExactLinearProgram.Constraint(Map.of(0, one, 1, one.negate(), 5, one), BigInteger.ZERO)));
        // Every pivot creates a wider row. Adding the first two rows and
        // three times the last gives 3x0 - x3 + x4 + x5 <= 4.
        for (int order = 0; order < 6; order++) {
            for (int cap : new int[] {2, 3}) {
                var low = new BigInteger[6]; Arrays.fill(low, BigInteger.ZERO);
                low[0] = one; low[5] = BigInteger.valueOf(4);
                var high = new BigInteger[6]; high[3] = BigInteger.valueOf(cap);
                var budget = new PlanningBudget(0, 200_000, 32L << 20, () -> false, System::nanoTime);
                try (var search = new CountLcg(rows, low, high, budget, true)) {
                    while (!search.step()) {}
                    if (cap == 2) {
                        check(search.infeasible(), "Unbounded growth survived a joint contradiction");
                        check(CountProof.verify(search.certificate(), 1_000_000) == CountProof.Verdict.VERIFIED,
                                "Invalid proof for a widened intermediate");
                    } else {
                        check(search.counts() != null && !search.infeasible(), "Lost [1,5,12,3,0,4]");
                    }
                }
                check(budget.reservedBytes() == 0, "Side-term workspace leaked");
            }
            Collections.swap(rows, order % 2, order % 2 + 1);
        }
    }
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
}
