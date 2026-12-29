// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Request ownership and exact boundaries of the compiler's packing descriptor. */
public final class CountPackingAnalysisTest {
    public static void main(String[] args) {
        var lower = new BigInteger[64]; var upper = new BigInteger[64];
        Arrays.fill(lower, BigInteger.ZERO); Arrays.fill(upper, BigInteger.ZERO);
        upper[0] = upper[1] = upper[2] = BigInteger.ONE;
        lower[63] = upper[63] = BigInteger.ONE;
        var rows = List.of(row(41, 2, 3, 1, 37), row(-26, -3, -5, -2, -19), row(3, 1, 1, 1, 0));
        var cancelled = new AtomicBoolean();
        var budget = new PlanningBudget(0, 40_000_000, 64L << 20, cancelled::get, System::nanoTime);
        try (var models = CountModelViews.create(rows, lower, upper, budget)) {
            var view = models.available().get(0);
            var structure = models.packingStructure(view);
            check(structure != null && structure.columns.length == 3, "Missing declared free domain");
            check(structure.matrix.length == 1 && structure.rhs[0] == 4 && structure.target == 7,
                    "Fixed-one substitution or box-implied row elimination changed semantics");
            long bytes = budget.reservedBytes(), work = budget.threadWork();
            check(models.packingStructure(view) == structure, "Repeated analysis did not reuse its owner");
            check(budget.reservedBytes() == bytes && budget.threadWork() == work, "Repeated analysis rebuilt its workspace");
            var tightened = upper.clone(); tightened[0] = BigInteger.ZERO;
            models.publishBounds(view, lower, tightened); // x0 = 1 cannot meet the exact demand of seven.
            check(models.domains(view).upper()[0].equals(BigInteger.ZERO), "Test did not publish root propagation");
            check(models.packingStructure(view) == structure && structure.upper[0].equals(BigInteger.ONE),
                    "A shared-bound handoff replaced the declared candidate scope");
            bytes = budget.reservedBytes();
            try (var search = models.packingOffer(view).start(budget)) {
                check(search != null, "Shared descriptor was not usable");
                while (!search.step()) {}
                var candidate = search.counts();
                check(candidate != null && models.restoreAndCheck(view, candidate) != null, "Auxiliary candidate failed original restoration");
                check(candidate[0].signum() == 0 && candidate[1].equals(BigInteger.ONE) && candidate[2].equals(BigInteger.ONE),
                        "Candidate did not satisfy the unique original solution");
            }
            check(budget.reservedBytes() == bytes, "Backend close released or leaked the owner's descriptor");

            var changed = List.of(row(42, 2, 3, 1, 37), rows.get(1), rows.get(2));
            try (var other = CountModelViews.create(changed, lower, upper, budget)) {
                var nextView = other.available().get(0); var next = other.packingStructure(nextView);
                check(next != structure && next.rhs[0] == 5 && next.upper[0].equals(BigInteger.ONE),
                        "A new inventory reused shifted rows or old propagated bounds");
                try { models.packingStructure(nextView); throw new AssertionError("Accepted a foreign request's view"); }
                catch (IllegalArgumentException expected) {}
            }
            var reversed = List.of(row(3, 1, 1, 1, 0), row(-26, -2, -3, -5, -19), row(41, 1, 2, 3, 37));
            try (var other = CountModelViews.create(reversed, lower, upper, budget)) {
                var next = other.packingStructure(other.available().get(0));
                check(structure.ranks[0] == next.ranks[1] && structure.ranks[1] == next.ranks[2] &&
                        structure.ranks[2] == next.ranks[0], "Structural tie order depends on row or coordinate numbering");
            }
        }
        check(budget.reservedBytes() == 0, "Compiler descriptor lifecycle leaked");

        // Exceeding the former shape limit says nothing about active
        // resources. Replaying in reverse must keep the same original box.
        for (int copies : new int[]{33, 64, 197}) {
            var aliases = new ArrayList<ExactLinearProgram.Constraint>();
            for (int i = 0; i < copies; i++) {
                long x = (1L << 44) + i;
                aliases.add(row(4 * x + i, 2 * x, 3 * x, x, 0));
                aliases.add(rows.get(1));
            }
            for (boolean reverse : new boolean[]{false, true}) {
                if (reverse) Collections.reverse(aliases);
                try (var models = CountModelViews.create(aliases, lower, upper, budget)) {
                    var view = models.available().get(0);
                    var shape = models.packingStructure(view);
                    check(shape != null, "Capacity aliases blocked a reachable root");
                    try (var search = models.packingOffer(view).start(budget)) {
                        while (!search.step()) {}
                        var x = search.counts();
                        check(x != null && models.restoreAndCheck(view, x) != null,
                                "Compressed face did not restore in the original domain");
                        check(x[0].signum() == 0 && x[1].equals(BigInteger.ONE) && x[2].equals(BigInteger.ONE),
                                "A wide cross product changed the only solution");
                    }
                }
                check(budget.reservedBytes() == 0, "Reduced rows leaked");
            }
        }
        for (int m : new int[]{33, 62, 63, 64}) masks(m, budget);
        zeroBounds(budget);

        // Failure during analysis must release the descriptor reservation, while
        // leaving the model owner's existing allocation intact until its close.
        try (var models = CountModelViews.create(rows, lower, upper, budget)) {
            var view = models.available().get(0); long owned = budget.reservedBytes(); cancelled.set(true);
            try { models.packingStructure(view); throw new AssertionError("Ignored cancellation"); }
            catch (CancellationException expected) {}
            check(budget.reservedBytes() == owned, "Cancelled analysis leaked a partial descriptor");
        }
        check(budget.reservedBytes() == 0, "Cancelled compiler owner leaked");
        System.out.println("Packing auxiliary analysis: exact scope, request isolation, shared reuse, permutations and cleanup passed");
    }

