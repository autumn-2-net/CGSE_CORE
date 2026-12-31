// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Check every returned explanation, not just the root flag. The oracle
 * evaluates guarded implications directly, without using CountConflict.
 */
public final class CountGuardDifferentialTest {
    private static final int N = 4;
    private static final long SEED = 0x7eaf520dL;
    private record Row(int[] a, int rhs) {
        boolean ok(int[] x) { return dot(a, x) <= rhs; }
        ExactLinearProgram.Constraint export() {
            Map<Integer, BigInteger> terms = new LinkedHashMap<>();
            for (int i = 0; i < N; i++) if (a[i] != 0) terms.put(i, BigInteger.valueOf(a[i]));
            return new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(rhs));
        }
        public String toString() { return Arrays.toString(a) + "<=" + rhs; }
    }
    private record Guard(int id, Row row) {
        boolean ok(int[] x) { return x[id] == 0 || row.ok(x); }
        CountConflict export() { return new CountGuard(id, row.export()).conflict(); }
    }
    private static int dot(int[] a, int[] x) {
        int sum = 0;
        for (int i = 0; i < N; i++) sum += a[i] * x[i];
        return sum;
    }
    private static int[] corner(int code) {
        int[] v = new int[N];
        for (int i = 0; i < N; i++, code /= 3) v[i] = code % 3;
        return v;
    }
    private static Row row(Random r, int[] v, int slack) {
        int[] a = new int[N];
        do {
            for (int i = 0; i < N; i++) a[i] = r.nextInt(5) - 2;
        } while (Arrays.stream(a).allMatch(k -> k == 0));
        return new Row(a, dot(a, v) + slack);
    }
    private static Row bound(int key, int coefficient, int rhs) {
        int[] a = new int[N];
        a[key] = coefficient;
        return new Row(a, rhs);
    }
    private static int closures, carried, learned, tested, open, decoded;
    public static void main(String[] args) {
        for (boolean save : new boolean[] {false, true}) {
            closures = carried = learned = tested = open = decoded = 0;
            for (int k = 0; k < 128; k++) run(k, save);
            if ((carried > 0) != save || closures == 0 || learned == 0 || decoded == 0 || open == 0)
                throw new AssertionError("probe did not exercise intended paths, save=" + save);
        }
        retainedClauses();
    }

    private static void retainedClauses() {
        // An initially undecided pair must wake up once x0 is forced on.
        // The other independent implications are already represented by
        // rows. Rechecking all of them after each bound is quadratic.
        int n = 2048;
        var inputs = new ArrayList<ExactLinearProgram.Constraint>();
        var clauses = new ArrayList<CountConflict>();
        clauses.add(new CountConflict(List.of(CountConflict.bound(0, BigInteger.ONE, true),
                CountConflict.bound(1, BigInteger.ONE, true))));
        for (int i = 0; i < n; i++) {
            inputs.add(CountConflict.bound(i, BigInteger.TEN, false));
            clauses.add(new CountConflict(List.of(CountConflict.bound(i, BigInteger.TWO, true))));
        }
        inputs.add(CountConflict.bound(0, BigInteger.ONE, true));
        var published = List.copyOf(clauses);
        var b = new PlanningBudget(0, 1_000_000, 8L << 20, () -> false, System::nanoTime);
        try (var bounds = new CountBounds(n, inputs, b, inputs.size())) {
            bounds.learn(published);
            long held = b.availableBytes();
            b.reserve(held);
            try {
                // A rejected complement is still eligible after pressure.
                bounds.step();
                bounds.step();
            } finally {
                b.release(held);
            }
            do {
                bounds.learn(published);
            } while (!bounds.step());
            if (bounds.blocked() || bounds.declined() || !BigInteger.ONE.equals(bounds.lowerBounds()[0]))
                throw new AssertionError("rejected feasible independent clauses");
            var upper = bounds.upperBounds();
            for (int i = 0; i < n; i++) {
                var expected = i == 1 ? BigInteger.ZERO : BigInteger.ONE;
                if (!expected.equals(upper[i])) throw new AssertionError("lost implication for x" + i);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("clause state leak");
    }

    private static void run(int k, boolean save) {
        var random = new Random(SEED + 104729L * k);
        int[] p = corner(random.nextInt(81));
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < N; i++) rows.add(bound(i, 1, 2));
        // Proportional conversions exercise chained/grouped capacity row generation.
        if ((k & 3) == 0) {
            p = new int[]{1, 1, 0, 0};
            rows.add(new Row(new int[]{2, 2, 0, 0}, 4));
            rows.add(new Row(new int[]{-1, 0, 1, 0}, 0));
            rows.add(new Row(new int[]{0, -1, 0, 1}, 0));
        }
        for (int i = 0; i < 5; i++) rows.add(row(random, p, random.nextInt(3)));
        var guards = new ArrayList<Guard>();
        for (int i = 0; i < N; i++) guards.add(new Guard(i, row(random, p, p[i] == 0 ? -1 : 0)));
        Collections.shuffle(rows, random);
        var split = new ArrayList<Row>();
        split.add(row(random, p, 0));
        split.add(row(random, p, k % 2 == 0 ? 0 : -1));
        if (k % 4 == 1) split.add(bound(1, -1, -3));
        else split.add(row(random, p, k % 4 == 3 ? -1 : 0));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, save ? 1_000_000 : 0, 64L << 20,
                () -> false, System::nanoTime);
        b.enableMetrics();
        var rules = guards.stream().map(Guard::export).toList();
        var parentRows = new ArrayList<>(rows.stream().map(Row::export).toList());
        parentRows.add(split.get(0).export());
        CountBounds.Seed inherited;
        try (var parent = new CountBounds(N, parentRows, b, rows.size())) {
            parent.learn(rules.subList(0, 2));
            for (int step = 0; step < (k % 2 == 0 ? 6 : 1000) && !parent.step(); step++) {}
            if (parent.blocked()) throw new AssertionError("parent contains witness case=" + k);
            inherited = parent.snapshot();
        }
        if (inherited != null) carried++;
        // The global prefix may be reordered, extended or changed. A removed
        // row and a changed assumption must invalidate inherited reasoning.
        if (k % 5 == 0) rows.removeIf(x -> Arrays.stream(x.a()).anyMatch(c -> c < 0));
        if (k % 7 == 0) split.set(0, row(random, p, 0));
        if (k % 3 == 0) rows.add(row(random, p, 1));
        Collections.reverse(rows);
        var input = new ArrayList<>(rows.stream().map(Row::export).toList());
        split.forEach(x -> input.add(x.export()));
        var detail = "case=" + k + " rows=" + rows + " split=" + split + " guards=" + guards;
        try (var seed = inherited; var child = new CountBounds(N, input, b, rows.size(), seed)) {
            child.learn(rules);
            while (!child.step()) {}
            learned += child.usedConflicts().size();
            BigInteger[] lo = child.lowerBounds(), hi = child.upperBounds();
            var support = child.conflictingAssumptions();
            if (child.blocked()) {
                closures++;
                if (support != null) {
                    decoded++;
                    if (support.length() > split.size()) throw new AssertionError("out-of-range " + detail);
                }
            }
            boolean sawLocalWitness = false;
            for (int j = 0; j < 81; j++) {
                int[] x = corner(j);
                if (!rows.stream().allMatch(a -> a.ok(x)) || !guards.stream().allMatch(g -> g.ok(x))) continue;
                boolean local = true, satisfiesReason = true;
                for (int i = 0; i < split.size(); i++) if (!split.get(i).ok(x)) {
                    local = false;
                    if (support == null || support.get(i)) satisfiesReason = false;
                }
                if (child.blocked() && satisfiesReason)
                    throw new AssertionError("invalid explanation " + support + " witness=" + Arrays.toString(x) + " " + detail);
                if (local) {
                    sawLocalWitness = true;
                    for (int i = 0; i < N; i++) if (lo[i].intValueExact() > x[i] ||
                            hi[i] != null && hi[i].intValueExact() < x[i])
                        throw new AssertionError("pruned witness " + Arrays.toString(x) + " " + detail);
                }
            }
            if (sawLocalWitness) open++;
            tested++;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + detail);
        }
    }
}
