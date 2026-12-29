// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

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
        wideCoefficients();
        scarceMemory();
        integerBoxes();
        permutations();
        lifecycle();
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
        Map<Integer, BigInteger> objective = Map.of();
        for (var row : rows) if (row.terms().size() >= n / 2 && row.terms().size() > objective.size() &&
                row.terms().values().stream().allMatch(value -> value.signum() > 0)) objective = row.terms();
        var costs = objective;
        ids.sort(Comparator.<Integer, BigInteger>comparing(i -> costs.getOrDefault(i, ZERO)).reversed()
                .thenComparing(i -> features.get(i).toString()));
        return ids.stream().mapToInt(Integer::intValue).toArray();
    }

    private static void wideCoefficients() {
        var value = ONE.shiftLeft(8192).add(ONE);
        var rows = List.of(
                new ExactLinearProgram.Constraint(Map.of(0, value.negate(), 2, ONE), value.negate()),
                new ExactLinearProgram.Constraint(Map.of(1, value, 2, value), value));
        var lo = filled(3, ZERO);
        var hi = new BigInteger[]{value, ONE, TWO};
        var b = budget(1_000_000, 1L << 20);
        try (var model = CountCanonicalModel.create(rows, lo, hi, b)) {
            if (model == null) throw new AssertionError("Wide exact permutation declined");
            compareRows(rows, model, model.order());
            if (!Arrays.equals(model.restore(model.upper()), hi)) throw new AssertionError("Upper endpoint truncated");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Wide permutation leaked");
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
            compareRows(rows, model, order);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Sparse permutation leaked");
    }

    private static void compareRows(List<ExactLinearProgram.Constraint> rows, CountCanonicalModel model, int[] order) {
        int n = order.length;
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

    private static List<ExactLinearProgram.Constraint> randomRows(Random random, int n, int m, int sample) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int r = 0; r < m; r++) {
            var terms = new TreeMap<Integer, BigInteger>();
            var scale = sample % 5 == 0 && r % 3 == 0 ? TEN.pow(70) : ONE;
            for (int i = 0; i < n; i++) {
                int v = random.nextInt(11) - 5;
                if (v != 0) terms.put(i, valueOf(v).multiply(scale));
            }
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf(random.nextInt(25) - 12).multiply(scale)));
        }
        return rows;
    }

    private static boolean fits(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            var sum = ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static void integerBoxes() {
        var random = new Random(701091);
        long points = 0;
        for (int sample = 0; sample < 2500; sample++) {
            int n = 1 + random.nextInt(8);
            var lo = new BigInteger[n];
            var hi = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                lo[i] = valueOf(random.nextInt(3));
                hi[i] = lo[i].add(valueOf(random.nextInt(sample % 2 == 0 ? 2 : 3)));
            }
            var rows = randomRows(random, n, random.nextInt(15), sample);
            var budget = budget(20_000_000, 64L << 20);
            try (var model = CountCanonicalModel.create(rows, lo, hi, budget)) {
                if (model == null || budget.reservedBytes() <= 0 || model.restore(null) != null)
                    throw new AssertionError("Missing canonical view");
                int[] order = textOrder(rows, n);
                if (!Arrays.equals(order, model.order())) throw new AssertionError("Column order");
                compareRows(rows, model, order);
                BigInteger[] low = model.lower(), high = model.upper(), point = model.lower();
                for (int i = 0; i < n; i++)
                    if (!low[i].equals(lo[order[i]]) || !high[i].equals(hi[order[i]]))
                        throw new AssertionError("Bound mapping");
                while (true) {
                    points++;
                    var restored = model.restore(point);
                    if (fits(model.rows(), point) != fits(rows, restored)) throw new AssertionError("Changed assignment");
                    for (int i = 0; i < n; i++)
                        if (!restored[order[i]].equals(point[i])) throw new AssertionError("Inverse mapping");
                    int i = 0;
                    while (i < n && point[i].equals(high[i])) { point[i] = low[i]; i++; }
                    if (i == n) break;
                    point[i] = point[i].add(ONE);
                }
                model.order()[0] = -1;
                model.lower()[0] = ONE.negate();
                if (model.order()[0] < 0 || model.lower()[0].signum() < 0) throw new AssertionError("Aliased model");
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Box leak");
        }
        System.out.println("Canonical integer assignments=" + points);
    }

    private static void permutations() {
        var random = new Random(701092);
        for (int sample = 0; sample < 1000; sample++) {
            int n = 2 + random.nextInt(10);
            var lo = filled(n, ZERO);
            var hi = filled(n, ONE);
            var rows = randomRows(random, n, 10, sample);
            rows.removeIf(r -> r.terms().values().stream().allMatch(v -> v.signum() > 0));
            // Distinct costs remove dependence on the input order.
            var costs = new TreeMap<Integer, BigInteger>();
            var ids = new ArrayList<Integer>();
            for (int i = 0; i < n; i++) { costs.put(i, valueOf(i + 1)); ids.add(i); }
            rows.add(new ExactLinearProgram.Constraint(costs, valueOf(n * n)));
            Collections.shuffle(ids, random);
            var mapped = new ArrayList<ExactLinearProgram.Constraint>();
            for (var row : rows) {
                var terms = new TreeMap<Integer, BigInteger>();
                row.terms().forEach((k, v) -> terms.put(ids.get(k), v));
                mapped.add(new ExactLinearProgram.Constraint(terms, row.upper()));
            }
            Collections.shuffle(mapped, random);
            var budget = budget(20_000_000, 64L << 20);
            try (var a = CountCanonicalModel.create(rows, lo, hi, budget);
                 var b = CountCanonicalModel.create(mapped, lo, hi, budget)) {
                if (a == null || b == null || !a.rows().equals(b.rows())) throw new AssertionError("Renamed columns");
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Renaming leak");
        }
    }

    private static BigInteger[] filled(int n, BigInteger value) {
        var array = new BigInteger[n];
        Arrays.fill(array, value);
        return array;
    }

    private static PlanningBudget budget(long work, long memory) {
        return new PlanningBudget(0, work, memory, () -> false, System::nanoTime);
    }

    private static void lifecycle() {
        var lo = filled(30, ZERO);
        var hi = filled(30, ONE);
        var rows = randomRows(new Random(122), 30, 60, 5);
        for (int kind = 0; kind < 6; kind++) {
            var low = lo.clone();
            var high = hi.clone();
            switch (kind) {
                case 0 -> high[0] = null;
                case 1 -> low[0] = ONE.negate();
                case 2 -> low[0] = TWO;
                case 3 -> high[0] = ONE.shiftLeft(4097);
                case 4 -> low[0] = null;
                case 5 -> high = new BigInteger[0];
            }
            var budget = budget(20_000_000, 64L << 20);
            try (var model = CountCanonicalModel.create(rows, low, high, budget)) {
                if (model != null) {
                    if (kind == 2 || kind == 4 || kind == 5) throw new AssertionError("Malformed domain accepted");
                    int[] order = model.order();
                    var actualLow = model.lower();
                    var actualHigh = model.upper();
                    for (int i = 0; i < order.length; i++)
                        if (!Objects.equals(low[order[i]], actualLow[i]) || !Objects.equals(high[order[i]], actualHigh[i]))
                            throw new AssertionError("Domain truncated");
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Declined box leak");
        }
        for (int after : new int[]{0, 1, 2, 5, 10, 30, 100, 300, 1000, 5000})
            for (long bytes : new long[]{1024, 16384, 65536, 1L << 20, 64L << 20}) {
                var calls = new AtomicInteger();
                var budget = new PlanningBudget(0, 20_000_000, bytes, () -> calls.incrementAndGet() > after, System::nanoTime);
                try (var model = CountCanonicalModel.create(rows, lo, hi, budget)) {
                    if (model != null) model.close();
                } catch (CancellationException expected) {}
                if (budget.reservedBytes() != 0) throw new AssertionError("Cancellation leak");
            }
        var calibration = budget(20_000_000, 64L << 20);
        try (var model = CountCanonicalModel.create(rows, lo, hi, calibration)) {
            if (model == null) throw new AssertionError("Canonicalization unavailable");
        }
        if (calibration.reservedBytes() != 0) throw new AssertionError("Calibration leak");
        long required = calibration.searchWork();
        for (long cap : new long[]{100, 16_384, 32_768, 65_536, 200_000, 1_000_000, required - 1, required}) {
            var budget = budget(cap, 64L << 20);
            try (var model = CountCanonicalModel.create(rows, lo, hi, budget)) {
                if (model == null || budget.searchWork() != required || required > cap)
                    throw new AssertionError("Canonicalization did not use its measured request cost");
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT || cap >= required) throw stop;
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Budget-boundary leak");
        }
        var budget = budget(20_000_000, 64L << 20);
        try (var model = CountCanonicalModel.create(randomRows(new Random(141), 30, 10, 1), lo, hi, budget)) {
            long held = budget.reservedBytes();
            budget.cancel();
            try {
                model.restore(lo);
                throw new AssertionError("Restore ignored cancellation");
            } catch (CancellationException expected) {}
            if (budget.reservedBytes() != held) throw new AssertionError("Ownership changed");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Restore leak");
        var interrupted = budget(20_000_000, 64L << 20);
        Thread.currentThread().interrupt();
        try (var ignored = CountCanonicalModel.create(rows, lo, hi, interrupted)) {
            throw new AssertionError("Interrupt ignored");
        } catch (CancellationException expected) {
        } finally { Thread.interrupted(); }
        if (interrupted.reservedBytes() != 0) throw new AssertionError("Interrupt leak");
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
