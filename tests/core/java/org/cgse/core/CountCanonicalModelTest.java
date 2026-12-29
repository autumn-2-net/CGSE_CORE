// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Coordinate order is optional. Both representations retain the actual LP premises. */
public final class CountCanonicalModelTest {

    public static void main(String[] args) {
        var random = new Random(612927);
        for (int r = 0; r < 160; r++) {
            int n = 3 + random.nextInt(20);
            var lo = new BigInteger[n];
            var hi = new BigInteger[n];
            Arrays.fill(lo, ZERO);
            Arrays.fill(hi, ONE);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int j = 0; j < 7; j++) {
                var a = new HashMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    if (j != 0 && random.nextBoolean()) continue;
                    long weight = r % 2 == 0 && j == 0 ? 1 : random.nextBoolean() ? 12 : 120;
                    if (j == 0 || random.nextBoolean()) a.put(i, valueOf(weight));
                    else a.put(i, valueOf(-weight));
                }
                rows.add(new ExactLinearProgram.Constraint(a, random.nextBoolean() ? TWO : valueOf(20)));
            }
            // The first row is positive and spans the box. Cost ties
            // exercise prefix comparisons including negative coefficients.
            var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
            try (var model = CountCanonicalModel.create(rows, lo, hi, budget)) {
                if (model == null) throw new AssertionError("small box refused");
                if (!Arrays.equals(model.order(), textOrder(rows, n))) throw new AssertionError("changed column order");
                var order = model.order();
                var x = new BigInteger[n];
                for (int i = 0; i < n; i++) x[i] = valueOf(order[i]);
                var restored = model.restore(x);
                for (int i = 0; i < n; i++)
                    if (!restored[i].equals(valueOf(i))) throw new AssertionError("wrong inverse");
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("permutation leak");
        }
        sparseRows();
        scarceMemory();
    }

    private static int[] textOrder(List<ExactLinearProgram.Constraint> rows, int n) {
        var features = new ArrayList<List<String>>();
        for (int i = 0; i < n; i++) features.add(new ArrayList<>());
        for (var row : rows) {
            String shape = row.upper() + ":" + row.terms().values().stream().sorted().toList();
            row.terms().forEach((k, v) -> features.get(k).add(v + ":" + shape));
        }
        for (var list : features) Collections.sort(list);
        var ids = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) ids.add(i);
        ids.sort(Comparator.<Integer, BigInteger>comparing(rows.get(0).terms()::get).reversed()
                .thenComparing(i -> features.get(i).toString()));
        return ids.stream().mapToInt(Integer::intValue).toArray();
    }

    private static void sparseRows() {
        int n = 601;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < 2200; i++) {
            int j = i % n;
            rows.add(new ExactLinearProgram.Constraint(
                    Map.of(j, valueOf(i % 5 - 2), (j + 1) % n, i % 2 == 0 ? ONE : ONE.negate()), valueOf(i % 13)));
        }
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
        try (var model = CountCanonicalModel.create(rows, lo, hi, budget)) {
            if (model == null) throw new AssertionError("Sparse model refused");
            int[] order = model.order();
            int[] inverse = new int[n];
            for (int i = 0; i < n; i++) inverse[order[i]] = i;
            var expected = new ArrayList<ExactLinearProgram.Constraint>();
            for (var row : rows) {
                var terms = new HashMap<Integer, BigInteger>();
                row.terms().forEach((key, value) -> terms.put(inverse[key], value));
                expected.add(new ExactLinearProgram.Constraint(terms, row.upper()));
            }
            expected.sort((a, b) -> {
                for (int i = 0; i < n; i++) {
                    int cmp = a.terms().getOrDefault(i, ZERO).compareTo(b.terms().getOrDefault(i, ZERO));
                    if (cmp != 0) return cmp;
                }
                return a.upper().compareTo(b.upper());
            });
            if (!model.rows().equals(expected)) throw new AssertionError("Sparse order differs from dense order");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Sparse permutation leaked");
    }

    private static void scarceMemory() {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var first = new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, ONE), TWO);
        rows.add(first);
        var lo = new BigInteger[]{ZERO, ZERO};
        var hi = new BigInteger[]{ONE, ONE};
        var b = new PlanningBudget(0, 100_000, 1L << 20, () -> false, System::nanoTime);
        long held = b.availableBytes() - 512;
        b.reserve(held);
        try {
            try (var declined = CountCanonicalModel.create(rows, lo, hi, b);
                 var model = CountCanonicalModel.unchanged(rows, lo, hi, b)) {
                if (declined != null || model == null) throw new AssertionError("LP must fit without sorting");
                rows.clear();
                hi[0] = ZERO;
                if (model.rows().get(0) != first || !model.upper()[0].equals(ONE) ||
                        !Arrays.equals(model.order(), new int[]{0, 1})) throw new AssertionError("mutable projection");
                long spare = b.availableBytes();
                b.reserve(spare);
                try (var unavailable = CountCanonicalModel.unchanged(model.rows(), lo, hi, b)) {
                    if (unavailable != null) throw new AssertionError("uncharged representation");
                } finally {
                    b.release(spare);
                }
            }
        } finally {
            b.release(held);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("identity leak");
    }
}
