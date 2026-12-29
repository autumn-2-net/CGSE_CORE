// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.ExactLinearProgram.Constraint;
import static java.math.BigInteger.*;

/** Compare the indexed choice with a literal closure and all-contained-row scan. */
public final class CountSupportIndexTest {
    private static BitSet literal(List<Constraint> rows, List<BitSet> capacities, BitSet live) {
        BitSet best = live;
        int score = 0;
        for (var candidate : rows) {
            var set = new BitSet();
            candidate.terms().keySet().forEach(set::set);
            int before;
            do {
                before = set.cardinality();
                for (var component : capacities) if (component.intersects(set)) set.or(component);
            } while (set.cardinality() != before);
            if (before < 2 || before > 64 || before >= live.cardinality()) continue;
            var directions = new HashSet<Map<Integer, BigInteger>>();
            for (var row : rows) {
                var terms = row.terms();
                if (terms.size() < 2 || !terms.keySet().stream().allMatch(set::get)) continue;
                if (directions.contains(terms)) continue;
                var inverse = new HashMap<Integer, BigInteger>();
                terms.forEach((j, a) -> inverse.put(j, a.negate()));
                if (!directions.contains(inverse)) directions.add(terms);
            }
            int same = directions.size();
            if (same >= 2 && same * best.cardinality() > score * before) {
                score = same;
                best = set;
            }
        }
        return best;
    }

    private static void compare(Random random) {
        int n = 3 + random.nextInt(98);
        var live = new BitSet(n);
        live.set(0, n);
        var rows = new ArrayList<Constraint>();
        var capacities = new ArrayList<BitSet>();
        int count = 2 + random.nextInt(75);
        for (int i = 0; i < count; i++) {
            boolean group = random.nextBoolean();
            int width = 1 + random.nextInt(group ? 5 : 12);
            var terms = new LinkedHashMap<Integer, BigInteger>();
            var set = new BitSet();
            for (int k = 0; k < width; k++) {
                int j = random.nextInt(n);
                set.set(j);
                terms.put(j, group ? ONE : valueOf(random.nextBoolean() ? 2 : -3));
            }
            rows.add(new Constraint(terms, ONE));
            if (group && terms.size() > 1) capacities.add(set);
            if (random.nextBoolean()) {
                var inverted = new LinkedHashMap<Integer, BigInteger>();
                terms.forEach((j, a) -> inverted.put(j, a.negate()));
                rows.add(new Constraint(inverted, ZERO));
            }
        }
        var budget = new PlanningBudget(0, 500_000, () -> false);
        var index = new CountSupportIndex(n, n, rows, budget);
        for (var set : capacities) {
            Set<Integer> ids = new LinkedHashSet<>();
            set.stream().forEach(ids::add);
            index.connect(ids);
        }
        var expected = literal(rows, capacities, live);
        while (!index.step()) {}
        var got = index.subset();
        if (!expected.equals(got == null ? live : got)) throw new AssertionError(expected + " vs " + got);
    }

    // A tiny inconsistent face in a wide sparse model. With a guessed
    // column it only rules out that guess, not the full order.
    private static void wide(boolean guess, long work, long bytes, boolean expect) {
        int n = 601;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var partial = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);
        var rows = new ArrayList<Constraint>();
        rows.add(new Constraint(Map.of(0, ONE, 1, ONE), ONE));
        rows.add(new Constraint(Map.of(0, TWO, 1, ONE), TWO));
        if (guess) {
            partial[2] = ONE;
            rows.add(new Constraint(Map.of(0, ONE.negate(), 1, ONE.negate(), 2, TWO), ZERO));
        } else rows.add(new Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), TWO.negate()));
        for (int j = 0; j < 2050; j++) rows.add(new Constraint(Map.of(j % n, ONE), ONE));
        var budget = new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
        try (var trial = new CountConditioning(rows, low, high, partial, budget)) {
            try {
                while (!trial.step()) {}
                if (trial.infeasible() != expect || trial.counts() != null) throw new AssertionError();
            } catch (PlanningBudget.Exhausted exhausted) {
                if (work != 256 || exhausted.limit() != PlanningBudget.Limit.SEARCH_LIMIT ||
                        trial.infeasible() || trial.counts() != null) throw exhausted;
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError();
    }

    private static void prefix(boolean guess) {
        var rows = new ArrayList<Constraint>();
        rows.add(new Constraint(Map.of(0, ONE), ZERO));
        for (int i = 0; i < 4096; i++) rows.add(new Constraint(Map.of(1, ONE), ONE));
        var budget = new PlanningBudget(0, 64, 32L << 10, () -> false, System::nanoTime);
        var low = new BigInteger[]{guess ? ZERO : ONE, ZERO};
        var high = new BigInteger[]{ONE, ONE};
        try (var trial = new CountConditioning(rows, low, high, new BigInteger[]{ONE, null}, budget)) {
            while (!trial.step()) {}
            if (trial.infeasible() == guess || trial.counts() != null)
                throw new AssertionError("missed first-row contradiction or promoted a guess");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError();
    }

    private static void trialScope(int mode) {
        var rows = new ArrayList<Constraint>();
        var negative = ONE.negate();
        rows.add(new Constraint(Map.of(0, ONE, 1, ONE), ONE));
        rows.add(new Constraint(Map.of(0, negative, 1, negative), negative));
        rows.add(new Constraint(Map.of(2, ONE, 3, ONE), ONE));
        rows.add(new Constraint(Map.of(2, ONE), ZERO));
        rows.add(new Constraint(Map.of(3, ONE), ZERO));
        // The original x2=x3=0 assignment works in each case. Any
        // contradiction relies on guessing that the last group is full.
        if (mode == 0) rows.add(new Constraint(Map.of(2, negative, 3, negative), ZERO));
        if (mode == 1) rows.add(new Constraint(Map.of(2, negative, 3, negative, 0, negative), negative));
        if (mode == 2) rows.add(new Constraint(Map.of(2, negative, 3, ONE), ZERO));
        var budget = new PlanningBudget(0, 500_000, () -> false);
        var lo = new BigInteger[]{ZERO, ZERO, ZERO, ZERO};
        var hi = new BigInteger[]{ONE, ONE, ONE, ONE};
        try (var sub = new CountQuickSolve(rows, lo, hi, budget, true)) {
            while (!sub.step()) {}
            if (sub.infeasible() || !sub.learnedConflicts().isEmpty()) throw new AssertionError();
        }
        if (budget.reservedBytes() != 0) throw new AssertionError();
    }

    public static void main(String[] args) {
        prefix(false);
        prefix(true);
        for (int i = 0; i < 3; i++) trialScope(i);
        wide(false, 200_000, 4L << 20, true);
        wide(true, 200_000, 4L << 20, false);
        wide(false, 256, 4L << 20, false);
        wide(false, 200_000, 64L << 10, false);
        var random = new Random(513427);
        for (int i = 0; i < 360; i++) compare(random);
    }
}
