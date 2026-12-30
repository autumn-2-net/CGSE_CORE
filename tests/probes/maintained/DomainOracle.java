// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from DomainOracle-8c8db91eebd1. The untouched source is in probes/java.

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Finite-box generator and exhaustive checker shared with the MDD and LCG campaigns. */
public final class DomainOracle {
    private static final long WORK = 20_000_000;

    static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, 256L << 20, () -> false, System::nanoTime);
    }

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    static boolean valid(List<Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            var sum = ZERO;
            for (var e : row.terms().entrySet()) sum = sum.add(e.getValue().multiply(point[e.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    record Model(int index, List<Constraint> rows, BigInteger[] low, BigInteger[] high,
                 int assignments, List<BigInteger[]> solutions) {

        void verify(BigInteger[] counts, boolean infeasible, List<CountConflict> conflicts) {
            check(infeasible == solutions.isEmpty(), "wrong UNSAT result at " + index);
            check((counts == null) == solutions.isEmpty(), "missing or unexpected point at " + index);
            if (counts != null)
                check(solutions.stream().anyMatch(x -> Arrays.equals(x, counts)), "outside feasible set at " + index);
            for (var conflict : conflicts)
                for (var point : solutions)
                    check(!valid(conflict.assumptions(), point), "clause excludes feasible point at " + index);
        }
    }

    static Model sample(Random rng, int index) {
        int n = 2 + rng.nextInt(5), total = 1;
        var size = new int[n];
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var plant = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = index % 13 == 0 ? ONE.shiftLeft(90) : ZERO;
            size[i] = 1 + rng.nextInt(5);
            total *= size[i];
            high[i] = low[i].add(valueOf(size[i] - 1));
            plant[i] = low[i].add(valueOf(rng.nextInt(size[i])));
        }
        var rows = new ArrayList<Constraint>();
        // The archived generator redraws its stopping condition on every iteration.
        for (int r = 0; r < 3 + rng.nextInt(7); r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            var rhs = valueOf(rng.nextInt(3) - 1);
            for (int i = 0; i < n; i++) {
                var c = valueOf(rng.nextInt(9) - 4);
                if (index % 17 == 0) c = c.shiftLeft(130);
                if (c.signum() != 0) terms.put(i, c);
                rhs = rhs.add(c.multiply(plant[i]));
            }
            rows.add(new Constraint(terms, rhs));
        }
        var solutions = new ArrayList<BigInteger[]>();
        for (int code = 0; code < total; code++) {
            int rest = code;
            var point = low.clone();
            for (int i = 0; i < n; i++) {
                point[i] = point[i].add(valueOf(rest % size[i]));
                rest /= size[i];
            }
            if (valid(rows, point)) solutions.add(point);
        }
        return new Model(index, rows, low, high, total, solutions);
    }

    static int cancellations(int max, java.util.function.Consumer<PlanningBudget> run) {
        int cancelled = 0;
        for (int limit = 1; limit <= max; limit++) {
            int[] counter = {0};
            int stop = limit;
            var b = new PlanningBudget(0, WORK, 256L << 20, () -> ++counter[0] >= stop, System::nanoTime);
            try {
                run.accept(b);
            } catch (CancellationException expected) {
                cancelled++;
            }
            check(b.reservedBytes() == 0, "cancellation leaked at " + limit);
        }
        check(cancelled > 0 && cancelled < max, "missing interrupted or completed run");
        return cancelled;
    }

    static List<Constraint> equation() {
        return List.of(new Constraint(Map.of(0, valueOf(3), 1, valueOf(4)), valueOf(13)),
                new Constraint(Map.of(0, valueOf(-3), 1, valueOf(-4)), valueOf(-13)));
    }

    public static void main(String[] args) {
        var rng = new Random(2714);
        long checked = 0;
        int sat = 0, clauses = 0;
        for (int sample = 0; sample < 3000; sample++) {
            var m = sample(rng, sample);
            var budget = budget();
            try (var search = new CountDomainSearch(m.rows, m.low, m.high, budget)) {
                while (!search.step()) {}
                var conflicts = search.learnedConflicts();
                m.verify(search.counts(), search.infeasible(), conflicts);
                clauses += conflicts.size();
            }
            if (!m.solutions.isEmpty()) sat++;
            checked += m.assignments;
            check(budget.reservedBytes() == 0, "domain leak at " + sample);
        }

        var rows = List.of(new Constraint(Map.of(0, ONE.negate()), TWO.negate()));
        var budget = budget();
        try (var search = new CountDomainSearch(rows, new BigInteger[]{ONE}, new BigInteger[]{null}, budget)) {
            while (!search.step()) {}
            check(!search.infeasible() && search.learnedConflicts().isEmpty(), "trial escaped scope");
            check(search.counts() == null || valid(rows, search.counts()), "invalid unbounded witness");
        }
        check(budget.reservedBytes() == 0, "unbounded leak");
        int cancelled = cancellations(511, b -> {
            try (var search = new CountDomainSearch(rows, new BigInteger[]{ZERO}, new BigInteger[]{valueOf(8)}, b)) {
                while (!search.step()) {}
                var x = search.counts();
                check(!search.infeasible() && x != null && valid(rows, x) && x[0].compareTo(valueOf(8)) <= 0,
                        "lost feasible point");
            }
        });
        System.out.printf("Domain models=3000 points=%d sat=%d unsat=%d clauses=%d cancelled=%d/511%n",
                checked, sat, 3000 - sat, clauses, cancelled);
    }
}
