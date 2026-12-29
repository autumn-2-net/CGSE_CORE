// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Enumerate original and restored integer boxes independently of any search strategy. */
public final class CountPresolveOracleTest {
    public static void main(String[] args) {
        long chain = chain();
        wideImplications();
        capacityChain();
        disjointCovers();
        var random = new Random(1211017);
        int feasible = 0, impossible = 0;
        for (int sample = 0; sample < 384; sample++) {
            int n = 2 + random.nextInt(5);
            var low = new BigInteger[n];
            var high = new BigInteger[n];
            var planted = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                low[i] = random.nextInt(5) == 0 ? ONE : ZERO;
                high[i] = low[i].add(valueOf(random.nextInt(4) == 0 ? random.nextInt(3) : 1));
                planted[i] = low[i].add(valueOf(random.nextInt(high[i].subtract(low[i]).intValueExact() + 1)));
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < n + 2; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                var rhs = ZERO;
                for (int i = 0; i < n; i++) {
                    int coefficient = random.nextInt(7) - 3;
                    if (coefficient == 0 || random.nextBoolean()) continue;
                    terms.put(i, valueOf(coefficient));
                    rhs = rhs.add(valueOf(coefficient).multiply(planted[i]));
                }
                if (terms.isEmpty()) continue;
                if (sample % 2 == 0 && r == 0) rhs = rhs.subtract(ONE);
                if (r % 3 == 0) equality(rows, terms, rhs);
                else rows.add(new ExactLinearProgram.Constraint(terms, rhs));
            }
            var original = points(rows, low, high);
            if (original.isEmpty()) impossible++;
            else feasible++;
            for (int order = 0; order < 2; order++) {
                Collections.shuffle(rows, random);
                var budget = budget(2_000_000);
                try (var reduction = new CountReduction(rows, low, high, budget, order != 0)) {
                    reduction.retainStrideView();
                    reduction.strengthenCapacities();
                    CountFrontierChecks.finish(budget, order == 0 ? 1 : 113, reduction::step);
                    var restored = new HashSet<List<BigInteger>>();
                    if (!reduction.infeasible()) {
                        for (var x : points(reduction.rows(), reduction.lower(), reduction.upper()))
                            restored.add(List.of(reduction.expand(x.toArray(BigInteger[]::new))));
                    }
                    if (!original.equals(restored)) throw new AssertionError("Reduction changed points " + sample);
                    var stride = reduction.stride();
                    if (stride != null) {
                        restored.clear();
                        for (var x : points(stride.rows(), stride.lower(), stride.upper()))
                            restored.add(List.of(stride.expand(x.toArray(BigInteger[]::new))));
                        if (!original.equals(restored)) throw new AssertionError("Stride changed points " + sample);
                    }
                } finally {
                    if (budget.reservedBytes() != 0) throw new AssertionError("Reduction leaked");
                }
            }
        }
        if (impossible == 0 || feasible == 0) throw new AssertionError("Incomplete domain controls");
        System.out.println("Presolve boxes=" + (feasible + impossible) + " feasible=" + feasible +
                " impossible=" + impossible + " orders=2 singleton_chain_work=" + chain);
    }

    private static Set<List<BigInteger>> points(List<ExactLinearProgram.Constraint> rows,
                                                 BigInteger[] low, BigInteger[] high) {
        var result = new HashSet<List<BigInteger>>();
        for (int i = 0; i < low.length; i++) if (low[i].compareTo(high[i]) > 0) return result;
        var point = low.clone();
        while (true) {
            boolean valid = true;
            for (var row : rows) {
                var sum = ZERO;
                for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
                if (sum.compareTo(row.upper()) > 0) { valid = false; break; }
            }
            if (valid) result.add(List.of(point.clone()));
            int i = 0;
            while (i < low.length && point[i].equals(high[i])) {
                point[i] = low[i];
                i++;
            }
            if (i == low.length) return result;
            point[i] = point[i].add(ONE);
        }
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 32L << 20, () -> false, System::nanoTime);
    }

    private static void equality(List<ExactLinearProgram.Constraint> rows, Map<Integer, BigInteger> terms, BigInteger rhs) {
        rows.add(new ExactLinearProgram.Constraint(terms, rhs));
        var opposite = new LinkedHashMap<Integer, BigInteger>();
        terms.forEach((k, v) -> opposite.put(k, v.negate()));
        rows.add(new ExactLinearProgram.Constraint(opposite, rhs.negate()));
    }

    // x0 + x1 + x2 <= 1, last <= ... <= x0. A joint demand of
    // two units is impossible even though every upper endpoint is one.
    private static void capacityChain() {
        int n = 611, last = 44;
        var constraints = new ArrayList<ExactLinearProgram.Constraint>();
        constraints.add(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE, 2, ONE), ONE));
        for (int i = 3; i <= last; i++)
            constraints.add(new ExactLinearProgram.Constraint(Map.of(i == 3 ? 0 : i - 1, ONE.negate(), i, ONE), ZERO));
        var witness = new BigInteger[n];
        Arrays.fill(witness, ZERO);
        witness[1] = ONE;
        for (int order = 0; order < 2; order++) {
            Collections.reverse(constraints);
            for (int demand : new int[]{1, 2}) {
                var rows = new ArrayList<>(constraints);
                rows.add(new ExactLinearProgram.Constraint(Map.of(1, ONE.negate(), 2, ONE.negate(),
                        last, ONE.negate()), valueOf(-demand)));
                var budget = budget(24_000);
                try (var bounds = new CountBounds(n, rows, budget, constraints.size())) {
                    CountFrontierChecks.finish(budget, 1, bounds::step);
                    if (bounds.blocked() != (demand == 2)) throw new AssertionError("joint capacity");
                    if (bounds.blocked()) {
                        if (!BitSet.valueOf(new long[]{1}).equals(bounds.conflictingAssumptions()))
                            throw new AssertionError("local demand escaped the capacity proof");
                    } else {
                        for (var row : rows) if (!CountBounds.holds(row, witness, budget))
                            throw new AssertionError("invalid fixture");
                        for (var row : bounds.tightened()) if (!CountBounds.holds(row, witness, budget))
                            throw new AssertionError("lost capacity witness");
                    }
                }
                if (budget.reservedBytes() != 0) throw new AssertionError("capacity memory");
            }
        }
    }

    private static void disjointCovers() {
        int groups = 192, n = 3 * groups;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var point = new BigInteger[n];
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        Arrays.fill(low, ZERO);
        Arrays.fill(high, TWO);
        for (int k = 0; k < n; k += 3) {
            high[k + 2] = ONE;
            point[k] = ZERO;
            point[k + 1] = point[k + 2] = ONE;
            rows.add(new ExactLinearProgram.Constraint(Map.of(k, ONE, k + 1, ONE), ONE));
            rows.add(new ExactLinearProgram.Constraint(Map.of(k, ONE.negate(), k + 1, ONE.negate(), k + 2, ONE.negate()),
                    TWO.negate()));
        }
        for (int order = 0; order < 2; order++) {
            Collections.reverse(rows);
            var budget = budget(90_000);
            try (var reduction = new CountReduction(rows, low, high, budget)) {
                CountFrontierChecks.finish(budget, 41, reduction::step);
                if (reduction.infeasible() || reduction.variables() > 2 * groups)
                    throw new AssertionError("disjoint covers did not eliminate their saturated pair");
                var reduced = Arrays.stream(reduction.representatives()).mapToObj(i -> point[i]).toArray(BigInteger[]::new);
                for (var row : reduction.rows())
                    if (!CountBounds.holds(row, reduced, budget)) throw new AssertionError("projected witness");
                if (!Arrays.equals(point, reduction.expand(reduced))) throw new AssertionError("alias restoration");
                System.out.println("disjoint covers=" + groups + " work=" + budget.searchWork());
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("cover memory");
        }
    }

    private static long chain() {
        int n = 41;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, TEN);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = n - 1; i > 0; i--) equality(rows, Map.of(i, ONE, i - 1, ONE.negate()), ZERO);
        equality(rows, Map.of(0, ONE), TWO);
        var budget = budget(4_000);
        try (var search = new CountResiduePresolve(rows, low, high, budget)) {
            CountFrontierChecks.finish(budget, 1, search::step);
            if (!Arrays.equals(search.lower(), search.upper()) || Arrays.stream(search.lower()).anyMatch(x -> !x.equals(TWO)))
                throw new AssertionError("Lost fixed value at the opposite end of the chain");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Residue memory leaked");
        return budget.nodes();
    }

    private static void wideImplications() {
        int n = 611, x = 2, y = n - 1;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ZERO);
        high[x] = high[y] = ONE;
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) terms.put(i, ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        equality(rows, terms, ONE);
        for (boolean same : new boolean[]{false, true}) {
            if (same) equality(rows, Map.of(x, ONE, y, ONE.negate()), ZERO);
            var budget = budget(4_000);
            try (var search = new CountImplications(rows, low, high, budget)) {
                CountFrontierChecks.finish(budget, 1, search::step);
                if (search.infeasible() != same) throw new AssertionError("Wrong literal mapping");
                if (!same && !points(search.cuts(), low, high).containsAll(points(rows, low, high)))
                    throw new AssertionError("Feasible completion excluded");
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Implication memory leaked");
        }
    }
}
