// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.cgse.core.CountNumericRelaxation.Result;
import org.cgse.core.CountSparseRelaxation.Snapshot;
import org.cgse.core.ExactLinearProgram.Constraint;

/** Independent feed-forward LP recurrence with branch-local bounds. */
public final class CountSparseSnapshotTest {
    static final long LIMIT = 2_000_000;
    static final long MEMORY = 96L << 20;
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static BigInteger bi(long x) { return BigInteger.valueOf(x); }
    static Constraint bound(int j, int sign, long rhs) {
        return new Constraint(Map.of(j, bi(sign)), bi(rhs));
    }

    // Each variable consumes previous-stage outputs and has a minimum.
    // The objective -sum(w_j * x_j) with w_j > 0 selects the least solution.
    record Problem(List<Constraint> rows, BigInteger[] c, double[] exact, boolean impossible) {
        static Problem chain(int n, int seed, int width, int changes, int branch) {
            var rand = new Random(seed);
            var rng = new Random(377L * branch + 1);
            var rows = new ArrayList<Constraint>(n);
            var c = new BigInteger[n];
            int stage = (n + 4) / 5;
            var exact = new double[n];
            int cut = branch == 0 ? -1 : rng.nextInt(n);
            int offset = 8 + seed % 5;
            for (int i = 0; i < n; i++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                terms.put(i, bi(-1));
                c[i] = bi(-1 - rand.nextInt(13));
                int first = i / stage * stage - stage;
                if (first >= 0) for (int j = 0; j < width; j++)
                    terms.put(first + rand.nextInt(stage), bi(1));
                int delta = 1 + rand.nextInt(6);
                if ((changes & 1) != 0 && rng.nextInt(3) == 1) delta -= 3 + rng.nextInt(12);
                rows.add(new Constraint(terms, bi(-delta)));
                double x = delta;
                for (int j : terms.keySet()) if (j < i) x += exact[j];
                if (i == cut && (changes & 2) != 0) x = Math.max(x, offset);
                exact[i] = Math.max(0, x);
            }
            Collections.shuffle(rows, new Random(seed * 63L));
            if (cut >= 0 && (changes & 2) != 0) rows.add(bound(cut, -1, -offset));
            if (cut >= 0 && (changes & 4) != 0)
                rows.add(bound(n - 1, 1, (long) exact[n - 1] - 1));
            return new Problem(List.copyOf(rows), c, exact, cut >= 0 && (changes & 4) != 0);
        }

        void verify(Result result) {
            check(result != null && result.phaseOneInfeasible() == impossible);
            if (impossible) check(result.point() == null);
            else check(Arrays.equals(result.point(), exact));
            // Validate the tentative dual in the original unscaled coordinates.
            var dual = result.dual().clone();
            var residual = new double[c.length];
            double objective = 0;
            for (int i = 0; i < rows.size(); i++) {
                var a = rows.get(i);
                check(Math.abs(dual[i] - Math.rint(dual[i])) < 1e-6);
                dual[i] = Math.rint(dual[i]);
                check(dual[i] >= 0);
                objective += dual[i] * a.upper().doubleValue();
                for (var term : a.terms().entrySet())
                    residual[term.getKey()] += dual[i] * term.getValue().doubleValue();
            }
            for (int j = 0; j < c.length; j++) {
                check(residual[j] >= (impossible ? 0 : c[j].doubleValue()));
                if (!impossible) objective -= exact[j] * c[j].doubleValue();
            }
            check(impossible ? objective < 0 : objective == 0);
        }

        Result solve(CountSparseRelaxation session, PlanningBudget budget, boolean sliced) {
            for (int i = 0; i < 10000; i++) {
                var r = sliced ? LpTurns.visit(budget, () -> session.solve(c.length, rows, c, budget))
                        : session.solve(c.length, rows, c, budget);
                if (!session.pending()) { verify(r); return r; }
                check(r == null && session.snapshot() == null);
            }
            throw new AssertionError("No progress");
        }
    }

    static PlanningBudget account() {
        return new PlanningBudget(0, 60_000_000, 60_000_000, 1_000_000, MEMORY, () -> false, System::nanoTime);
    }

