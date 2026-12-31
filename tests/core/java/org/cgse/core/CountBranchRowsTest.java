// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import static java.math.BigInteger.*;
import static org.cgse.core.CountConflict.bound;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Original material rows, canonical firing counts and child guards have different lifetimes. */
public final class CountBranchRowsTest {
    private static final int WIDTH = 257;

    public static void main(String[] args) throws Exception {
        shared();
        cancelled();
        race();
        System.out.println("CountBranchRowsTest PASS");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static PlanningBudget budget(AtomicBoolean cancel) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, cancel::get, System::nanoTime);
    }

    private static <K> long visit(IntegerCountBranch<K> branch) {
        var b = branch.budget;
        long before = b.threadTicks();
        CountFrontierChecks.visit(b, 1, () -> {
            branch.run(List.of(), List.of(), List.of(), null, () -> false);
            return true;
        });
        return b.threadTicks() - before;
    }

    private static GraphRecipe<Integer> wide(boolean lastDiffers) {
        var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
        var outputs = new LinkedHashMap<Integer, Long>();
        for (int i = 0; i < WIDTH; i++) {
            inputs.add(new GraphRecipe.Slot<>(i, 1));
            outputs.put(i, lastDiffers && i == WIDTH - 1 ? 2L : 1L);
        }
        String id = lastDiffers ? "gain" : "return";
        return new GraphRecipe<>(id, id, inputs, outputs);
    }

    private static RecipeCountModel<Integer> model(PlanningBudget budget) {
        var rules = List.of(
                new GraphRecipe<>("same", "same", List.of(new GraphRecipe.Slot<>(0, 1)), Map.of(0, 1L)),
                wide(false), wide(true),
                new GraphRecipe<>("config", "config", List.of(new GraphRecipe.Slot<>(0, 1, 0, true)), Map.of(0, 1L)),
                new GraphRecipe<>("token", "token", List.of(new GraphRecipe.Slot<>(0, 1, 0, true, true),
                        new GraphRecipe.Slot<>(1, 1)), Map.of(0, 1L, 1, 1L)),
                new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(0, 1)), Map.of(WIDTH, 1L)));
        return RecipeCountModel.forShell(rules, Map.of(WIDTH, ONE), Map.of(0, 1L), Set.of(), budget);
    }

    private static void shared() {
        var b = budget(new AtomicBoolean());
        try (var m = model(b); var execution = CountExecution.deferred(m, b)) {
            var guard = bound(1, ONE, true);
            long held = b.reservedBytes(), opening;
            try (var first = new IntegerCountBranch<>(m, execution, WIDTH, 1, m.stock, Map.of(),
                    Set.of(), false, false, b, 0, List.of(guard))) {
                opening = first.openingBytes();
                check(visit(first) == PlanningBudget.WORK_SCALE && !first.initialized,
                        "first column did not yield");
                check(!first.assumptionsClosed && !first.proofContradiction, "partial scan produced proof");
            }
            long retained = b.reservedBytes() - held;
            check(retained > 0 && retained < opening, "partial identity did not transfer");
            try (var denied = new IntegerCountBranch<>(m, execution, WIDTH, 1, m.stock, Map.of(),
                    Set.of(), false, false, b, 0, List.of(guard))) {
                long pressure = b.availableBytes() - denied.openingBytes() + 1;
                b.reserve(pressure);
                try {
                    visit(denied);
                    check(denied.state == IntegerCountBranch.State.UNRESOLVED && !denied.assumptionsClosed &&
                            !denied.proofContradiction, "refused workspace closed a subspace");
                } finally {
                    b.release(pressure);
                }
            }
            check(b.reservedBytes() == held + retained, "refusal discarded paid progress");
            var old = List.copyOf(m.constraints);
            try (var child = new IntegerCountBranch<>(m, execution, WIDTH, 1, m.stock, Map.of(),
                    Set.of(), false, false, b, 0, List.of(guard))) {
                check(child.openingBytes() + retained == opening, "second admission billed a retained row twice");
                long paid = visit(child);
                check(!child.initialized && paid == PlanningBudget.WORK_SCALE, "wide comparison was not sliced");
                var replacement = bound(5, ONE, false);
                m.constraints.set(0, replacement);
                m.constraints.add(bound(2, ONE, false));
                while (!child.initialized) {
                    long spent = visit(child);
                    check(spent > 0 && spent <= 3L * PlanningBudget.WORK_SCALE, "unbounded or idle setup");
                    paid += spent;
                }
                long preparation = (m.recipes.size() - 3L) * PlanningBudget.WORK_SCALE +
                        2L * (WIDTH + 1) * PlanningBudget.Operation.SCAN.ticks;
                check(paid >= preparation && paid <= preparation + 2L * PlanningBudget.WORK_SCALE,
                        "column restarted or missed a port");
                int start = old.size();
                check(child.globalRows == start + 2 &&
                        child.linearConstraints.subList(0, start).equals(old) &&
                        child.linearConstraints.get(start).equals(bound(0, ZERO, false)) &&
                        child.linearConstraints.get(start + 1).equals(bound(1, ZERO, false)) &&
                        child.linearConstraints.get(start + 2) == guard, "wrong global prefix or guard");
                try (var next = new IntegerCountBranch<>(m, execution, WIDTH, 1, m.stock, Map.of(),
                        Set.of(), false, false, b, 0, List.of())) {
                    visit(next);
                    check(next.initialized && next.globalRows == m.constraints.size() + 2 &&
                            next.linearConstraints.get(0) == replacement &&
                            next.linearConstraints.get(next.globalRows - 1) == child.linearConstraints.get(start + 1),
                            "stale material rows, private guards or rebuilt identity");
                    check(child.linearConstraints.get(0) == old.get(0), "replacement changed a pending proof");
                }
                BranchTurns.drive(child);
                check(child.assumptionsClosed && !child.proofContradiction &&
                        child.learnedChoices.contains(new CountConflict(List.of(guard))), "guard escaped");
            }
            check(b.reservedBytes() == held + 2 * retained, "identity lifetime");
        }
        check(b.reservedBytes() == 0, "model leak");
    }

    private static void cancelled() {
        var cancel = new AtomicBoolean();
        var b = budget(cancel);
        try (var m = model(b); var execution = CountExecution.deferred(m, b);
             var branch = new IntegerCountBranch<>(m, execution, WIDTH, 1, m.stock, Map.of(),
                     Set.of(), false, false, b, 0, List.of())) {
            visit(branch);
            visit(branch);
            cancel.set(true);
            try {
                visit(branch);
                throw new AssertionError("cancelled scan continued");
            } catch (CancellationException expected) {
                check(!branch.initialized && !branch.assumptionsClosed, "cancelled scan was published");
            }
        }
        check(b.reservedBytes() == 0, "cancelled cursor leak");
    }

    /** A material callback stops one worker mid-column. A sibling must yield
     * without waiting in a model monitor or observing a partial answer. */
    private static final class Key {
        final CountDownLatch entered = new CountDownLatch(1), leave = new CountDownLatch(1);
        volatile boolean armed;

        @Override public int hashCode() {
            if (armed) {
                entered.countDown();
                try { check(leave.await(10, TimeUnit.SECONDS), "blocked sibling"); }
                catch (InterruptedException failure) { throw new AssertionError(failure); }
            }
            return System.identityHashCode(this);
        }
    }

    private static void race() throws Exception {
        var b = budget(new AtomicBoolean());
        var key = new Key();
        var other = new Key();
        var recipe = new GraphRecipe<>("id", "id", List.of(new GraphRecipe.Slot<>(key, 1),
                new GraphRecipe.Slot<>(other, 1)), Map.of(key, 1L, other, 1L));
        var worker = Executors.newSingleThreadExecutor();
        try (var m = RecipeCountModel.forShell(List.of(recipe), Map.of(key, ONE), Map.of(key, 1L), Set.of(), b);
             var execution = CountExecution.deferred(m, b);
             var owner = new IntegerCountBranch<>(m, execution, key, 1, m.stock, Map.of(), Set.of(),
                     false, false, b, 0, List.of());
             var sibling = new IntegerCountBranch<>(m, execution, key, 1, m.stock, Map.of(), Set.of(),
                     false, false, b, 0, List.of())) {
            key.armed = true;
            var first = worker.submit(() -> visit(owner));
            try {
                check(key.entered.await(10, TimeUnit.SECONDS), "owner did not start");
                check(visit(sibling) == 0 && !sibling.initialized, "sibling repeated or published partial work");
            } finally {
                key.armed = false;
                key.leave.countDown();
                first.get(10, TimeUnit.SECONDS);
            }
            visit(sibling);
            if (!owner.initialized) visit(owner);
            check(owner.initialized && sibling.initialized && owner.globalRows == m.constraints.size() + 1 &&
                    owner.linearConstraints.get(owner.globalRows - 1) == sibling.linearConstraints.get(sibling.globalRows - 1),
                    "workers did not share the finished row");
            check(owner.workspace() == sibling.workspace(), "overlapping admissions counted a shared row twice");
        } finally {
            worker.shutdownNow();
        }
        check(b.reservedBytes() == 0, "parallel leak");
    }
}
