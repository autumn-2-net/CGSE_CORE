// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** A short service turn is insufficient evidence of a cache miss. */
public final class CountScheduleLookupTest {
    private static final int N = 129;
    private static final String REUSE = "count_schedule_reuse";

    public static void main(String[] args) throws Exception {
        var cold = branch(Mode.COLD, 1_000_000);
        var hit = branch(Mode.WORD, 1_000_000);
        check(hit.branchTicks < cold.branchTicks, "restarted the scheduler after a positive hit");
        branch(Mode.WORD, hit.totalWork);
        branch(Mode.EARLY, hit.totalWork - 1);
        check(branch(Mode.PAUSED, 1_000_000).branchTicks < cold.branchTicks, "discarded paid schedule progress");
        check(branch(Mode.DISABLED, 1_000_000).equals(cold), "disabled word memo changed the solve");
        collisions();
        var worker = Executors.newSingleThreadExecutor();
        try {
            leases(worker, false);
            leases(worker, true);
        } finally { worker.shutdownNow(); }
    }

    private enum Mode { COLD, WORD, EARLY, PAUSED, DISABLED }

    private static PlanningBudget budget(long limit, boolean disabled) {
        var b = new PlanningBudget(0, limit, 1_000_000, 32768, 64L << 20, () -> false, System::nanoTime);
        // Recovery can deliver an already ordered word without scheduling.
        return b.disableAlgorithms(disabled ? Set.of(CountAlgorithm.RECOVERY.id, REUSE) :
                Set.of(CountAlgorithm.RECOVERY.id));
    }