    private static void masks(int m, PlanningBudget budget) {
        // Maximizing the LP gives y=1 and all x_i=1/2. A valid Boolean
        // point needs y=1 and every x_i=0. No two capacities imply one
        // another, including the two end columns that share a folded bit.
        var lower = new BigInteger[m + 1]; Arrays.fill(lower, BigInteger.ZERO);
        var upper = new BigInteger[m + 1]; Arrays.fill(upper, BigInteger.ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var profit = new TreeMap<Integer, BigInteger>();
        var two = BigInteger.TWO;
        for (int i = 0; i < m; i++) {
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, two, m, two), BigInteger.valueOf(3)));
            profit.put(i, BigInteger.ONE.negate());
        }
        profit.put(m, BigInteger.valueOf(-m - 1));
        rows.add(new ExactLinearProgram.Constraint(profit, profit.get(m)));
        try (var models = CountModelViews.create(rows, lower, upper, budget)) {
            var view = models.available().get(0);
            long owned = budget.reservedBytes();
            var offer = models.packingOffer(view);
            var turns = new AnytimeQueue(budget);
            turns.add(view);
            CountPackingStructure shape;
            do {
                try (var turn = turns.select().begin()) { shape = models.packingStructure(view); }
            } while (offer.preparing());
            if (m == Long.SIZE) {
                check(shape == null && budget.reservedBytes() == owned, "Mask overflow retained partial rows");
                long work = budget.threadWork();
                check(models.packingStructure(view) == null && budget.threadWork() == work,
                        "Repeated unsupported analysis on the same immutable view");
            } else {
                check(shape != null && shape.matrix.length == m, "Dropped an independent capacity");
                try (var search = offer.start(budget)) {
                    while (!search.step()) {}
                    var x = search.counts();
                    check(x != null && models.restoreAndCheck(view, x) != null &&
                            x[m].equals(BigInteger.ONE), "Packing repair did not reach the original target");
                    for (int i = 0; i < m; i++) check(x[i].signum() == 0, "Accepted forbidden pair");
                }
            }
        }
        check(budget.reservedBytes() == 0, "Packed mask lifecycle leaked");
    }

    private static void zeroBounds(PlanningBudget budget) {
        var lower = new BigInteger[64]; Arrays.fill(lower, BigInteger.ZERO);
        var upper = lower.clone();
        Arrays.fill(upper, 0, 3, BigInteger.ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(row(1, 1, 2, 1, 0));
        for (int i = 0; i < 65; i++) rows.add(row(0, i + 1, 0, 0, 0));
        rows.add(row(-1, -1, -1, -1, 0));
        try (var models = CountModelViews.create(rows, lower, upper, budget)) {
            var view = models.available().get(0);
            var s = models.packingStructure(view);
            check(s != null, "Zero bounds blocked resource compaction");
            for (int bits = 0; bits < 8; bits++) {
                boolean legal = true;
                for (int r = 0; r < s.matrix.length; r++) {
                    long sum = 0;
                    for (int j = 0; j < 3; j++) if ((bits & 1 << j) != 0) sum += s.matrix[r][j];
                    legal &= sum <= s.rhs[r];
                }
                check(legal == ((bits & 3) == 0), "Zero bound removed a distinct capacity");
            }
        }
        check(budget.reservedBytes() == 0, "Zero-capacity reduction leaked");
    }

    private static ExactLinearProgram.Constraint row(long rhs, long a, long b, long c, long fixed) {
        var terms = new TreeMap<Integer, BigInteger>();
        terms.put(0, BigInteger.valueOf(a)); terms.put(1, BigInteger.valueOf(b)); terms.put(2, BigInteger.valueOf(c));
        if (fixed != 0) terms.put(63, BigInteger.valueOf(fixed));
        return new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(rhs));
    }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
