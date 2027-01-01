// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import static org.cgse.core.HistoricalCountAssertions.*;

/** The two archived SolverViewsTest programs are byte-identical.
 * Compare every equivalent view separately, then use the actual portfolio. */
public final class HistoricalCountViewsTest {
    private static int pauses;
    private static final Map<String, Integer> trials = new TreeMap<>();

    private static boolean satisfiable(List<ExactLinearProgram.Constraint> rows,
                                       BigInteger[] low, BigInteger[] high, BigInteger[] point, int i) {
        if (i == low.length) {
            for (var row : rows) {
                BigInteger sum = ZERO;
                for (var term : row.terms().entrySet())
                    sum = sum.add(point[term.getKey()].multiply(term.getValue()));
                if (sum.compareTo(row.upper()) > 0) return false;
            }
            return true;
        }
        for (point[i] = low[i]; point[i].compareTo(high[i]) <= 0; point[i] = point[i].add(ONE))
            if (satisfiable(rows, low, high, point, i + 1)) return true;
        return false;
    }

    private static void costs() {
        boolean[] cancelled = {false};
        var budget = new PlanningBudget(0, 10000, 1 << 20, () -> cancelled[0], System::nanoTime);
        for (int i = 0; i < 64; i++) budget.operation(PlanningBudget.Operation.SCAN, 0);
        if (budget.nodes() != 16) throw new AssertionError("fractional deterministic work");
        for (int i = 0; i < 10; i++) budget.charge(1);
        if (budget.nodes() != 26) throw new AssertionError("generic accounting");
        long start = budget.threadTicks();
        budget.operation(PlanningBudget.Operation.RATIONAL, 256);
        if (budget.threadTicks() - start != 16 * PlanningBudget.WORK_SCALE)
            throw new AssertionError("big rational operation");
        start = budget.threadTicks();
        for (int i = 0; i < 64; i++) budget.operation(PlanningBudget.Operation.SCAN, 0);
        if (budget.threadTicks() - start != 16 * PlanningBudget.WORK_SCALE || budget.nodes() != 58)
            throw new AssertionError("worker and order clocks disagree");
        cancelled[0] = true;
        try {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            throw new AssertionError("lost cancellation");
        } catch (CancellationException expected) {}
        var capped = new PlanningBudget(0, 1, () -> false);
        for (int i = 0; i < 4; i++) capped.operation(PlanningBudget.Operation.SCAN, 0);
        try {
            capped.operation(PlanningBudget.Operation.SCAN, 0);
            throw new AssertionError("lost limit");
        } catch (PlanningBudget.Exhausted expected) {
            if (expected.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw expected;
        }
    }

    private static void trial(Random random, int trial) {
        int n = 1 + random.nextInt(5);
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = valueOf(random.nextInt(2));
            high[i] = low[i].add(valueOf(random.nextInt(5)));
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int j = 0; j < 2 + random.nextInt(9); j++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            int gcd = 2 + random.nextInt(13);
            for (int i = 0; i < n; i++) {
                int a = random.nextInt(9) - 4;
                if (a != 0) terms.put(i, valueOf(a * gcd));
            }
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf(random.nextInt(51) - 25)));
            if (random.nextInt(8) == 0) rows.add(rows.get(rows.size() - 1));
        }
        if (n > 1 && trial % 3 == 0) {
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), valueOf(3)));
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), valueOf(-3)));
        }
        boolean expected = satisfiable(rows, low, high, new BigInteger[n], 0);
        var budget = new PlanningBudget(0, 20_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var reduction = new CountReduction(rows, low, high, budget);
                var models = CountModelViews.create(rows, low, high, budget)) {
            models.compileLight();
            while (!reduction.step()) {}
            models.addReduced(reduction);
            for (var view : models.available()) {
                trials.merge(view.name(), 1, Integer::sum);
                try (var solver = new CountLcg(view.rows(), view.lower(), view.upper(), budget)) {
                    while (!CountFrontierChecks.visit(budget, 1024, solver::step)) {
                        if (solver.infeasible()) throw new AssertionError("pause became proof");
                        pauses++;
                    }
                    if ((solver.counts() != null) != expected || solver.infeasible() == expected)
                        throw new AssertionError("view mismatch " + trial + " " + view.name());
                    if (expected) {
                        verify(view.rows(), view.lower(), view.upper(), solver.counts());
                        verify(rows, low, high, models.restoreAndCheck(view, solver.counts()));
                    }
                }
            }
            try (var search = new CountViewSearch(models, budget)) {
                CountFrontierChecks.finish(search, budget, 1024);
                if ((search.counts() != null) != expected || search.infeasible() == expected)
                    throw new AssertionError("portfolio mismatch " + trial);
                if (expected) verify(rows, low, high, search.counts());
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak at trial " + trial);
    }

    private static void oddCycle() {
        int n = 49;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, valueOf(100));
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % n;
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE, j, ONE), ONE));
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE.negate(), j, ONE.negate()), ONE.negate()));
        }
        var budget = new PlanningBudget(0, 20_000_000, () -> false);
        try (var solver = new CountLcg(rows, low, high, budget, true)) {
            int turns = CountFrontierChecks.finish(budget, 1024, solver::step);
            if (turns == 0 || retained(rows, low, high, solver) != null || !solver.infeasible())
                throw new AssertionError("resumed odd cycle did not close");
            if (replay(rows, low, high, solver.certificate(), 20_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("odd-cycle proof scope or replay");
            pauses += turns;
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("odd cycle leak");
    }

    public static void main(String[] args) {
        costs();
        var random = new Random(0xC65E);
        for (int trial = 0; trial < 1200; trial++) trial(random, trial);
        if (trials.getOrDefault("original", 0) != 1200 || !trials.containsKey("normalized") ||
                !trials.containsKey("reduced")) throw new AssertionError("missing view family " + trials);
        oddCycle();
        System.out.println("Exhaustive finite count views " + trials + ", owner handoffs " + pauses);
    }
}
