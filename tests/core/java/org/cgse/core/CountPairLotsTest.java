// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import org.cgse.core.CountPairLots.Column;
import org.cgse.core.CountPairLots.Mix;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Independent finite enumeration and very large integral endpoints. */
public final class CountPairLotsTest {
    public static void main(String[] args) {
        enumerate();
        wide();
        credit();
        shifted();
        System.out.println("CountPairLotsTest passed");
    }

    private static Column col(int id, long x, long y) {
        return new Column(id, valueOf(x), valueOf(y));
    }

    private static void enumerate() {
        var vectors = new ArrayList<Column>();
        for (int x = 0; x <= 2; x++) for (int y = 0; y <= 2; y++)
            if (x + y != 0) vectors.add(col(vectors.size(), x, y));
        for (var a : vectors) for (var b : vectors) for (var c : vectors) {
            boolean parallel = a.det(b).signum() == 0;
            if (parallel && a.det(c).signum() == 0) continue;
            var pivot = parallel ? b : c;
            int[][] low = new int[11][11], high = new int[11][11];
            for (int i = 1; i <= 10; i++) for (int j = 1; j <= 10; j++) for (int k = 1; k <= 10; k++) {
                int x = i * a.x().intValue() + j * b.x().intValue() + k * c.x().intValue();
                int y = i * a.y().intValue() + j * b.y().intValue() + k * c.y().intValue();
                if (x > 10 || y > 10) continue;
                int t = parallel ? j : k;
                if (low[x][y] == 0 || t < low[x][y]) low[x][y] = t;
                high[x][y] = Math.max(high[x][y], t);
            }
            for (int x = 1; x <= 10; x++) for (int y = 1; y <= 10; y++) {
                var demand = col(-1, x, y);
                var ends = CountPairLots.fit(a, b, c, demand);
                if (ends == null) {
                    if (low[x][y] != 0) throw new AssertionError(List.of(a, b, c, demand));
                    continue;
                }
                verify(vectors, ends.first(), demand);
                if (ends.first().third() != pivot.id() || ends.first().z().intValueExact() != low[x][y])
                    throw new AssertionError(ends);
                if (ends.last() == null) {
                    if (high[x][y] != low[x][y]) throw new AssertionError(ends);
                } else {
                    verify(vectors, ends.last(), demand);
                    if (ends.last().z().intValueExact() != high[x][y] || high[x][y] == low[x][y])
                        throw new AssertionError(ends);
                }
            }
        }
    }

    private static void verify(List<Column> vectors, Mix m, Column demand) {
        var a = vectors.get(m.first());
        var b = vectors.get(m.second());
        var c = vectors.get(m.third());
        if (m.x().signum() <= 0 || m.y().signum() <= 0 || m.z().signum() <= 0 ||
                !a.x().multiply(m.x()).add(b.x().multiply(m.y())).add(c.x().multiply(m.z())).equals(demand.x()) ||
                !a.y().multiply(m.x()).add(b.y().multiply(m.y())).add(c.y().multiply(m.z())).equals(demand.y()))
            throw new AssertionError(m);
    }

    private static void wide() {
        long n = Long.MAX_VALUE;
        var a = col(0, n, 1);
        var b = col(1, 1, n);
        var c = col(2, n - 2, n - 3);
        var t = ONE.shiftLeft(180);
        var demand = new Column(-1, valueOf(n).add(ONE).multiply(t).add(c.x()),
                valueOf(n).add(ONE).multiply(t).add(c.y()));
        var ends = CountPairLots.fit(a, b, c, demand);
        verify(List.of(a, b, c), ends.first(), demand);
        verify(List.of(a, b, c), ends.last(), demand);
        if (!ends.first().x().equals(t) || !ends.first().y().equals(t)) throw new AssertionError(ends);
    }

    private static void shifted() {
        // The four producers in this order can run 6, 13, 21, 2 times.
        // A total of 672 units is necessary, with 92 prepaid as A and B.
        var rules = new ArrayList<GraphRecipe<String>>();
        for (int[] pair : new int[][] { { 1, 10 }, { 2, 11 }, { 9, 6 }, { 7, 8 } }) {
            String id = "mix" + rules.size();
            rules.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("R", pair[0] + pair[1])),
                    Map.of("A", (long) pair[0], "B", (long) pair[1])));
        }
        rules.add(new GraphRecipe<>("join", "join", List.of(new GraphRecipe.Slot<>("A", 10),
                new GraphRecipe.Slot<>("B", 11)), Map.of("T", 1L)));
        for (int rotation = 0; rotation < rules.size(); rotation++) {
            Collections.rotate(rules, 1);
            for (int gap : new int[] { 0, 1, 7 }) {
                var stock = Map.of("A", 85L, "B", 7L, "R", 580L - gap);
                var b = new PlanningBudget(0, 32_000, 32_000, 8192, 16L << 20, () -> false, System::nanoTime, true);
                try (var trial = new BalanceTrial<>(new GraphCompiler<>(rules), "T", 32, stock, Set.of(), false,
                        true, b, System.nanoTime())) {
                    while (!trial.step()) {}
                    var plan = trial.result();
                    if (plan == null || plan.feasible() != (gap == 0) ||
                            !plan.missingExact().equals(gap == 0 ? Map.of() : Map.of("R", valueOf(gap))))
                        throw new AssertionError("lost stock or order " + rotation + "/" + gap);
                    var initial = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", 32, plan.seeds());
                    if (!initial.equals(Map.of("A", valueOf(85), "B", valueOf(7), "R", valueOf(580))))
                        throw new AssertionError(initial);
                    PlanVerifier.verifyRuntimeInventory(new GraphPlan<>("T", 32, false, plan.steps(),
                            plan.recipes(), initial, plan.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
                }
                if (b.reservedBytes() != 0) throw new AssertionError("schedule leak");
            }
        }
    }

    private static void credit() {
        // R -> A+B, A+B -> T. Existing pairs are worth exactly one raw each.
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        for (String key : List.of("T", "R", "A", "B", "F")) {
            var row = new BalancedFlow.Material<>(key);
            row.index = rows.size();
            rows.add(row);
        }
        rows.get(0).term(1, ONE);
        rows.get(1).term(0, ONE.negate());
        rows.get(1).raw = rows.get(4).raw = true;
        for (int i : List.of(2, 3)) {
            rows.get(i).term(0, ONE);
            rows.get(i).term(1, ONE.negate());
        }
        if (!proved(rows, 3) || proved(rows, 4)) throw new AssertionError("prepaid stock");
        // A different free purchase may fund the very same output.
        // It must invalidate even the unit lower bound on R.
        rows.get(4).term(2, ONE.negate());
        rows.get(0).term(2, ONE);
        if (proved(rows, 1)) throw new AssertionError("inactive alternative ignored");
    }

    private static boolean proved(List<BalancedFlow.Material<String>> rows, int amount) {
        var b = new PlanningBudget(0, 100_000, 100_000, 8192, 16L << 20, () -> false, System::nanoTime, true);
        var counts = new BigInteger[] { valueOf(4), valueOf(5), ZERO };
        boolean proved;
        try (var p = CountCreditProof.withInventory(rows, 1, Map.of("R", 1L, "A", 1L, "B", 1L),
                valueOf(5), valueOf(amount), counts, b)) {
            while (!p.done()) { b.check(); p.advance(); }
            proved = p.proved();
        }
        if (b.reservedBytes() != 0) throw new AssertionError("price proof leak");
        return proved;
    }
}