    static void views() {
        var p = Problem.chain(80, 1205, 3, 0, 0);
        var b = account();
        var q = Problem.chain(80, 1205, 3, 1, 3);
        var c = Problem.chain(80, 1205, 3, 3, 7);
        var z = Problem.chain(80, 1205, 3, 7, 8);
        Snapshot frozen;
        try (var parent = new CountSparseRelaxation(true)) {
            p.solve(parent, b, false);
            long used = b.searchWork();
            frozen = parent.snapshot();
            check(frozen != null && b.searchWork() == used && b.cachePreparationWork() > 0);
            Arrays.fill(parent.basic(), 0);
            Arrays.fill(p.c(), bi(17));
        }
        long held = b.reservedBytes();
        try (frozen) {
            try (var first = new CountSparseRelaxation(frozen)) {
                q.solve(first, b, true);
                check(first.warm());
                c.solve(first, b, false);
                check(first.warm());
                try (var next = first.snapshot(); var child = new CountSparseRelaxation(next)) {
                    check(next != null);
                    c.solve(child, b, true);
                    check(child.warm());
                    // Dropping a border invalidates the inherited coefficient model.
                    q.solve(child, b, false);
                    check(!child.warm());
                }
            }
            try (var ray = new CountSparseRelaxation(frozen)) {
                z.solve(ray, b, true);
                check(ray.warm() && ray.snapshot() == null);
                q.solve(ray, b, false);
                check(!ray.warm());
            }
            try (var other = new CountSparseRelaxation(frozen)) {
                Problem.chain(80, 1205, 5, 1, 4).solve(other, b, false);
                check(!other.warm());
            }
            try (var objective = new CountSparseRelaxation(frozen)) {
                var changed = Problem.chain(80, 1205, 3, 1, 9);
                changed.c()[0] = bi(-100_000);
                changed.solve(objective, b, false);
                check(!objective.warm());
            }
            var another = account();
            try (var cross = new CountSparseRelaxation(frozen)) {
                q.solve(cross, another, false);
                check(!cross.warm());
            }
            check(another.reservedBytes() == 0 && b.reservedBytes() == held);
        }
        frozen.close();
        check(frozen.retain() == null && b.reservedBytes() == 0);
    }

    static void limits() {
        var p = Problem.chain(80, 102, 3, 0, 0);
        var q = Problem.chain(80, 102, 3, 3, 3);
        var b = account();
        try (var actor = new CountSparseRelaxation()) {
            p.solve(actor, b, false);
            long room = b.availableBytes();
            b.reserve(room);
            try (var guard = b.retained((bytes, pressure) -> { throw new AssertionError("Snapshot displaced live work"); })) {
                check(actor.snapshot() == null);
            }
            b.release(room);
            try (var snap = actor.snapshot()) {
                check(snap != null);
                long live = b.reservedBytes();
                room = b.availableBytes();
                b.reserve(room);
                try (var guard = b.retained((bytes, pressure) -> { throw new AssertionError("Handle displaced live work"); })) {
                    check(snap.retain() == null);
                } finally { b.release(room); }
                try (var child = new CountSparseRelaxation(snap)) {
                    room = b.availableBytes();
                    b.reserve(room);
                    check(child.solve(80, q.rows(), q.c(), b) == null);
                    check(child.snapshot() == null);
                    b.release(room);
                }
                check(b.reservedBytes() == live);
                for (int turns : new int[] {1, 2, 3, 4}) {
                    try (var child = new CountSparseRelaxation(snap, true)) {
                        for (int k = 0; k < turns; k++) {
                            var r = LpTurns.visit(b, () -> child.solve(80, q.rows(), q.c(), b));
                            if (r != null) { q.verify(r); break; }
                            check(child.pending() && child.snapshot() == null);
                        }
                    }
                    check(b.reservedBytes() == live);
                }
            }
        }
        check(b.reservedBytes() == 0);
        var noCache = new PlanningBudget(0, LIMIT, LIMIT, 0, MEMORY, () -> false, System::nanoTime);
        try (var actor = new CountSparseRelaxation()) {
            p.solve(actor, noCache, false);
            check(actor.snapshot() == null);
        }
        check(noCache.reservedBytes() == 0);
    }

