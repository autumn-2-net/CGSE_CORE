// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import org.cgse.core.ExactLinearProgram.Constraint;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** Independent four-edge enumeration, including mixed signs and overlapping pure rows. */
public final class CountTransitTest {
    private record Model(List<Constraint> rows, BigInteger[] lo, BigInteger[] hi) {
        long terms() { return rows.stream().mapToLong(r -> r.terms().size()).sum(); }

        boolean valid(BigInteger[] x) {
            if (x == null || x.length != lo.length) return false;
            for (int i = 0; i < x.length; i++)
                if (x[i].compareTo(lo[i]) < 0 || x[i].compareTo(hi[i]) > 0) return false;
            for (var row : rows) {
                var value = ZERO;
                for (var e : row.terms().entrySet()) value = value.add(x[e.getKey()].multiply(e.getValue()));
                if (value.compareTo(row.upper()) > 0) return false;
            }
            return true;
        }
    }

    private static void require(boolean condition) {
        if (!condition) throw new AssertionError("transport invariant");
    }

    private static Constraint row(BigInteger limit, int... pairs) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < pairs.length; i += 2) terms.put(pairs[i], valueOf(pairs[i + 1]));
        return new Constraint(terms, limit);
    }

    // With lo = 3, every balanced point is lo + (t, q-t, q-t, t).
    // The last column is fixed and intentionally does not belong to the flow.
    private static Model model(BigInteger q, BigInteger t, int offset, int seed) {
        var b = q.add(valueOf(6));
        var u = q.add(valueOf(3));
        var total = t.shiftLeft(3).subtract(q.multiply(valueOf(5))).subtract(valueOf(6));
        var rows = new ArrayList<>(List.of(
                row(b.negate().add(TWO), 0, -1, 1, -1, 4, 2),
                row(b.negate(), 2, -1, 3, -1),
                row(b, 0, 1, 2, 1),
                row(b, 1, 1, 3, 1),
                row(total.add(valueOf(offset == 1 ? 7 : 0)), 0, 3, 1, -5),
                row(total.negate().add(ONE).subtract(valueOf(offset)), 0, -3, 1, 5, 4, 1),
                row(u, 0, 1)));
        if ((seed & 1) != 0) rows.add(row(u.shiftLeft(1), 0, 1, 3, 1));
        Collections.shuffle(rows, new Random(seed));
        var l = valueOf(3);
        return new Model(rows, new BigInteger[] {l,l,l,l,ONE}, new BigInteger[] {u,u,u,u,ONE});
    }

    private static PlanningBudget budget(AtomicBoolean cancelled, long bytes) {
        return new PlanningBudget(0, 262144, 262144, 8192, bytes, cancelled::get, System::nanoTime);
    }

    private static long solve(Model m, boolean feasible, ExecutorService executor) throws Exception {
        var b = budget(new AtomicBoolean(), 16L << 20);
        long quantum = executor == null ? Long.MAX_VALUE : 1;
        try (var worker = new CountTransit(m.rows, m.lo, m.hi, m.terms(), b, quantum)) {
            int pauses = 0;
            while (true) {
                if (worker.paused()) worker.resume(quantum);
                if (executor != null && (pauses & 1) == 0) {
                    executor.submit(() -> { while (!worker.step()) {} }).get();
                } else while (!worker.step()) {}
                if (!worker.paused()) break;
                b.check();
                require(++pauses <= b.searchWork() && worker.counts() == null);
            }
            require(worker.work() + pauses == b.searchWork());
            require(feasible ? m.valid(worker.counts()) : worker.counts() == null);
            return worker.work();
        } finally {
            require(b.reservedBytes() == 0);
        }
    }

    private static void scope(Model m) {
        var b = budget(new AtomicBoolean(), 16L << 20);
        try (var views = CountModelViews.create(m.rows, m.lo, m.hi, b); var search = new CountViewSearch(views, b)) {
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            require(!search.startTransport());
            search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
            require(search.startTransport());
            while (!search.step()) {}
            require(!search.infeasible() && m.valid(search.counts()));
            search.feedback(search.candidateOrigin(), CountViewSearch.CandidateOutcome.REJECTED, 1);
            require(search.resumable());
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            search.resume();
            require(search.candidateOrigin() == null && search.counts() == null);
            while (!search.step()) {}
            require(!search.infeasible());
        }
        require(b.reservedBytes() == 0);
        var plan = CountModelReplay.solve("main-counts", m.rows, m.lo, m.hi, b, b.remainingWork());
        require(!plan.infeasible() && m.valid(plan.counts()) && b.reservedBytes() == 0);
    }

    private static void resources(Model m) {
        var stop = new AtomicBoolean();
        var b = budget(stop, 16L << 20);
        try (var arm = new CountTransit(m.rows, m.lo, m.hi, m.terms(), b, 1)) {
            do {
                if (arm.paused()) arm.resume(1);
                while (!arm.step()) {}
                require(arm.paused());
            } while (b.searchWork() < 20);
            stop.set(true);
            try {
                arm.resume(1);
                throw new AssertionError("cancel ignored");
            } catch (CancellationException expected) {
                require(arm.counts() == null);
            }
        }
        require(b.reservedBytes() == 0);
        var tiny = budget(new AtomicBoolean(), 128);
        try (var arm = new CountTransit(m.rows, m.lo, m.hi, m.terms(), tiny, 10)) {
            require(arm.step() && !arm.paused() && arm.counts() == null);
        }
        require(tiny.reservedBytes() == 0);
    }

    private static void boundary(Model m) throws Exception {
        long work = solve(m, true, null);
        for (long cap : new long[] {work, work - 1}) {
            var b = new PlanningBudget(0, cap, cap, 0, 16L << 20, () -> false, System::nanoTime);
            try (var arm = new CountTransit(m.rows, m.lo, m.hi, m.terms(), b, cap)) {
                try {
                    while (!arm.step()) {}
                    if (cap == work) require(m.valid(arm.counts()) && b.remainingWork() == 0);
                    else require(arm.counts() == null);
                } catch (PlanningBudget.Exhausted interrupted) {
                    require(cap < work && arm.counts() == null);
                }
            }
            require(b.reservedBytes() == 0);
        }
    }

    private static void negative(Model m) {
        var b = budget(new AtomicBoolean(), 16L << 20);
        try (var views = CountModelViews.create(m.rows, m.lo, m.hi, b); var search = new CountViewSearch(views, b)) {
            require(search.startTransport());
            while (!search.step()) {}
            require(search.counts() == null && !search.infeasible());
            // Pricing remains eligible after a declined transport. A fresh
            // negative trial cannot claim the original proof domain.
            require(search.startPricedSearch(null));
            while (!search.step()) {}
            require(search.counts() == null && !search.infeasible() && !search.startPricedSearch(null));
            require(search.resumable());
        }
        require(b.reservedBytes() == 0);
    }

    private static void duplicateSides() throws Exception {
        var model = model(valueOf(13), valueOf(5), 0, 1);
        long ordinary = solve(model, true, null);
        var sides = new ArrayList<>(model.rows);
        // Substitution turns (3,-5, k) into the same left side. Include a
        // stronger final copy so an index that keeps the first row fails.
        for (int k = 1; k <= 64; k++) {
            sides.add(row(valueOf(k - 23), 0, 3, 1, -5, 4, k));
            sides.add(row(valueOf(k + 39), 0, -3, 1, 5, 4, k));
        }
        Collections.reverse(sides);
        long repeated = solve(new Model(sides, model.lo, model.hi), true, null);
        require(repeated > ordinary);
    }

    // The same four queue positions describe different vertices on
    // successive paths. Every component needs an interior pivot and
    // uses both orientations. A stale inverse slot loses a component.
    private static Model disconnected(int n) {
        var rows = new ArrayList<Constraint>();
        var lo = new BigInteger[4 * n];
        var hi = new BigInteger[lo.length];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, TEN);
        for (int a = 0; a < lo.length; a += 4) {
            int b = a + 1, c = a + 2, d = a + 3;
            rows.add(row(TEN.negate(), a, -1, b, -1));
            rows.add(row(TEN.negate(), c, -1, d, -1));
            rows.add(row(TEN, a, 1, c, 1));
            rows.add(row(TEN, b, 1, d, 1));
            long target = 2L * (1 + a % 9) - 10;
            rows.add(row(valueOf(target), a, 1, b, -1));
            rows.add(row(valueOf(-target), a, -1, b, 1));
        }
        return new Model(rows, lo, hi);
    }

    public static void main(String[] args) throws Exception {
        for (int seed = 0; seed < 96; seed++) {
            int n = seed % 5 + 1;
            var m = model(valueOf(n), valueOf((seed * 37L) % (n + 1)), seed % 3, seed);
            boolean feasible = false;
            int combinations = (n + 1) * (n + 1) * (n + 1) * (n + 1);
            for (int i = 0; i < combinations; i++) {
                var x = m.lo.clone();
                int code = i;
                for (int j = 0; j < 4; j++, code /= n + 1)
                    x[j] = x[j].add(valueOf(code % (n + 1)));
                if (m.valid(x)) feasible = true;
            }
            solve(m, feasible, null);
        }
        var wide = model(ONE.shiftLeft(180), ONE.shiftLeft(103).add(TEN), 0, 123);
        var worker = Executors.newSingleThreadExecutor();
        try {
            require(solve(wide, true, null) == solve(wide, true, worker));
            var sparse = disconnected(19);
            require(solve(sparse, true, null) == solve(sparse, true, worker));
            boundary(sparse);
        } finally {
            worker.shutdownNow();
        }
        boundary(wide);
        negative(model(TEN, valueOf(4), 2, 23));
        resources(wide);
        duplicateSides();
        scope(model(TEN, valueOf(4), 0, 45));
    }
}
