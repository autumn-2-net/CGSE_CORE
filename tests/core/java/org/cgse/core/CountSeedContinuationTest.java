// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntFunction;

import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** A child may migrate or lose its optional image between any two subscriptions. */
public final class CountSeedContinuationTest {
    private static final int N = 64;
    private static final long MEMORY = 8L << 20;

    public static void main(String[] args) throws Exception {
        var rows = new ArrayList<Constraint>();
        rows.add(CountConflict.bound(0, TEN, false));
        for (int i = 1; i <= N; i++) rows.add(new Constraint(Map.of(0, ONE.negate(), i, ONE), ZERO));
        transfer(rows, List.copyOf(rows), i -> TEN, false);
        var child = new ArrayList<>(rows);
        child.add(CountConflict.bound(0, TWO, false));
        transfer(rows, child, i -> TWO, true);
        var joint = new ArrayList<>(rows);
        joint.add(new Constraint(Map.of(0, ONE, 1, ONE), valueOf(6)));
        // x1 <= x0 and x0+x1 <= 6 tighten x1 even further.
        transfer(rows, joint, i -> valueOf(i == 1 ? 3 : 6), true);
        var other = new ArrayList<>(rows);
        other.set(0, CountConflict.bound(0, valueOf(12), false));
        transfer(rows, other, i -> valueOf(12), true);
        replayLearned();
        for (int turns : new int[]{1, N + 2, 2 * N + 8, 4 * N + 8, 5 * N + 8}) {
            interrupt(rows, child, turns, false);
            interrupt(rows, child, turns, true);
        }
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, 10_000, 10_000, 0, MEMORY, stop::get, System::nanoTime);
    }

    private static CountBounds.Seed parent(List<Constraint> rows, PlanningBudget b, CountBounds.Checkpoints cache) {
        try (var pass = new CountBounds(N + 1, rows, b, rows.size())) {
            while (!pass.step()) {}
            return Objects.requireNonNull(pass.snapshot(cache));
        }
    }

    private static void transfer(List<Constraint> rows, List<Constraint> child, IntFunction<BigInteger> expected,
                                 boolean changed) throws Exception {
        var owner = new PlanningBudget(0, 10_000, MEMORY, () -> false, System::nanoTime);
        var b = budget(new AtomicBoolean());
        var seed = parent(rows, owner, new CountBounds.Checkpoints());
        var worker = Executors.newSingleThreadExecutor();
        try (var pass = LpTurns.visit(b, () -> new CountBounds(N + 1, child, b, rows.size(), seed))) {
            seed.close(); // Same handoff as the branch. No caller alias remains.
            if (b.searchWork() != 0 || b.serviceTicks() > PlanningBudget.WORK_SCALE)
                throw new AssertionError("prepaid cache transfer " + b.serviceTicks());
            boolean migrated = false;
            while (!visit(b, pass)) {
                migrated = true;
                if (worker.submit(() -> visit(b, pass)).get(10, TimeUnit.SECONDS)) break;
            }
            check(pass, expected);
            if (!migrated || b.cacheAccessWork() == 0 || b.cachePreparationWork() != 0 ||
                    (b.searchWork() > 1) != changed) throw new AssertionError("wrong lookup or search charge");
        } finally {
            worker.shutdownNow();
        }
        if (owner.reservedBytes() != 0 || b.reservedBytes() != 0) throw new AssertionError("retained worker");
    }

    private static boolean visit(PlanningBudget b, CountBounds pass) {
        long start = b.serviceTicks();
        boolean done = LpTurns.visit(b, pass::step);
        if (b.serviceTicks() - start > 2 * PlanningBudget.WORK_SCALE)
            throw new AssertionError("unbounded cache visit " + (b.serviceTicks() - start));
        return done;
    }

    private static void interrupt(List<Constraint> rows, List<Constraint> child, int turns, boolean cancel) {
        var stop = new AtomicBoolean();
        var owner = new PlanningBudget(0, 10_000, MEMORY, () -> false, System::nanoTime);
        var b = budget(stop);
        var cache = new CountBounds.Checkpoints();
        try (var pressure = owner.retained(cache);
             var seed = parent(rows, owner, cache);
             var pass = LpTurns.visit(b, () -> new CountBounds(N + 1, child, b, rows.size(), seed))) {
            for (int i = 0; i < turns; i++) if (visit(b, pass)) throw new AssertionError("missing continuation");
            if (b.searchWork() != 0 || pass.snapshot() != null) throw new AssertionError("partial publication");
            if (cancel) {
                stop.set(true);
                try {
                    visit(b, pass);
                    throw new AssertionError("cancellation ignored");
                } catch (CancellationException expected) {
                    if (pass.blocked() || pass.conflictingAssumptions() != null)
                        throw new AssertionError("interrupted cache proof");
                }
            } else {
                if (!owner.tryReserve(MEMORY)) throw new AssertionError("pinned image across visits");
                owner.release(MEMORY);
                while (!visit(b, pass)) {}
                check(pass, i -> TWO);
            }
        }
        if (owner.reservedBytes() != 0 || b.reservedBytes() != 0) throw new AssertionError("retained image");
    }

    private static void check(CountBounds pass, IntFunction<BigInteger> expected) {
        var upper = new BigInteger[N + 1];
        Arrays.setAll(upper, expected);
        if (pass.declined() || pass.blocked() || !Arrays.equals(upper, pass.upperBounds()))
            throw new AssertionError("lost subscriber " + Arrays.toString(pass.upperBounds()));
    }

    private static void replayLearned() {
        // The parent learned sum(x2..xN) <= x0. A joint guard on x0
        // changes the incidence lists. Drop the image as soon as the
        // child has acquired that row, before it finishes subscribing it.
        var terms = new TreeMap<Integer, BigInteger>();
        terms.put(0, ONE.negate());
        for (int i = 2; i <= N; i++) terms.put(i, ONE);
        var owner = new PlanningBudget(0, 10_000, MEMORY, () -> false, System::nanoTime);
        var b = budget(new AtomicBoolean());
        var cache = new CountBounds.Checkpoints();
        var guard = new Constraint(Map.of(0, ONE, 1, ONE), TWO);
        try (var pressure = owner.retained(cache);
             var root = new CountBounds(N + 1, List.of(), owner, 0)) {
            root.learnGlobal(List.of(new Constraint(terms, ZERO)));
            while (!root.step()) {}
            try (var seed = Objects.requireNonNull(root.snapshot(cache));
                 var pass = LpTurns.visit(b, () -> new CountBounds(N + 1, List.of(guard), b, 0, seed))) {
                boolean evicted = false;
                while (true) {
                    long before = b.serviceTicks() - b.threadTicks();
                    boolean rebuilt = b.searchWork() > 0;
                    if (visit(b, pass)) break;
                    if (rebuilt && !evicted && b.serviceTicks() - b.threadTicks() > before) {
                        if (!owner.tryReserve(MEMORY)) throw new AssertionError("replay pinned the image");
                        owner.release(MEMORY);
                        long paid = b.threadTicks();
                        long service = b.serviceTicks();
                        if (visit(b, pass) || b.threadTicks() == paid ||
                                b.serviceTicks() - service != b.threadTicks() - paid)
                            throw new AssertionError("missing paid subscription on the retained row");
                        evicted = true;
                    }
                }
                if (!evicted) throw new AssertionError("missing learned row transfer");
                check(pass, i -> TWO);
            }
        }
        if (owner.reservedBytes() != 0 || b.reservedBytes() != 0) throw new AssertionError("replay leak");
    }
}