    private static List<GraphRecipe<Integer>> rules(boolean chain) {
        var result = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 0; i < N; i++) result.add(new GraphRecipe<>("r" + i, "",
                List.of(new GraphRecipe.Slot<>(chain ? i : 0, 1L)), Map.of(chain ? i + 1 : N, 1L)));
        return result;
    }

    private static BigInteger[] counts() {
        var result = new BigInteger[N];
        Arrays.fill(result, BigInteger.ONE);
        return result;
    }

    private static PlanStep word(List<GraphRecipe<Integer>> rules, Map<Integer, Long> stock, BigInteger[] counts) {
        var path = new ArrayList<PlanStep>();
        var bindings = new LinkedHashMap<String, GraphRecipe<Integer>>();
        for (int i = 0; i < N; i++) {
            var rule = rules.get(i);
            bindings.put(rule.id(), rule);
            path.add(PlanStep.batch(rule.id(), counts[i]));
        }
        var word = new PlanStep.Sequence(path);
        var plan = new GraphPlan<>(N, 1, false, word, bindings, stock, Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        return word;
    }

    private record Cost(long totalWork, long branchTicks) {}

    private static Cost branch(Mode mode, long limit) {
        var b = budget(limit, mode == Mode.DISABLED);
        var rules = rules(true);
        var stock = Map.of(0, 1L);
        try (var model = RecipeCountModel.create(new GraphCompiler<>(rules), N, 1, stock,
                Map.of(), Set.of(), Set.of(), true, b);
             var pool = new CountScheduleContinuations<>(model, b);
             var execution = CountExecution.deferred(model, b);
             var branch = new IntegerCountBranch<>(model, execution, N, 1, stock, Map.of(), Set.of(),
                     false, true, b, 0, List.of(), pool)) {
            var vector = counts();
            boolean hit = mode == Mode.WORD || mode == Mode.EARLY;
            if (hit || mode == Mode.DISABLED) pool.remember(vector, word(rules, stock, vector));
            CountSchedule<Integer> paid = null;
            if (mode == Mode.PAUSED) {
                var wrong = vector.clone();
                wrong[N - 1] = BigInteger.TWO;
                check(pool.retain(pool.acquire(wrong)), "first queue entry");
                paid = pool.acquire(vector);
                for (int i = 0; i < N; i++) check(!paid.step(), "fixture completed early");
                check(pool.retain(paid), "second queue entry");
            }
            var expected = paid;
            long start = b.searchTicks();
            boolean[] observed = new boolean[2];
            CountFrontierChecks.finish(b, 1, () -> {
                branch.run(List.of(), List.of(), List.of(), null, () -> false);
                if (branch.scheduling != null) {
                    observed[0] = true;
                    if (expected != null) check(branch.scheduling == expected, "leased wrong schedule");
                }
                if (branch.replay != null) observed[1] = true;
                return branch.state != IntegerCountBranch.State.OPEN;
            });
            check(observed[0] != hit && observed[1], "did not reuse and physically replay the candidate");
            check(!branch.proofContradiction && b.searchTicks() > start, "reuse bypassed verification");
            if (mode == Mode.EARLY) {
                check(branch.plan == null && branch.limit != null &&
                        branch.limit.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "validation cutoff lost");
            } else {
                check(branch.state == IntegerCountBranch.State.FOUND, "missing verified word");
                PlanVerifier.verify(branch.plan);
                PlanVerifier.verifyRuntimeInventory(branch.plan);
            }
            return new Cost(b.searchWork(), b.searchTicks() - start);
        } finally { check(b.reservedBytes() == 0, "branch leak"); }
    }

    private static void collisions() {
        var b = budget(1_000_000, false);
        var rules = rules(false);
        var stock = Map.of(0, 1L << 36);
        try (var model = RecipeCountModel.forShell(rules, Map.of(N, BigInteger.ONE), stock, Set.of(), b);
             var pool = new CountScheduleContinuations<>(model, b)) {
            var a = counts();
            var c = counts();
            // Equal bit length and low word. Only the first full value differs.
            a[0] = BigInteger.valueOf((1L << 34) + 31);
            c[0] = a[0].add(BigInteger.ONE.shiftLeft(32));
            var first = word(rules, stock, a);
            var second = word(rules, stock, c);
            pool.remember(a, first);
            pool.remember(c, second);
            long fill = b.availableBytes();
            b.reserve(fill);
            try {
                b.charge(b.remainingWork());
                b.compilationCharge(b.remainingCompilationWork());
                long writes = b.cachePreparationWork();
                var reader = pool.lookup(c);
                CountFrontierChecks.finish(b, 1, reader::step);
                check(reader.word() == second, "collision hid the exact word");
                reader = pool.lookup(a);
                for (int i = 0; i < N / 3; i++) {
                    long before = b.serviceTicks();
                    check(!CountFrontierChecks.visit(b, 1, reader::step) && reader.word() == null, "partial hit");
                    check(b.serviceTicks() - before <= PlanningBudget.WORK_SCALE, "unbounded key scan");
                }
                // Evict the active match between visits. Continuing its
                // offset on the next colliding entry would skip column 0.
                pool.trim(1, PlanningBudget.Pressure.RETIRE);
                CountFrontierChecks.finish(b, 1, reader::step);
                check(reader.miss() && pool.witness(c) == second, "position survived an eviction");
                check(!b.workRejected() && b.cachePreparationWork() == writes, "lookup charged a work quota");
            } finally { b.release(fill); }
        } finally { check(b.reservedBytes() == 0, "collision leak"); }
    }

    private static void leases(ExecutorService worker, boolean cancel) throws Exception {
        var b = budget(1_000_000, true);
        try (var model = RecipeCountModel.forShell(rules(true), Map.of(N, BigInteger.ONE), Map.of(0, 1L), Set.of(), b);
             var pool = new CountScheduleContinuations<>(model, b)) {
            var schedule = pool.acquire(counts());
            check(pool.retain(schedule) && pool.retain(schedule), "cannot park a live search");
            var first = pool.lookup(counts());
            check(!CountFrontierChecks.visit(b, 1, first::step), "lease comparison did not pause");
            if (cancel) {
                b.cancel();
                try { first.step(); throw new AssertionError("lookup ignored cancellation"); }
                catch (CancellationException expected) { check(pool.hasPending(), "cancel consumed a lease"); }
            } else {
                var next = pool.lookup(counts());
                worker.submit(() -> CountFrontierChecks.finish(b, 1, next::step)).get(10, TimeUnit.SECONDS);
                check(!pool.hasPending() && next.takeSchedule() == schedule, "lost exclusive lease");
                try { next.takeSchedule(); throw new AssertionError("second transfer"); }
                catch (IllegalStateException expected) { /* consumed */ }
                check(pool.retain(schedule), "cannot requeue");
                CountFrontierChecks.finish(b, 1, first::step);
                check(first.miss() && pool.hasPending(), "late match stole a new lease");
            }
        } finally { check(b.reservedBytes() == 0, "lease leak"); }
    }

    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
}
