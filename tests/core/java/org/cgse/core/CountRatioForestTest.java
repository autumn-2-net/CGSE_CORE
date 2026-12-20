// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.valueOf;

/** Exact integer intervals, restoration and startup after a dead balanced candidate. */
public final class CountRatioForestTest {
    private static int checks, projections, empty;

    public static void main(String[] args) {
        Random random = new Random(99631373L);
        for (int i = 0; i < 1200; i++) enumerate(random, i);
        check(projections > 500 && empty > 100, "Insufficient oracle coverage");
        for (int n : new int[]{16, 42, 129, 309}) {
            for (int bits : new int[]{26, 72, 141})
                for (int j = 0; j < 5; j++) chain(random, n, bits, j);
        }
        unbounded();
        cancellation();
        startup();
        System.out.println("CountRatioForestTest PASS checks=" + checks + " projected=" + projections + " empty=" + empty);
    }

    private static void enumerate(Random random, int index) {
        int n = random.nextInt(2, 6);
        boolean sink = index % 3 == 1;
        int size = sink ? n + 1 : n;
        int[] target = new int[size];
        BigInteger[] lo = new BigInteger[size], hi = new BigInteger[size];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, valueOf(3));
        for (int v = 0; v < n; v++) target[v] = random.nextInt(4);
        if (sink) {
            lo[n] = ONE;
            target[n] = 1;
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int v = 1; v < n; v++) {
            if (v != 1 && index % 5 == 0 && v == n / 2) continue;
            int w = random.nextInt(v);
            int a = random.nextInt(1, 7) * (random.nextBoolean() ? -1 : 1);
            int b = random.nextInt(1, 7) * (random.nextBoolean() ? -1 : 1);
            int rhs = a * target[v] + b * target[w];
            if (v == 1 && index % 4 == 0) rhs++;
            for (int sign : new int[]{1, -1}) {
                int scale = sign * random.nextInt(1, 5);
                int extra = random.nextInt(1, 6);
                var map = new LinkedHashMap<Integer, BigInteger>();
                map.put(v, valueOf(a * scale));
                map.put(w, valueOf(b * scale));
                if (sink) map.put(n, valueOf(extra));
                int slack = index % 11 == 0 && sign == -1 ? 1 : 0;
                rows.add(new ExactLinearProgram.Constraint(map, valueOf(rhs * scale + (sink ? extra : 0) + slack)));
            }
        }
        for (int r = 0; r < index % 4; r++) {
            int rhs = random.nextInt(5);
            Map<Integer, BigInteger> terms = new TreeMap<>();
            for (int v = 0; v < size; v++) {
                int c = random.nextInt(-5, 6);
                if (c != 0) terms.put(v, valueOf(c));
                rhs += c * target[v];
            }
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf(rhs)));
        }
        Collections.shuffle(rows, random);
        var solutions = new ArrayList<BigInteger[]>();
        for (int mask = 0; mask < (1 << (2 * size)); mask++) {
            BigInteger[] x = new BigInteger[size];
            for (int i = 0; i < size; i++) x[i] = valueOf(mask >> (2 * i) & 3);
            if (sink && x[n].signum() == 0) continue;
            if (holds(rows, x)) solutions.add(x);
        }
        if (solutions.isEmpty()) empty++;
        var b = budget(100_000);
        var pass = new CountRatioForest(lo, hi, rows.stream().map(CountReduction::normalize).toList(), b);
        while (!pass.advance()) {}
        check(!pass.blocked() || solutions.isEmpty(), "Rejected finite witness " + index);
        var proposal = pass.publish(lo, hi);
        if (proposal == null) return;
        projections++;
        var keys = new HashSet<List<BigInteger>>();
        for (var point : solutions) {
            for (int v = 0; v < size; v++)
                check(lo[v].compareTo(point[v]) <= 0 && hi[v].compareTo(point[v]) >= 0, "Removed feasible point");
            check(keys.add(Arrays.stream(proposal.independent()).mapToObj(i -> point[i]).toList()),
                    "Two assignments share projected coordinates");
        }
        if (index % 5 != 0 && index % 11 != 0 && !sink) {
            // A connected tree and its chords have no remaining coupling.
            check(!solutions.isEmpty() && holds(rows, proposal.counts()),
                    "Missing one-parameter point " + index + " solutions=" + solutions.size()
                            + " values=" + Arrays.toString(proposal.counts()) + " rows=" + rows);
            for (int i = 0; i < n; i++) {
                int v = i;
                check(solutions.stream().anyMatch(p -> p[v].equals(lo[v])), "Lower end not tight");
                check(solutions.stream().anyMatch(p -> p[v].equals(hi[v])), "Upper end not tight");
            }
        }
    }

    private static boolean holds(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            var sum = ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(point[term.getKey()].multiply(term.getValue()));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static void chain(Random random, int n, int bits, int order) {
        BigInteger high = ONE.shiftLeft(bits);
        var plant = new BigInteger[n];
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < n; i++) {
            plant[i] = new BigInteger(bits, random);
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), high));
            if (i > 0) {
                var a = valueOf(3);
                var b = valueOf((order & 1) == 0 ? -2 : 2);
                var rhs = a.multiply(plant[i - 1]).add(b.multiply(plant[i]));
                rows.add(new ExactLinearProgram.Constraint(Map.of(i - 1, a, i, b), rhs));
                rows.add(new ExactLinearProgram.Constraint(Map.of(i - 1, a.negate(), i, b.negate()), rhs.negate()));
            }
        }
        Collections.shuffle(rows, random);
        var budget = budget(130_000);
        try (var bounds = new CountBounds(n, rows, budget, rows.size())) {
            while (!bounds.step()) {}
            check(!bounds.blocked(), "Rejected planted chain");
            var p = bounds.proposal();
            check(p != null && p.independent().length == 1 && holds(rows, p.counts()), "Bad chain point");
            var lower = bounds.lowerBounds();
            var upper = bounds.upperBounds();
            for (int i = 0; i < n; i++) {
                check(lower[i].compareTo(plant[i]) <= 0 && upper[i].compareTo(plant[i]) >= 0, "Lost wide witness");
                if (n > bits + 1) check(lower[i].equals(upper[i]), "Stride spans the entire box");
            }
        }
        check(budget.reservedBytes() == 0, "Leaked chain");
    }

    private static void unbounded() {
        // 2x - 3y = 1, so x=2+3t and y=1+2t.
        var rows = List.of(
                new ExactLinearProgram.Constraint(Map.of(0, valueOf(2), 1, valueOf(-3)), ONE),
                new ExactLinearProgram.Constraint(Map.of(0, valueOf(-2), 1, valueOf(3)), ONE.negate()));
        BigInteger[] lo = {ZERO, ZERO}, hi = {null, null};
        var pass = new CountRatioForest(lo, hi, rows, budget(1000));
        while (!pass.advance()) {}
        check(pass.publish(lo, hi) != null && lo[0].equals(valueOf(2)) && lo[1].equals(ONE), "Lost infinite ray");
        check(hi[0] == null && hi[1] == null, "Invented upper bound");
    }

    private static void cancellation() {
        var rows = List.of(
                new ExactLinearProgram.Constraint(Map.of(0, valueOf(5), 1, valueOf(7)), valueOf(107)),
                new ExactLinearProgram.Constraint(Map.of(0, valueOf(-5), 1, valueOf(-7)), valueOf(-107)));
        var budget = budget(5000);
        try (var bounds = new CountBounds(2, rows, budget, rows.size())) {
            for (int i = 0; i < 7; i++) check(!bounds.step(), "Unexpected completion");
            budget.cancel();
            try {
                bounds.step();
                throw new AssertionError("Missed cancellation");
            } catch (CancellationException expected) {
                check(!bounds.blocked() && bounds.proposal() == null, "Partial proof escaped");
            }
        }
        check(budget.reservedBytes() == 0, "Leaked interrupted projection");
    }

    private static void startup() {
        // The minimum balanced point omits 'seed'. No firing is then
        // enabled. The order seed, X, Y^n, finish works from the given stock.
        for (int order = 0; order < 24; order++) for (long n = 2; n <= 5; n++) {
            var recipes = new ArrayList<>(List.of(
                    HistoricalFixtures.r("x", Map.of("A", n, "U", 1L), Map.of("B", n, "P", 1L)),
                    HistoricalFixtures.r("y", Map.of("B", 1L), Map.of("A", 1L, "U", 1L, "Q", 1L)),
                    HistoricalFixtures.r("seed", Map.of("raw", 1L), Map.of("U", 1L)),
                    HistoricalFixtures.r("finish", Map.of("A", n, "P", 1L, "Q", n), Map.of("goal", 1L))));
            Collections.shuffle(recipes, new Random(order + 5283973L));
            var stock = Map.of("A", n, "raw", 1L);
            var b = budget(500_000);
            try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "goal", 1, stock,
                    Map.of(), Set.of(), Set.of(), false, true, b, System.nanoTime())) {
                do {
                    while (!search.step()) {}
                    if (!search.paused()) break;
                    search.resume();
                } while (true);
                var plan = search.result();
                check(plan != null && plan.feasible() && !search.infeasible(), "Lost alternate startup");
                check(b.diagnostics().contains("count_ratio_point"), "Did not attempt ratio point");
                check(ONE.equals(plan.initialExact().get("raw")), "Substituted missing startup material");
                var byId = new HashMap<String, GraphRecipe<String>>();
                for (var r : recipes) byId.put(r.id(), r);
                HistoricalFixtures.verify(new HistoricalFixtures.Fixture("startup", recipes, stock, "goal", 1, false),
                        HistoricalFixtures.summary(plan.steps(), byId));
            }
            check(b.reservedBytes() == 0, "Leaked startup search");
        }
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 64L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
}
