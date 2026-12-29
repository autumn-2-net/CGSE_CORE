// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.ExactLinearProgram.Constraint;
import static java.math.BigInteger.*;

/** A reader can resume after refusal without weakening the original premises. */
public final class CountViewFactLimitsTest {
    public static void main(String[] args) {
        scopes();
        stream();
        guards(false);
        guards(true);
        wide();
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 8_000_000, 64L << 20, () -> false, System::nanoTime);
    }

    private static BigInteger[] filled(int n, BigInteger value) {
        var array = new BigInteger[n];
        Arrays.fill(array, value);
        return array;
    }

    private static Constraint positive(int i) {
        return new Constraint(Map.of(i, ONE.negate()), ONE.negate());
    }

    private static void scopes() {
        var b = budget();
        var sum = new Constraint(Map.of(0, ONE, 1, ONE), ONE);
        var local = new Constraint(Map.of(0, ONE), ZERO);
        var invalid = new CountConflict(List.of(positive(0)));
        var cut = new CountLpLearning.Cut(local, Map.of(0, ONE), ONE);
        var guarded = new CountMapping(List.of(CountMapping.Expression.variable(0),
                CountMapping.Expression.variable(1)), List.of(local));
        try (var models = CountModelViews.create(List.of(sum), filled(2, ZERO), filled(2, ONE), b);
             var conflicts = CountViewConflicts.create(b, models.original());
             var cuts = CountViewCuts.create(b, models.original())) {
            var root = models.original();
            // (1,0) is valid in the original domain and impossible only in this branch.
            for (var scope : CountModelViews.Semantics.values()) {
                var view = new CountModelViews.View("local", List.of(local), root.lower(), root.upper(),
                        root.shape(), null, scope, scope.transfersProof() ? guarded : null);
                conflicts.publish(view, view.lower(), view.upper(), List.of(invalid), 0, view);
                cuts.publish(view, List.of(cut), 0, view);
                check(conflicts.version() == 0 && cuts.version() == 0, "Lost a mapping condition in " + scope);
            }
        }
        check(b.reservedBytes() == 0, "Scope storage leaked");
    }

    private static void stream() {
        int n = 1000;
        var b = budget();
        var rows = new ArrayList<Constraint>();
        var learned = new ArrayList<CountConflict>();
        var proposed = new ArrayList<CountLpLearning.Cut>();
        for (int i = 0; i < n; i++) {
            rows.add(new Constraint(Map.of(i, TWO), ONE));
            learned.add(new CountConflict(List.of(positive(i))));
            proposed.add(new CountLpLearning.Cut(new Constraint(Map.of(i, ONE), ZERO), Map.of(i, ONE), TWO));
        }
        try (var models = CountModelViews.create(rows, filled(n, ZERO), filled(n, ONE), b);
             var conflicts = CountViewConflicts.create(b, models.original());
             var cuts = CountViewCuts.create(b, models.original())) {
            var v = models.original();
            var c = new CountFactCursor();
            var r = new CountFactCursor();
            Object writer = new Object();
            conflicts.publish(v, v.lower(), v.upper(), learned.subList(0, 1), c, writer);
            cuts.publish(v, proposed.subList(0, 1), r, writer);
            long[] cache = { b.availableBytes() };
            b.reserve(cache[0]);
            var previous = b.parked(shortage -> { throw new AssertionError("Evicted a parked search"); });
            try {
                long before = cache[0];
                try (var scope = b.retained((requested, level) -> {
                    check(level == PlanningBudget.Pressure.CACHE, "Released a checkpoint");
                    long shortage = b.shortage(requested);
                    cache[0] -= shortage;
                    b.release(shortage);
                })) {
                    conflicts.publish(v, v.lower(), v.upper(), learned.subList(0, 2), c, writer);
                    cuts.publish(v, proposed.subList(0, 2), r, writer);
                }
                check(cache[0] < before && c.next == 2 && r.next == 2, "Missed spare cache space");
                // Scratch was returned. Exhaust it without a reclaimable cache.
                long scratch = b.availableBytes();
                b.reserve(scratch);
                cache[0] += scratch;
                conflicts.publish(v, v.lower(), v.upper(), learned, c, writer);
                cuts.publish(v, proposed, r, writer);
                check(c.waiting() && r.waiting() && c.next == 2 && r.next == 2, "Dropped a blocked entry");
            } finally {
                b.parked(previous);
                b.release(cache[0]);
            }
            CountFrontierChecks.finish(b, 11, () -> {
                conflicts.publish(v, v.lower(), v.upper(), learned, c, writer);
                cuts.publish(v, proposed, r, writer);
                return c.next == n && r.next == n;
            });
            check(conflicts.version() == n && cuts.version() == n, "Incomplete publication");
            check(cuts.transfer(v, 0, writer, item -> true) == 0 &&
                    conflicts.transfer(v, 0, writer, item -> true) == 0, "Self transfer");
            var copy = new ArrayList<CountConflict>();
            var values = new ArrayList<Constraint>();
            var p = new CountFactCursor();
            var q = new CountFactCursor();
            CountFrontierChecks.finish(b, 7, () -> {
                conflicts.transfer(v, p, copy, copy::add);
                cuts.transfer(v, q, values, values::add);
                return p.next == n && q.next == n;
            });
            check(copy.equals(learned) && values.equals(proposed.stream().map(CountLpLearning.Cut::row).toList()),
                    "Late fact, duplicate or reordering");
        }
        check(b.reservedBytes() == 0, "Stream storage leaked");
    }

    private static void guards(boolean journal) {
        int n = 21;
        var b = budget();
        if (journal) b.proofJournal(new CountProof.Journal(1L << 20));
        Map<Integer, BigInteger> sum = new TreeMap<>();
        for (int i = 0; i < n; i++) sum.put(i, ONE);
        var row = new Constraint(sum, valueOf(n - 1));
        try (var models = CountModelViews.create(List.of(row), filled(n, ZERO), filled(n, ONE), b);
             var conflicts = CountViewConflicts.create(b, models.original())) {
            var v = models.original();
            var lo = filled(n, ONE);
            lo[n - 1] = ZERO;
            conflicts.publish(v, lo, v.upper(), List.of(new CountConflict(List.of(positive(n - 1)))), 0, v);
            var copy = new ArrayList<CountConflict>();
            conflicts.transfer(v, 0, copy, copy::add);
            if (journal) {
                // The serialized affine proof format cannot represent 21 literals.
                check(copy.isEmpty(), "An unarchivable clause crossed a proof boundary");
            } else {
                check(copy.size() == 1, "Unnecessary in-memory literal cap");
                var all = new HashSet<Constraint>();
                // Removing any one assumption yields a witness with that bit cleared.
                for (int i = 0; i < n; i++) all.add(positive(i));
                check(all.equals(new HashSet<>(copy.get(0).assumptions())), "A required lower bound disappeared");
            }
        }
        check(b.reservedBytes() == 0, "Guard storage leaked");
    }

    private static void wide() {
        int n = 520, m = 129;
        var b = budget();
        var rows = new ArrayList<Constraint>();
        var proposed = new ArrayList<CountLpLearning.Cut>();
        for (int r = 0; r < 6; r++) {
            Map<Integer, BigInteger> upper = new TreeMap<>(), terms = new TreeMap<>();
            for (int i = 0; i < n; i++) {
                terms.put(i, i == r ? TWO : ONE);
                upper.put(i, terms.get(i).multiply(TWO));
            }
            rows.add(new Constraint(upper, ONE));
            proposed.add(new CountLpLearning.Cut(new Constraint(terms, ZERO), Map.of(r, ONE), TWO));
        }
        var parents = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < m; i++) {
            parents.put(rows.size(), ONE);
            rows.add(rows.get(0));
        }
        var divisor = valueOf(2L * m);
        var row = proposed.get(0).row();
        proposed.set(0, new CountLpLearning.Cut(row, parents, divisor));
        try (var models = CountModelViews.create(rows, filled(n, ZERO), filled(n, ONE), b);
             var cuts = CountViewCuts.create(b, models.original())) {
            var v = models.original();
            var forged = new Constraint(row.terms(), ONE.negate());
            cuts.publish(v, List.of(new CountLpLearning.Cut(forged, parents, divisor)), 0, v);
            check(cuts.version() == 0, "Accepted a forged wide consequence");
            cuts.publish(v, proposed, 0, v);
            var copy = new ArrayList<Constraint>();
            cuts.transfer(v, 0, copy, copy::add);
            check(copy.equals(proposed.stream().map(CountLpLearning.Cut::row).toList()), "Lost wide consequence");
        }
        check(b.reservedBytes() == 0, "Wide row storage leaked");
    }
}
