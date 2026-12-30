// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class CountMonotoneCyclesTest {
    public static void main(String[] args) {
        for (int size : new int[] {3, 8, 24}) for (boolean damaged : List.of(false, true)) {
            var rows = ring(size, damaged);
            for (int order = 0; order < 4; order++) {
                Collections.shuffle(rows, new Random(order));
                var cuts = CountCycleEliminationTest.cuts(rows);
                check(!cuts.isEmpty(), "Feedback structure not compiled");
                var axioms = rows.stream().map(CountProof::row).toList();
                var proof = cuts.stream().map(c -> new CountProof.Combination(c.parents(), c.divisor(), CountProof.row(c.row()))).toList();
                check(CountProof.verify(new CountProof.Derivation("feedback", 300, axioms, proof), 2_000_000)
                        == CountProof.Verdict.VERIFIED, "Invalid positive row composition");
                if (damaged) check(cuts.stream().anyMatch(c -> c.row().terms().isEmpty() && c.row().upper().signum() < 0),
                        "Damaged ring did not expose its contradiction");
                else check(cuts.stream().anyMatch(c -> c.row().terms().size() == 1 &&
                        c.row().terms().getOrDefault(0, BigInteger.ZERO).equals(BigInteger.ONE.negate()) &&
                        c.row().upper().compareTo(BigInteger.valueOf(-1_000_000_000)) <= 0), "Slow feedback bound not accelerated");
                var open = new ArrayList<>(rows); open.remove(0);
                for (var cut : CountCycleEliminationTest.cuts(open))
                    check(cut.row().terms().size() >= 2, "Deleted producer created a closed consequence");
            }
        }
        for (int n : new int[] {8, 300, 513}) for (boolean damaged : List.of(false, true)) {
            var rows = ring(8, damaged);
            BigInteger[] low = new BigInteger[n], high = new BigInteger[n];
            Arrays.fill(low, BigInteger.ZERO); Arrays.fill(high, BigInteger.TEN);
            for (int i = 0; i < 8; i++) high[i] = BigInteger.valueOf(1_000_000_000_000L);
            var budget = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
            try (var search = new CountLcg(rows, low, high, budget, true)) {
                while (!search.step()) {}
                if (damaged) {
                    check(search.infeasible(), "Damaged large model still enumerates feedback");
                    check(CountProof.verify(search.certificate(), 2_000_000) == CountProof.Verdict.VERIFIED, "Invalid damage proof");
                } else {
                    var values = search.counts(); check(values != null, "Intact large model lost its witness: " + budget.diagnostics());
                    for (var row : rows) {
                        BigInteger value = BigInteger.ZERO;
                        for (var term : row.terms().entrySet()) value = value.add(term.getValue().multiply(values[term.getKey()]));
                        check(value.compareTo(row.upper()) <= 0, "Invalid accelerated count witness");
                    }
                    for (int i = 0; i < n; i++) check(values[i].signum() >= 0 && values[i].compareTo(high[i]) <= 0,
                            "Feedback witness violated a bound");
                }
            }
            check(budget.reservedBytes() == 0, "Cycle compilation leaked");
        }
        for (int size : new int[] {3, 8, 25, 65}) for (int n : new int[] {size, 300, 513})
            for (boolean damaged : List.of(false, true)) scheduled(size, n, damaged, 32L << 20, false);
        for (long memory : new long[] {256L << 10, 512L << 10, 4L << 20}) for (boolean damaged : List.of(false, true))
            check(scheduled(25, 65, damaged, memory, false) == scheduled(25, 65, damaged, memory, true),
                    "Different work after yielding a propagation episode");
        System.out.println("CountMonotoneCyclesTest PASS: slow/damaged/open feedback, reordered models and exact proof replay");
    }
    // The first k-1 inequalities imply x0 >= x[k-1] + 1. The last
    // inequality closes the damaged case, or admits x0 = 10^9 and
    // x1 ... x[k-1] = 10^9 - 1. The added coordinates are all fixed.
    private static long scheduled(int k, int n, boolean damaged, long bytes, boolean sliced) {
        var rows = ring(k, damaged);
        Collections.shuffle(rows, new Random(10291));
        var low = new BigInteger[n]; var high = new BigInteger[n];
        Arrays.fill(low, BigInteger.ZERO); Arrays.fill(high, BigInteger.ZERO);
        Arrays.fill(high, 0, k, BigInteger.TEN.pow(12));
        var budget = new PlanningBudget(0, 200_000, bytes, () -> false, System::nanoTime);
        var worker = new AnytimeQueue.Route(new AnytimeQueue(budget).add(rows), null);
        try (var search = new CountLcg(rows, low, high, budget, true)) {
            while (true) {
                if (!sliced) { if (search.step()) break; }
                else try (var turn = worker.enter(PlanningBudget.WORK_SCALE)) {
                    if (search.step()) break;
                }
            }
            if (damaged) {
                check(search.infeasible() && CountProof.verify(search.certificate(), 4_000_000) == CountProof.Verdict.VERIFIED,
                        "No certified contradiction at width " + n);
            } else {
                var values = search.counts();
                check(values != null, "Missing feedback witness at width " + n);
                for (int i = 0; i < n; i++)
                    check(values[i].signum() >= 0 && values[i].compareTo(high[i]) <= 0, "Invalid coordinate");
                for (var row : rows) {
                    var total = BigInteger.ZERO;
                    for (var term : row.terms().entrySet())
                        total = total.add(values[term.getKey()].multiply(term.getValue()));
                    check(total.compareTo(row.upper()) <= 0, "Invalid feedback witness");
                }
            }
        }
        check(budget.reservedBytes() == 0, "Feedback search leaked retained work");
        return budget.searchWork();
    }

    private static ArrayList<ExactLinearProgram.Constraint> ring(int n, boolean damaged) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < n; i++) {
            BigInteger left = BigInteger.ONE.negate(), right = BigInteger.ONE;
            if (i == n - 1) { left = BigInteger.valueOf(-1_000_000_000); right = BigInteger.valueOf(damaged ? 1_000_000_000 : 999_999_999); }
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, left, (i + 1) % n, right), i == 0 ? BigInteger.ONE.negate() : BigInteger.ZERO));
        }
        return rows;
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
