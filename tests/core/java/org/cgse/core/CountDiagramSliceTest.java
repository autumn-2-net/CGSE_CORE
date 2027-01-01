// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** A retained frontier must advance even when it receives one work unit.
 *  Check setup, the final original-row replay and all intervening slices. */
public final class CountDiagramSliceTest {
    private record Box(List<Constraint> rows, BigInteger[] lo, BigInteger[] hi) {
        boolean valid(BigInteger[] x) {
            for (int i = 0; i < x.length; i++)
                if (lo[i].compareTo(x[i]) > 0 || hi[i] != null && x[i].compareTo(hi[i]) > 0) return false;
            for (var row : rows) {
                BigInteger sum = ZERO;
                for (var e : row.terms().entrySet()) sum = sum.add(e.getValue().multiply(x[e.getKey()]));
                if (sum.compareTo(row.upper()) > 0) return false;
            }
            return true;
        }

        // Only the first 'active' columns can affect feasibility.
        boolean oracle(int active) {
            var x = lo.clone();
            for (;;) {
                if (valid(x)) return true;
                int id = 0;
                while (id < active && x[id].equals(hi[id])) {
                    x[id] = lo[id];
                    id++;
                }
                if (id == active) return false;
                x[id] = x[id].add(ONE);
            }
        }
    }

    private static Box dense(int n, int m, boolean conflict) {
        var lo = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        var hi = lo.clone();
        hi[0] = ONE;
        var rows = new ArrayList<Constraint>();
        var terms = new TreeMap<Integer, BigInteger>();
        for (int k = 0; k < n; k++) terms.put(k, ONE);
        for (int j = 0; j < m; j++) {
            terms.put(n - 1, valueOf(j + 1));
            rows.add(new Constraint(terms, ZERO));
        }
        if (conflict) rows.add(new Constraint(Map.of(0, ONE.negate()), ONE.negate()));
        return new Box(rows, lo, hi);
    }

    private static Box mixed(int seed) {
        var random = new Random(seed);
        int n = 137;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            lo[i] = valueOf(random.nextInt(7) - 3);
            if (i == 5) lo[i] = ONE.shiftLeft(90).negate();
            hi[i] = i < 5 ? lo[i].add(TWO) : lo[i];
        }
        hi[n - 1] = null;
        var rows = new ArrayList<Constraint>();
        for (int r = 0; r < 12; r++) {
            var terms = new TreeMap<Integer, BigInteger>();
            var upper = valueOf(random.nextInt(4) - 1);
            for (int i = 0; i < n - 1; i++) {
                var a = valueOf(random.nextInt(7) - 3);
                if (a.signum() == 0) continue;
                terms.put(i, a);
                upper = upper.add(a.multiply(i < 5 ? lo[i].add(ONE) : lo[i]));
            }
            rows.add(new Constraint(terms, upper));
        }
        Collections.shuffle(rows, random);
        return new Box(rows, lo, hi);
    }

    private static void check(boolean pass, String why) {
        if (!pass) throw new AssertionError(why);
    }

    private record Outcome(long local, long charged, long peak, List<BigInteger> answer,
                           List<CountProof.Diagram> proofs) {}

    private static Outcome solve(Box p, boolean feasible, int slice, ExecutorService worker) throws Exception {
        var b = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(8 << 20);
        b.proofJournal(journal);
        try (var d = new CountDecisionDiagram(p.rows, p.lo, p.hi, b)) {
            int calls = 0;
            for (;;) {
                long before = d.work();
                check(++calls < 500_000, "stalled");
                long sliceWork = slice < 0 ? 1 + calls % 43 : slice;
                Callable<Boolean> step = () -> {
                    if (sliceWork == 0) return d.step();
                    var queue = new AnytimeQueue(b);
                    queue.add(d, sliceWork * PlanningBudget.WORK_SCALE, 0);
                    try (var turn = queue.select().begin()) {
                        return d.step();
                    }
                };
                boolean done = worker != null && calls % 71 == 0 ? worker.submit(step).get() : step.call();
                if (sliceWork > 0) check(d.work() - before <= sliceWork, "overdrawn owner turn");
                if (done) break;
                check(!d.infeasible() && d.counts() == null && journal.diagrams().isEmpty(),
                        "partial frontier became a result");
            }
            var counts = d.counts();
            check((counts != null) == feasible && d.infeasible() != feasible, "wrong verdict");
            if (feasible) {
                check(p.valid(counts) && journal.diagrams().isEmpty(), "invalid witness");
            } else {
                check(journal.diagrams().size() == 1, "missing diagram");
                var proof = journal.diagrams().get(0);
                check(CountProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "invalid proof");
                check(CountProof.verify(proof, 1) == CountProof.Verdict.INCOMPLETE, "over-budget proof");
            }
            return new Outcome(d.work(), b.searchWork(), b.peakBytes(),
                    counts == null ? List.of() : List.copyOf(Arrays.asList(counts)), journal.diagrams());
        } finally {
            check(b.reservedBytes() == 0, "retained workspace");
        }
    }

    private static void interrupt(Box p, boolean cancel) {
        var stopped = new AtomicBoolean();
        var b = new PlanningBudget(0, 2_000_000, 8L << 20, stopped::get, System::nanoTime);
        try (var d = new CountDecisionDiagram(p.rows, p.lo, p.hi, b)) {
            var queue = new AnytimeQueue(b);
            queue.add(d);
            try (var turn = queue.select().begin()) {
                check(!d.step() && turn.yielded(), "not suspended");
            }
            if (cancel) {
                stopped.set(true);
                try { d.step(); throw new AssertionError("cancel ignored"); }
                catch (CancellationException expected) {}
            }
            check(d.counts() == null && !d.infeasible(), "stop became a decision");
        } finally {
            check(b.reservedBytes() == 0, "interrupted workspace");
        }
    }

    private static void wideSparseConflict() {
        int n = 2048;
        BigInteger[] lo = new BigInteger[n], hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var rows = new ArrayList<Constraint>();
        // The first variable must be both zero and one. Other columns
        // occur independently and must not force a rectangular table.
        rows.add(new Constraint(Map.of(0, ONE), ZERO));
        for (int i = 0; i < n; i++) rows.add(new Constraint(Map.of(i, ONE.negate()), ONE.negate()));
        var b = new PlanningBudget(0, 1_000_000, 2L << 20, () -> false, System::nanoTime);
        try (var diagram = new CountDecisionDiagram(rows, lo, hi, b)) {
            while (!CountFrontierChecks.visit(b, 7, diagram::step)) {}
            check(diagram.infeasible() && diagram.counts() == null, "Lost sparse contradiction");
        }
        check(b.reservedBytes() == 0, "Incidence table leaked");
    }

    public static void main(String[] args) throws Exception {
        wideSparseConflict();
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (boolean conflict : new boolean[]{false, true}) {
                for (var p : List.of(dense(24, 48, conflict), dense(192, 12, conflict))) {
                    check(p.oracle(1) != conflict, "bad control");
                    var full = solve(p, !conflict, 0, null);
                    check(full.equals(solve(p, !conflict, 1, worker)), "single-unit resumption");
                    check(full.equals(solve(p, !conflict, 31, null)), "fixed resumption");
                    interrupt(p, conflict);
                }
            }
            for (int i = 0; i < 40; i++) {
                var p = mixed(21979 + i);
                boolean feasible = p.oracle(5);
                check(solve(p, feasible, 0, null).equals(solve(p, feasible, -1, worker)),
                        "migration changed the result or account at " + i);
            }
        } finally {
            worker.shutdownNow();
        }
    }
}
