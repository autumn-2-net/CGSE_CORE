// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Imported facts keep their complete premises, even after a memory retry. */
public final class CountLcgTransferTest {
    public static void main(String[] args) {
        relaxationIndex();
        setupTurns();
        pendingPoint();
        pendingDecision();
        pendingRounding();
        lateImports();
        longClause();
        wideRows();
        publishedHistory();
    }

    private static void pendingDecision() {
        int n = 512;
        var rows = List.of(new Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), ONE.negate()));
        for (boolean guided : List.of(false, true)) {
            var b = budget();
            try (var solver = new CountLcg(rows, filled(n, ZERO), filled(n, ONE), b)) {
                if (guided) solver.guide(new double[n]);
                while (!solver.index()) {}
                check(!solver.step(), "Initial bound unexpectedly closed");
                for (int i = 0; i < 16; i++) {
                    long before = b.threadTicks();
                    check(!CountFrontierChecks.visit(b, 1, solver::step) &&
                            b.threadTicks() - before <= 2L * PlanningBudget.WORK_SCALE, "Unsliced branch ranking");
                }
                check(solver.learn(new Constraint(Map.of(0, ONE.negate()), ONE.negate())), "Missed late decision bound");
                CountFrontierChecks.finish(b, 1, solver::step);
                var expected = filled(n, ZERO);
                expected[0] = ONE;
                check(Arrays.equals(solver.counts(), expected), "Stale branch committed after a new bound");
            }
            check(b.reservedBytes() == 0, "Pending selection leaked");
        }
    }

    private static void pendingRounding() {
        int n = 64;
        var rows = new ArrayList<Constraint>();
        rows.add(new Constraint(Map.of(0, TWO.negate(), 1, valueOf(-3)), valueOf(-6)));
        for (int i = 0; i < n; i++) rows.add(new Constraint(Map.of(i, ONE), TEN));
        long complete = 0;
        BigInteger[] reference = null;
        for (int trial = 0; trial < 4; trial++) {
            var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            var b = new PlanningBudget(0, 1_000_000, 32L << 20, cancelled::get, () -> 0);
            try (var solver = new CountLcg(rows, filled(n, ZERO), filled(n, TEN), b)) {
                while (!solver.index()) {}
                for (int i = 0; i < rows.size(); i++) check(!solver.step(), "Expected initial propagation");
                long start = b.threadTicks(), bytes = b.reservedBytes();
                if (trial == 0) {
                    check(solver.step(), "Expected a complete finite LP witness");
                    complete = b.threadTicks() - start;
                    reference = solver.counts();
                    check(reference != null && reference[n - 1].equals(ZERO), "Unexpected reference direction");
                } else {
                    // Leave the last part of the exact row checks pending.
                    long grant = complete / PlanningBudget.WORK_SCALE - n / 4;
                    check(!CountFrontierChecks.visit(b, grant, solver::step) && solver.counts() == null &&
                            b.threadTicks() - start <= grant * PlanningBudget.WORK_SCALE, "Unbounded candidate check");
                    check(b.reservedBytes() - bytes <= 128L + 96L * n, "Point kept the entire LP projection");
                    if (trial == 2) check(solver.learn(new Constraint(Map.of(n - 1, ONE.negate()), ONE.negate())),
                            "Rejected late rounding bound");
                    if (trial == 3) cancelled.set(true);
                    try {
                        CountFrontierChecks.finish(b, 1, solver::step);
                        check(trial != 3, "Cancellation was ignored");
                        if (trial == 1) check(Arrays.equals(solver.counts(), reference) &&
                                b.threadTicks() - start == complete, "Rounding restarted or changed the witness");
                        else check(solver.counts()[n - 1].signum() > 0, "Stale rounded point escaped");
                    } catch (java.util.concurrent.CancellationException stopped) {
                        check(trial == 3 && solver.counts() == null, "Cancellation published a point");
                    }
                }
            }
            check(b.reservedBytes() == 0, "Suspended LP result leaked");
        }
    }

    private static void relaxationIndex() {
        int n = 256;
        var ordered = new LinkedHashMap<Integer, BigInteger>();
        var reversed = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) {
            ordered.put(i, ONE);
            reversed.put(n - i - 1, ONE);
        }
        var wide = new Constraint(ordered, valueOf(31));
        var equal = new Constraint(reversed, valueOf(31));
        var collision = new Constraint(ordered, ONE.shiftLeft(32));
        var b = budget();
        var source = new AbstractList<Constraint>() {
            int reads;
            public int size() { return 1; }
            public Constraint get(int index) {
                Objects.checkIndex(index, 1);
                reads++;
                return wide;
            }
        };
        try (var solver = new CountLcg(source, filled(n, ZERO), filled(n, ONE), b, (long) n).integerRelaxation()) {
            check(source.reads == 0 && ExactLinearProgram.RowKey.cached(wide.terms()) == null,
                    "Premises copied or hashed before indexing");
            var other = wide.indexingTerms();
            other.next();
            while (source.reads == 0) check(!CountFrontierChecks.visit(b, 1, solver::index), "Skipped row");
            check(ExactLinearProgram.RowKey.cached(wide.terms()) == null, "Partial hash published");
            CountFrontierChecks.finish(b, 1, solver::index);
            check(source.reads == 1 && ExactLinearProgram.RowKey.cached(wide.terms()) != null,
                    "Premises rescanned or index incomplete");
            int hash = equal.hashCode();
            check(wide.hashCode() == hash && !solver.learn(equal), "Reordered duplicate admitted");
            other.forEachRemaining(term -> {});
            check(wide.hashCode() == hash && collision.hashCode() == hash &&
                    solver.learn(collision) && !solver.learn(collision), "Collision changed row membership");
            check(source.size() == 1, "Relaxation mutated borrowed premises");
        }
        check(b.reservedBytes() == 0, "Relaxation index leaked");
    }

    private static void setupTurns() {
        int n = 512;
        var b = budget();
        var lo = filled(n, ZERO);
        var hi = filled(n, ONE);
        var original = List.of(new Constraint(Map.of(0, ONE), ONE));
        try (var solver = new CountLcg(original, lo, hi, b, 1L)) {
            check(b.serviceTicks() == 0, "Uninterruptible domain scan");
            check(solver.learn(new Constraint(Map.of(n - 1, ONE.negate()), ONE.negate())), "Pre-index cut lost");
            long start = b.serviceTicks();
            while (true) {
                long before = b.serviceTicks();
                boolean done = CountFrontierChecks.visit(b, 1, solver::index);
                check(b.serviceTicks() - before <= PlanningBudget.WORK_SCALE, "Uninterruptible indexing");
                if (done) break;
            }
            check(b.serviceTicks() - start == 4L * (n + 2), "Index was charged twice");
            CountFrontierChecks.finish(b, 1, solver::step);
            lo[n - 1] = ONE;
            check(Arrays.equals(solver.counts(), lo), "Pre-index incidence lost");
        }
        check(b.reservedBytes() == 0, "Domain scan leaked");
    }

    private static void pendingPoint() {
        int n = 256;
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++) rows.add(new Constraint(Map.of(i, ONE), ONE));
        for (int change = 0; change < 3; change++) {
            var b = budget();
            var low = filled(n, ZERO);
            try (var solver = new CountLcg(rows, low, filled(n, ONE), b)) {
                while (!solver.index()) {}
                for (int i = 0; i < n; i++) check(!solver.step(), "Root propagation skipped a row");
                long start = b.threadTicks();
                check(!CountFrontierChecks.visit(b, 1, solver::step) && solver.counts() == null &&
                        b.threadTicks() - start <= PlanningBudget.WORK_SCALE, "Uninterruptible final point check");
                if (change == 1) check(solver.learn(new Constraint(Map.of(0, ONE.negate()), ONE.negate())),
                        "Late root bound not accepted");
                if (change == 2) check(solver.learn(new CountConflict(List.of(new Constraint(Map.of(0, ONE), ZERO)))),
                        "Late root clause not accepted");
                CountFrontierChecks.finish(b, 1, solver::step);
                if (change > 0) low[0] = ONE;
                check(Arrays.equals(solver.counts(), low), "Unchecked stale low point escaped");
                if (change == 0) check(b.threadTicks() - start == 4L + 12L * n, "Prefix was checked twice");
            }
            check(b.reservedBytes() == 0, "Pending point leaked");
        }
    }

    private static BigInteger[] filled(int n, BigInteger value) {
        var values = new BigInteger[n];
        Arrays.fill(values, value);
        return values;
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 16_000_000, 64L << 20, () -> false, System::nanoTime);
    }

    private static void lateImports() {
        int n = 80;
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++) rows.add(new Constraint(Map.of(i, TWO.negate()), ONE.negate()));
        var b = budget();
        var lo = filled(n, ZERO);
        var hi = filled(n, ONE);
        try (var clauses = new CountLcg(rows, lo, hi, b); var cuts = new CountLcg(rows, lo, hi, b)) {
            for (int i = 0; i < n; i++) {
                var excluded = new CountConflict(List.of(new Constraint(Map.of(i, ONE), ZERO)));
                var ceil = new Constraint(Map.of(i, ONE.negate()), ONE.negate());
                if (i == n - 1) {
                    var blocked = new CountFactCursor();
                    var paused = new CountFactCursor();
                    long held = b.availableBytes();
                    b.reserve(held);
                    try {
                        check(!clauses.learn(excluded, blocked) && blocked.waiting(), "Clause retry lost");
                        check(!cuts.learn(ceil, paused) && paused.waiting(), "Row retry lost");
                    } finally { b.release(held); }
                    check(blocked.ready(1, b) && paused.ready(1, b), "Import never resumed");
                    check(clauses.learn(excluded, blocked) && cuts.learn(ceil, paused), "Late import refused");
                } else {
                    check(clauses.learn(excluded) && cuts.learn(ceil), "Import dropped at " + i);
                }
                check(!clauses.learn(excluded) && !cuts.learn(ceil), "Duplicate retained");
            }
            for (var solver : List.of(clauses, cuts)) {
                CountFrontierChecks.finish(b, 23, solver::step);
                check(!solver.infeasible() && Arrays.equals(solver.counts(), hi), "Changed compulsory values");
            }
        }
        check(b.reservedBytes() == 0, "Late imports leaked");
    }

    private static void longClause() {
        int n = 21;
        var terms = new LinkedHashMap<Integer, BigInteger>();
        var assumptions = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++) {
            terms.put(i, ONE.negate());
            assumptions.add(new Constraint(Map.of(i, ONE), ZERO));
        }
        var rows = List.of(new Constraint(terms, ONE.negate()));
        var b = budget();
        var lo = filled(n, ZERO);
        var hi = filled(n, ONE);
        try (var solver = new CountLcg(rows, lo, hi, b, true)) {
            long before = b.reservedBytes();
            check(!solver.learn(new CountConflict(assumptions.subList(0, n - 1))), "Last premise lost");
            check(b.reservedBytes() == before, "Unverified import leaked");
            check(solver.learn(new CountConflict(assumptions)), "Full clause not accepted");
            while (!solver.step()) {}
            check(HistoricalCountAssertions.retained(rows, lo, hi, solver) != null, "Lost original witness");
            check(HistoricalCountAssertions.replay(rows, lo, hi, solver.certificate(), 4_000_000)
                    == CountProof.Verdict.VERIFIED, "Long clause replay");
        }
        check(b.reservedBytes() == 0, "Long-clause receipt leaked");
    }

    private static void wideRows() {
        int n = 520;
        var b = budget();
        var rows = new ArrayList<Constraint>();
        var cuts = new ArrayList<Constraint>();
        for (int end = n - 6; end <= n; end++) {
            var lhs = new LinkedHashMap<Integer, BigInteger>();
            var rhs = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i < end; i++) {
                lhs.put(i, TWO);
                rhs.put(i, ONE);
            }
            rows.add(new Constraint(lhs, ONE));
            cuts.add(new Constraint(rhs, ZERO));
        }
        var lo = filled(n, ZERO);
        try (var solver = new CountLcg(rows, lo, filled(n, ONE), b)) {
            for (var cut : cuts) check(solver.learn(cut), "Lost wide consequence");
            while (!solver.step()) {}
            check(Arrays.equals(solver.counts(), lo) && !solver.infeasible(), "Wide endpoint changed");
        }
        check(b.reservedBytes() == 0, "Wide row storage leaked");
    }

    private static void publishedHistory() {
        int bins = 6, n = bins * (bins + 1);
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i <= bins; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < bins; j++) terms.put(i * bins + j, ONE.negate());
            rows.add(new Constraint(terms, ONE.negate()));
        }
        for (int j = 0; j < bins; j++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i <= bins; i++) terms.put(i * bins + j, ONE);
            rows.add(new Constraint(terms, ONE));
        }
        var b = budget();
        try (var solver = new CountLcg(rows, filled(n, ZERO), filled(n, ONE), b, true)) {
            List<CountConflict> prefix = null, frozen = null;
            while (!solver.step()) {
                if (prefix == null && !solver.learnedConflicts().isEmpty()) {
                    prefix = solver.learnedConflicts();
                    frozen = List.copyOf(prefix);
                }
            }
            check(solver.infeasible() && solver.counts() == null, "Capacity contradiction lost");
            check(prefix != null && prefix.equals(frozen), "Published prefix mutated");
            var learned = solver.learnedConflicts();
            var proof = solver.certificate();
            check(proof != null && proof.closed() && proof.forbidden().size() == learned.size(),
                    "Published conflict history truncated");
            for (int i = 0; i < learned.size(); i++)
                check(proof.forbidden().get(i).equals(learned.get(i).assumptions().stream().map(CountProof::row).toList()),
                        "Changed learned premise at " + i);
            check(HistoricalCountAssertions.replay(rows, filled(n, ZERO), filled(n, ONE), proof, 16_000_000)
                    == CountProof.Verdict.VERIFIED, "Capacity contradiction replay");
        }
        check(b.reservedBytes() == 0, "History storage leaked");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
