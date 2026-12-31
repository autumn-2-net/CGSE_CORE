// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CountViewCursor.Engine;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** First setup, fact delivery and propagation share the worker's actual grant. */
public final class CountViewGrantTest {
    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true))
            for (var engine : List.of(Engine.LCG, Engine.INTEGER_LP, Engine.LOCKS, Engine.PB, Engine.JUMP)) {
                run(engine, reverse, false);
                run(engine, reverse, true);
            }
        pendingPeer();
        System.out.println("Short view grants, separate fact deliveries and resumption under pressure passed");
    }

    private static void pendingPeer() {
        var rows = List.of(new Constraint(Map.of(0, TWO), ONE), new Constraint(Map.of(1, TWO), ONE));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 16L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(8L << 20);
        b.proofJournal(journal);
        try (var m = CountModelViews.create(rows, new BigInteger[]{ZERO, ZERO}, new BigInteger[]{ONE, ONE}, b)) {
            var v = m.original();
            var client = new CountViewCursor(v, Engine.LCG);
            try {
                client.resume(m, b, null);
                // The other producer's second-column update precedes our
                // first-column publication but has not yet been received.
                m.publishBounds(v, v.lower(), new BigInteger[]{ONE, ZERO});
                var solver = (CountLcg) client.cursor();
                while (solver.rootVersion() == 0 && !solver.step()) {}
                client.publish(m);
                if (m.boundVersion() < 2) throw new AssertionError("missed overlapping publications");
                client.resume(m, b, null);
                if (journal.affineConflicts().stream().noneMatch(p ->
                        p.originalClause().stream().anyMatch(row -> row.terms().containsKey(1)) &&
                        CountAffineConflictProof.verify(p, 1_000_000) == CountProof.Verdict.VERIFIED))
                    throw new AssertionError("acknowledged an unread foreign bound");
            } finally { client.release(b); }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("overlapping readers leaked");
    }

    private static void run(Engine engine, boolean reverse, boolean facts) {
        int n = 32;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) terms.put(i, ONE);
        var rows = new ArrayList<>(List.of(new Constraint(terms, valueOf(n - 1)),
                new Constraint(Map.of(n - 1, TWO), ONE)));
        if (reverse) Collections.reverse(rows);
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 16L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(8L << 20);
        b.proofJournal(journal);
        try (var m = CountModelViews.create(rows, lo, hi, b); var search = new CountViewSearch(m, b)) {
            var v = m.original();
            // Measure just this engine's cold setup. Do not hard-code
            // constructor costs or assign a private solver allowance.
            long setup;
            var direct = new CountViewCursor(v, engine);
            var control = new AnytimeQueue(b);
            control.add(direct, PlanningBudget.WORK_SCALE, 0);
            try (var turn = control.select().begin()) {
                long start = b.threadTicks();
                direct.resume(m, b, null);
                setup = b.threadTicks() - start;
                if (!turn.yielded()) throw new AssertionError("setup fitted unexpectedly");
            } finally {
                direct.release(b);
                control.finish();
            }
            if (facts) {
                var cap = hi.clone();
                cap[n - 1] = ZERO;
                m.publishBounds(v, lo, cap);
                var row = new Constraint(Map.of(n - 1, ONE), ZERO);
                m.publishCuts(v, List.of(new CountLpLearning.Cut(row, Map.of(reverse ? 0 : 1, ONE), TWO)), 0, m);
                var clause = new CountConflict(List.of(new Constraint(Map.of(n - 1, ONE.negate()), ONE.negate())));
                m.publishConflicts(v, m.domains(v), List.of(clause), 0, m);
            }
            search.register(v, engine);
            var queue = new AnytimeQueue(b);
            queue.add(search, PlanningBudget.WORK_SCALE, 0);
            try {
                try (var turn = queue.select().begin()) {
                    long start = b.threadTicks();
                    if (search.advance() != TaskState.YIELDED || b.threadTicks() - start != setup)
                        throw new AssertionError("work after setup " + engine);
                }
                int receipts = 0;
                long pressure = facts && engine != Engine.JUMP ? b.availableBytes() : 0;
                b.reserve(pressure);
                try {
                    for (;;) {
                        TaskState state;
                        try (var turn = queue.select().begin()) { state = search.advance(); }
                        b.release(pressure);
                        pressure = 0;
                        int next = journal.affine().size() + journal.affineConflicts().size();
                        if (next - receipts > 1) throw new AssertionError("entered a second delivery after yield");
                        receipts = next;
                        if (state == TaskState.WAITING || state == TaskState.FINISHED) break;
                    }
                } finally { b.release(pressure); }
                int expected = !facts || engine == Engine.JUMP ? 0 : engine == Engine.PB ? 1 : 3;
                if (receipts != expected) throw new AssertionError("lost deliveries " + engine + " " + receipts);
                var point = search.counts();
                if (search.infeasible() || point == null || point[n - 1].signum() != 0 ||
                        Arrays.stream(point).anyMatch(x -> x.signum() < 0 || x.compareTo(ONE) > 0))
                    throw new AssertionError("unfunded count on resumption");
            } finally { queue.finish(); }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("view ownership leaked");
    }
}