    static void parallel() throws Exception {
        var pool = Executors.newFixedThreadPool(3);
        try {
            for (int seed = 2027; seed <= 2029; seed++) {
                var b = account();
                var memory = new PlanningMemory(MEMORY);
                b.memory(memory);
                var parent = new CountSparseRelaxation();
                var p = Problem.chain(120, seed, 4, 0, 0);
                p.solve(parent, b, false);
                var snap = parent.snapshot();
                var gate = new CyclicBarrier(4);
                var tasks = new ArrayList<Future<Void>>();
                for (int id = 0; id < 3; id++) {
                    var actor = new CountSparseRelaxation(snap);
                    int x = id, s = seed;
                    tasks.add(pool.submit(() -> {
                        try (actor) {
                            gate.await(10, TimeUnit.SECONDS);
                            for (int i = 1; i <= 12; i++) {
                                var r = Problem.chain(120, s, 4, i == 12 ? 3 : 1, 100 * x + i);
                                r.solve(actor, b, true);
                                check(actor.warm());
                            }
                        }
                        return null;
                    }));
                }
                snap.close();
                gate.await(10, TimeUnit.SECONDS);
                try (parent) {
                    for (int i = 1; i <= 12; i++) Problem.chain(120, seed, 4, 1, i * 52).solve(parent, b, false);
                }
                for (var task : tasks) task.get(30, TimeUnit.SECONDS);
                check(memory.used() == 0 && b.reservedBytes() == 0);
                b.closeMemory();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    static void cancelled() {
        var p = Problem.chain(64, 38, 5, 0, 0);
        var q = Problem.chain(64, 38, 5, 3, 9);
        for (int delay = 0; delay < 18; delay++) {
            var left = new AtomicInteger(Integer.MAX_VALUE);
            var b = new PlanningBudget(0, LIMIT, MEMORY, () -> left.getAndDecrement() == 0, System::nanoTime);
            try (var actor = new CountSparseRelaxation()) {
                p.solve(actor, b, false);
                long paid = b.reservedBytes();
                boolean published = false;
                left.set(delay);
                try (var snap = actor.snapshot()) {
                    published = true;
                    try (var child = new CountSparseRelaxation(snap)) { q.solve(child, b, true); }
                } catch (CancellationException expected) {
                    check(left.get() < 0);
                }
                if (!published) check(b.reservedBytes() == paid);
                else check(b.reservedBytes() >= paid);
                left.set(Integer.MAX_VALUE);
                try (var retry = actor.snapshot()) { check(retry != null); }
            }
            check(b.reservedBytes() == 0);
        }
    }


    static void generations() {
        var b = account();
        var rows = new ArrayList<>(List.of(bound(0, 1, 6), bound(1, 1, 5),
                bound(0, -1, -1), new Constraint(Map.of(0, bi(1), 1, bi(1)), bi(9))));
        var c = new BigInteger[] {bi(2), bi(1)};
        var original = new Problem(rows, c, new double[] {6, 3}, false);
        Snapshot seed;
        try (var actor = new CountSparseRelaxation(true)) {
            original.solve(actor, b, true);
            seed = actor.snapshot();
            check(seed != null);
        }
        // A prepared projection may be discarded as soon as its owner closes.
        rows.clear();
        c[0] = bi(0);
        try (seed) {
            var v = new ArrayList<>(List.of(bound(0, 1, 7), bound(1, 1, 6),
                    bound(0, -1, -1), new Constraint(Map.of(0, bi(1), 1, bi(1)), bi(9))));
            var cost = new BigInteger[] {bi(2), bi(1)};
            Snapshot next = seed.retain();
            for (int k = 6; k >= 2; k--) {
                v.add(bound(0, 1, k));
                var p = new Problem(List.copyOf(v), cost, new double[] {k, Math.min(6, 9-k)}, false);
                try (var saved = next; var child = new CountSparseRelaxation(saved, true)) {
                    check(saved != null);
                    p.solve(child, b, true);
                    check(child.warm());
                    next = child.snapshot();
                    check(next != null);
                }
            }
            next.close();
            try (var other = new CountSparseRelaxation(seed, true)) {
                var p = Problem.chain(2, 3, 1, 0, 0);
                p.solve(other, b, false);
                check(!other.warm());
            }
            try (var other = new CountSparseRelaxation(seed, true)) {
                var p = new Problem(List.of(v.get(1), v.get(0), v.get(2), v.get(3)), cost, new double[] {7, 2}, false);
                p.solve(other, b, false);
                check(!other.warm());
            }
        }
        check(b.reservedBytes() == 0);
    }

    static void reentrantClose() {
        var gate = new java.util.concurrent.atomic.AtomicReference<Snapshot>();
        var b = new PlanningBudget(0, LIMIT, MEMORY, () -> {
            var old = gate.getAndSet(null);
            if (old != null) old.close();
            return false;
        }, System::nanoTime);
        try (var s = new CountSparseRelaxation()) {
            Problem.chain(12, 338, 2, 0, 0).solve(s, b, false);
            try (var snap = s.snapshot()) {
                check(snap != null);
                gate.set(snap);
                check(snap.retain() == null);
            }
        }
        check(b.reservedBytes() == 0);
    }

    static void sharedCancellation() throws Exception {
        var b = account();
        var mem = new PlanningMemory(MEMORY);
        b.memory(mem);
        var pool = Executors.newFixedThreadPool(3);
        var gate = new CountDownLatch(3);
        var release = new CountDownLatch(1);
        try (var root = new CountSparseRelaxation()) {
            Problem.chain(80, 514, 3, 0, 0).solve(root, b, false);
            try (var saved = root.snapshot()) {
                var work = new ArrayList<Future<Boolean>>();
                for (int k = 1; k <= 3; k++) {
                    var variant = Problem.chain(80, 514, 3, 3, k);
                    work.add(pool.submit(() -> {
                        try (var child = new CountSparseRelaxation(saved, true)) {
                            check(LpTurns.visit(b, () -> child.solve(80, variant.rows(), variant.c(), b)) == null && child.pending());
                            gate.countDown();
                            check(release.await(10, TimeUnit.SECONDS));
                            try {
                                child.solve(80, variant.rows(), variant.c(), b);
                                return false;
                            } catch (CancellationException signal) {
                                return !child.pending() && child.snapshot() == null;
                            }
                        }
                    }));
                }
                check(gate.await(10, TimeUnit.SECONDS));
                saved.close();
                root.close();
                check(b.reservedBytes() > 0 && mem.used() == b.reservedBytes());
                b.cancel();
                release.countDown();
                for (var result : work) check(result.get(10, TimeUnit.SECONDS));
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        check(mem.used() == 0 && b.reservedBytes() == 0);
        b.closeMemory();
    }

    public static void main(String[] args) throws Exception {
        views();
        limits();
        generations();
        reentrantClose();
        sharedCancellation();
        cancelled();
        parallel();
        System.out.println("PASS sparse snapshot, RHS, append, cap, interruption, owner, parallel, reclamation");
    }
}
