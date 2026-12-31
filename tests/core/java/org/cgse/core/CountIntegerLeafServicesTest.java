// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Isolated leaf searches must work without paying for a disabled sibling. */
public final class CountIntegerLeafServicesTest {
    private static final String TREE = "count_lp_lcg", HINT = "count_lp_repair_hint";
    private static final String NEAR = "count_lp_proximity", CORE = "count_lp_core";

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            lp(reverse, Set.of(TREE, NEAR), CORE, false);
            lp(reverse, Set.of(TREE, CORE), NEAR, false);
            lp(reverse, Set.of(TREE, HINT), null, false);
            lp(reverse, Set.of(TREE, CORE, NEAR), null, false);
            lp(reverse, Set.of(), NEAR, false);
            lp(reverse, Set.of(TREE), null, true);
            for (boolean enabled : List.of(false, true)) {
                lattice(reverse, enabled);
                vector(12, reverse, enabled);
            }
        }
        vector(16, true, false);
        numericalMiss();
        System.out.println("Independent LP repairs, disabled leaves, cancellation and local scope passed");
    }

    private static PlanningBudget budget(Set<String> off) {
        var b = new PlanningBudget(0, 2_000_000, 16L << 20, () -> false, System::nanoTime).disableAlgorithms(off);
        b.enableAlgorithmMetrics();
        return b;
    }

    private static void closed(PlanningBudget b, Set<String> off) {
        check(b.reservedBytes() == 0, "retained leaf workspace");
        for (var key : off)
            check(!b.algorithmMetrics().algorithms().containsKey(key), "disabled service ran " + key);
    }

    private static BigInteger[] fill(int n, BigInteger value) {
        var a = new BigInteger[n]; Arrays.fill(a, value);
        return a;
    }

    // Even columns satisfy all alternating supply and demand rows exactly.
    private static List<Constraint> weighted(int n, int seed) {
        var random = new Random(seed);
        var rows = new ArrayList<Constraint>();
        for (int r = 0; r < n / 3; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            var rhs = ZERO;
            for (int i = 0; i < n; i++) {
                var a = valueOf((r % 2 == 0 ? -1 : 1) * (1 + random.nextInt(19)));
                terms.put(i, a);
                if (i % 2 == 0) rhs = rhs.add(a);
            }
            rows.add(new Constraint(terms, rhs));
        }
        return rows;
    }

    private static void verify(List<Constraint> rows, BigInteger[] x) {
        check(x != null, "missing assignment");
        for (var v : x) check(ZERO.equals(v) || ONE.equals(v), "outside box");
        for (var row : rows) {
            var total = ZERO;
            for (var term : row.terms().entrySet()) total = total.add(x[term.getKey()].multiply(term.getValue()));
            check(total.compareTo(row.upper()) <= 0, "violated original row");
        }
    }

    private static void lp(boolean reverse, Set<String> off, String producer, boolean cancel) {
        var b = budget(off);
        var rows = weighted(20, 5);
        if (reverse) Collections.reverse(rows);
        try (var r = new CountReduction(rows, fill(20, ZERO), fill(20, ONE), b)) {
            while (!r.step()) {}
            // Leave room for the reversible map but not the full LCG trail.
            long held = off.isEmpty() ? b.availableBytes() - (32L << 10) : 0;
            b.reserve(held);
            try (var p = CountLpSearch.create(r, 20, b)) {
                b.release(held);
                if (producer == null && !cancel) {
                    check(p == null, "admitted without any runnable service");
                } else {
                    check(p != null, "lost standalone LP repair");
                    p.shareRows();
                    if (cancel) {
                        check(!CountFrontierChecks.visit(b, 1, p::step), "no suspended LP");
                        b.cancel();
                        try { p.step(); throw new AssertionError("cancel ignored"); }
                        catch (CancellationException expected) {}
                    } else {
                        CountFrontierChecks.finish(b, 17, p::step);
                        var usage = b.algorithmMetrics().algorithms();
                        check(usage.containsKey(HINT) && !usage.containsKey(TREE), "wrong LP input owner");
                        check(producer.equals(p.candidateOrigin()) && producer.equals(b.sourceOf(p.counts())),
                                "missing LP repair provenance");
                        check(!p.infeasible(), "contradicted even columns");
                        verify(rows, p.counts());
                    }
                }
            }
        }
        closed(b, off);
    }

    // Summing the five edges precludes three selected columns. Even this
    // impossible box cannot be refuted by a failed floating point hint.
    private static void numericalMiss() {
        var off = Set.of(TREE, CORE);
        var b = budget(off);
        var rows = new ArrayList<Constraint>();
        var demand = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < 5; i++) {
            demand.put(i, ONE.negate());
            rows.add(new Constraint(Map.of(i, ONE, (i + 1) % 5, ONE), ONE));
        }
        rows.add(new Constraint(demand, valueOf(-3)));
        // Nonadjacent columns keep a weighted row through edge contraction.
        rows.add(new Constraint(Map.of(0, TWO, 2, ONE), TWO));
        try (var r = new CountReduction(rows, fill(5, ZERO), fill(5, ONE), b)) {
            while (!r.step()) {}
            try (var p = CountLpSearch.create(r, 5, b)) {
                check(p != null, "missing numerical scout");
                CountFrontierChecks.finish(b, 1, p::step);
                check(!p.infeasible() && p.counts() == null, "numerical miss became a conclusion");
                check(b.algorithmMetrics().algorithms().containsKey(HINT), "did not exercise the scout");
            }
        }
        closed(b, off);
    }

    private static void vector(int n, boolean centered, boolean enabled) {
        String repair = "count_vector_repair";
        var off = enabled ? Set.<String>of() : Set.of(repair);
        var b = budget(off);
        var rows = weighted(n, 3);
        try (var p = centered ? CountVectorNeighborhood.centered(rows, fill(n, ZERO), fill(n, ONE), b) :
                CountVectorNeighborhood.create(rows, fill(n, ZERO), fill(n, ONE), b)) {
            CountFrontierChecks.finish(b, 17, p::step);
            if (enabled || n == 16) verify(rows, p.counts());
            else check(p.counts() == null, "disabled projection supplied a point");
            if (enabled) check(repair.equals(b.sourceOf(p.counts())), "lost vector repair provenance");
        }
        closed(b, off);
    }

    private static void lattice(boolean reverse, boolean enabled) {
        var off = new HashSet<>(Set.of("count_diving"));
        if (!enabled) off.add("count_lattice_face");
        var b = budget(off);
        var rows = new ArrayList<Constraint>();
        rows.add(new Constraint(Map.of(0, ONE, 1, ONE.negate()), ZERO));
        rows.add(new Constraint(Map.of(0, ONE.negate(), 1, ONE), ZERO));
        rows.add(new Constraint(Map.of(0, ONE, 1, ONE, 2, ONE), TWO));
        rows.add(new Constraint(Map.of(0, ONE.negate(), 1, ONE.negate(), 2, ONE.negate()), ONE.negate()));
        if (reverse) Collections.swap(rows, 2, 3);
        rows.add(new Constraint(Map.of(2, TWO), ONE));
        for (int i = 3; i < 10; i++) rows.add(new Constraint(Map.of(2, ONE, i, ONE), ONE));
        var point = new ExactRational[10]; Arrays.fill(point, new ExactRational(ONE, valueOf(3)));
        point[0] = point[1] = new ExactRational(ONE, TWO); point[2] = ExactRational.ZERO;
        try (var p = new CountRepairPortfolio(rows, fill(10, ZERO), fill(10, ONE), point, null, b)) {
            CountFrontierChecks.finish(b, 17, p::step);
            if (enabled) verify(rows, p.counts());
            else check(p.counts() == null && b.searchWork() == 0, "ran a disabled lattice family");
        }
        closed(b, off);
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
}
