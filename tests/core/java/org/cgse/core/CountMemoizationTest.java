// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.math.BigInteger.*;

/** A cached physical word is a proposal. Its recipient still owes a complete replay. */
public final class CountMemoizationTest {
    private static final GraphRecipe<String> MAKE = recipe("make");
    private static final PlanStep SINGLE = new PlanStep.Batch("make", 1);
    private static final String PROGRAM = "count_program_reuse", WITNESS = "count_schedule_reuse";

    private static GraphRecipe<String> recipe(String id) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L));
    }

    private static PlanningBudget budget(long search, long cache, Set<String> off) {
        var b = new PlanningBudget(0, search, 1_000_000, cache, 64L << 20, () -> false, System::nanoTime);
        b.disableAlgorithms(off);
        b.start();
        b.threadWork();
        return b;
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static PlanStep doubled(int levels) {
        PlanStep p = new PlanStep.Batch("make", 1);
        for (int i = 0; i < levels; i++) p = new PlanStep.Sequence(List.of(p, p));
        return p;
    }

    private static SummaryComputation.Fold<String> verified(PlanStep word, long n) {
        var plan = new GraphPlan<>("T", n, false, word, Map.of("make", MAKE), Map.of("R", n),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        return new SummaryComputation.Fold<>(SequenceSummary.recipe(MAKE).repeat(n), valueOf(n));
    }

    private static void shared(boolean summaryFirst) {
        var b = budget(100_000, 128, Set.of());
        var word = doubled(14);
        long n = 1L << 14;
        var fold = verified(word, n);
        var counts = new BigInteger[]{valueOf(n)};
        try (var m = RecipeCountModel.forShell(List.of(MAKE), Map.of("T", valueOf(n)), Map.of("R", n), Set.of(), b);
             var pool = new CountScheduleContinuations<>(m, b)) {
            long held = b.reservedBytes(), start = b.threadSearchTicks();
            if (summaryFirst) pool.programs.put(word, fold);
            pool.remember(counts, word);
            if (!summaryFirst) pool.programs.put(word, fold);
            long both = b.reservedBytes();
            check(start == b.threadSearchTicks() && both - held < 16_384, "expanded storage or search charge");
            check(pool.witness(counts) == word && pool.programs.get(word) == fold, "shared word dropped");
            check(b.threadSearchTicks() == start && b.cacheAccessWork() > 0, "identity lookup accounting");
            check(pool.programs.get(doubled(14)) == fold, "equal word missed");
            check(pool.programs.get(new PlanStep.Batch("make", n)) == null, "lost batch boundaries");
            var changed = new PlanStep.Sequence(List.of(doubled(13), new PlanStep.Batch("make", n / 2)));
            check(pool.programs.get(changed) == null, "incorrect second occurrence");
            pool.remember(counts.clone(), word);
            pool.programs.put(doubled(14), fold);
            check(b.reservedBytes() == both && b.threadSearchTicks() == start, "duplicate retention or search charge");
            if (summaryFirst) {
                pool.trim(b.availableBytes() + 1, PlanningBudget.Pressure.CACHE);
                check(pool.programs.get(word) == null && pool.witness(counts) == word, "retired both owners");
            } else {
                pool.trim(b.availableBytes() + 1, PlanningBudget.Pressure.RETIRE);
                check(pool.programs.get(word) == fold && pool.witness(counts) == null, "retired both owners");
            }
            check(b.reservedBytes() > held && b.reservedBytes() < both, "wrong shared reservation");
        } finally { check(b.reservedBytes() == 0, "shared word leak"); }
    }

    private static void index() {
        var b = budget(100_000, 8192, Set.of());
        try (var cache = new CountProgramSummaries<String>(b)) {
            var words = new PlanStep[17];
            for (int i = 0; i < words.length; i++) {
                words[i] = new PlanStep.Batch("make", i + 1);
                cache.put(words[i], verified(words[i], i + 1));
            }
            check(cache.get(words[0]) == null, "index lost its FIFO bound");
            long before = b.serviceTicks();
            check(cache.get(words[16]) != null && b.serviceTicks() - before == PlanningBudget.Operation.SCAN.ticks,
                    "identity hit scanned the index");
            var wide = new PlanStep.Sequence(Collections.nCopies(2048, SINGLE));
            cache.put(wide, verified(wide, 2048));
            check(cache.get(wide) == null && cache.get(words[1]) != null, "oversized entry evicted a paid fold");
        }
        check(b.reservedBytes() == 0, "FIFO leak");

        // There is room for two storage walks, not a second equality
        // check of the common prefix between the miss and its paid fold.
        b = budget(100_000, 300, Set.of());
        try (var cache = new CountProgramSummaries<String>(b)) {
            var steps = new ArrayList<>(Collections.nCopies(512, SINGLE));
            var a = new PlanStep.Sequence(steps);
            steps.set(511, new PlanStep.Batch("make", 2));
            var other = new PlanStep.Sequence(steps);
            cache.put(a, verified(a, 512));
            check(cache.get(a) != null && cache.get(other) == null, "different last batch");
            cache.put(other, verified(other, 513));
            check(cache.get(other) != null, "duplicate comparison exhausted the writer");
        }
        check(b.reservedBytes() == 0, "miss leak");
    }

    private static void sparse() {
        var b = budget(100_000, 2048, Set.of());
        var rules = new ArrayList<GraphRecipe<String>>();
        while (rules.size() < 4095) rules.add(recipe("other" + rules.size()));
        rules.add(MAKE);
        var counts = new BigInteger[rules.size()];
        Arrays.fill(counts, ZERO);
        int last = counts.length - 1;
        long n = (1L << 34) + 31;
        counts[last] = valueOf(n);
        var word = new PlanStep.Batch("make", n);
        verified(word, n);
        try (var m = RecipeCountModel.forShell(rules, Map.of("T", valueOf(n)), Map.of("R", n), Set.of(), b);
             var pool = new CountScheduleContinuations<>(m, b)) {
            long fill = b.availableBytes() - 4096;
            b.reserve(fill);
            try {
                pool.remember(counts, word);
                var queue = new AnytimeQueue(b);
                queue.add("read", PlanningBudget.WORK_SCALE, 0);
                queue.add("peer", PlanningBudget.WORK_SCALE, 0);
                long before = b.threadSearchTicks(), preparation = b.cachePreparationWork();
                try (var turn = queue.select().begin()) {
                    check(pool.witness(counts) == null && turn.yielded(), "wide lookup exceeded its turn");
                }
                check(pool.witness(counts) == word, "sparse key declined");
                check(b.threadSearchTicks() == before && b.cacheAccessWork() > 0, "vector lookup charged search");
                counts[0] = ONE;
                check(pool.witness(counts) == null, "missed new active coordinate");
                counts[0] = ZERO;
                counts[last] = valueOf(n + (1L << 32)); // same bit length and low word
                check(pool.witness(counts) == null, "hash collision");
                counts[last] = valueOf(n);
                check(pool.witness(counts.clone()) == word, "caller mutated the key");
                b.charge(b.remainingWork());
                b.compilationCharge(b.remainingCompilationWork());
                check(pool.witness(counts) == word && !b.workRejected() && b.cachePreparationWork() == preparation,
                        "lookup spent a solver or retention allowance");
            } finally { b.release(fill); }
        } finally { check(b.reservedBytes() == 0, "key leak"); }
    }

    private static void leases() {
        var b = budget(100_000, 0, Set.of());
        try (var m = RecipeCountModel.forShell(List.of(MAKE), Map.of("T", ONE), Map.of("R", 1L), Set.of(), b);
             var pool = new CountScheduleContinuations<>(m, b);
             var cursor = pool.acquire(new BigInteger[]{ONE})) {
            check(pool.retain(cursor), "invalid lease");
            b.charge(b.remainingWork());
            b.compilationCharge(b.remainingCompilationWork());
            long before = b.serviceTicks();
            check(pool.acquire(new BigInteger[]{ONE}) == cursor && !pool.hasPending(), "exclusive lease lost");
            check(!b.workRejected() && b.cachePreparationWork() == 0 && b.cacheAccessWork() > 0 &&
                    b.cacheManagementWork() == b.cacheAccessWork() && b.serviceTicks() > before,
                    "lease charged the solver");
        } finally { check(b.reservedBytes() == 0, "lease leak"); }
    }

    private static void exactKeys() {
        var b = budget(100_000, 8192, Set.of());
        var push = new GraphRecipe<>("push", "push", List.of(new GraphRecipe.Slot<>("R", 1, 0, true)), Map.of("T", 1L));
        var stock = Map.of("R", 1L);
        var word = new PlanStep.Batch("push", 1);
        PlanVerifier.verify(new GraphPlan<>("T", 1, false, word, Map.of("push", push), stock,
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
        try (var m = RecipeCountModel.forShell(List.of(MAKE, push), Map.of("T", ONE), stock, Set.of(), b);
             var pool = new CountScheduleContinuations<>(m, b)) {
            var counts = new BigInteger[]{ZERO, ONE};
            pool.remember(counts, word);
            check(pool.witness(counts) == null, "active per-push binding cached");
            counts[0] = new BigInteger("1") {
                @Override public int hashCode() { throw new AssertionError("third-party hash invoked"); }
            };
            counts[1] = ZERO;
            pool.remember(counts, SINGLE);
            check(pool.witness(counts) == null, "mutable subclass retained");
            pool.remember(new BigInteger[]{ONE, ZERO}, SINGLE);
            check(pool.witness(counts) == null && pool.witness(new BigInteger[]{ONE, ZERO}) == SINGLE,
                    "foreign value matched or dormant binding blocked reuse");
        } finally { check(b.reservedBytes() == 0, "key validation leak"); }
    }

    private static void switches(Set<String> off) {
        var b = budget(100_000, 8192, off);
        var counts = new BigInteger[]{ONE};
        try (var m = RecipeCountModel.forShell(List.of(MAKE), Map.of("T", ONE), Map.of("R", 1L), Set.of(), b);
             var pool = new CountScheduleContinuations<>(m, b)) {
            pool.remember(counts, SINGLE);
            pool.programs.put(SINGLE, verified(SINGLE, 1));
            check((pool.witness(counts) == SINGLE) != off.contains(WITNESS), "witness ablation");
            check((pool.programs.get(SINGLE) != null) != off.contains(PROGRAM), "summary ablation");
            try (var cursor = pool.acquire(counts)) {
                check(pool.retain(cursor) && pool.takePending() == cursor, "ablation lost a paid continuation");
            }
        } finally { check(b.reservedBytes() == 0, "ablation leak"); }
    }

    private static void failedReads() {
        var fault = new AtomicReference<RuntimeException>();
        var b = new PlanningBudget(1, 100_000, 64L << 20, () -> false, () -> {
            var next = fault.getAndSet(null);
            if (next != null) throw next;
            return 1L;
        });
        var v = new BigInteger[]{ONE};
        try (var m = RecipeCountModel.forShell(List.of(MAKE), Map.of("T", ONE), Map.of("R", 1L), Set.of(), b);
             var pool = new CountScheduleContinuations<>(m, b)) {
            pool.remember(v, SINGLE);
            var fold = verified(SINGLE, 1);
            pool.programs.put(SINGLE, fold);
            fault.set(new IllegalStateException());
            check(pool.witness(v) == null && pool.witness(v) == SINGLE, "witness read fault damaged entry");
            fault.set(new IllegalStateException());
            check(pool.programs.get(SINGLE) == null && pool.programs.get(SINGLE) == fold, "summary read fault");
            try (var saved = pool.acquire(v)) {
                check(pool.retain(saved), "cannot park test schedule");
                fault.set(new IllegalStateException());
                try (var cold = pool.acquire(v)) {
                    check(cold != saved && pool.acquire(v) == saved, "lease lost on failed comparison");
                }
            }
            fault.set(new CancellationException());
            try {
                pool.witness(v);
                throw new AssertionError("read suppressed cancellation");
            } catch (CancellationException expected) {}
        } finally { check(b.reservedBytes() == 0, "read fault leaked storage"); }
    }

    private static void interruption() {
        var left = new AtomicInteger(Integer.MAX_VALUE);
        var b = new PlanningBudget(0, 100_000, () -> left.getAndDecrement() == 0);
        var word = doubled(6);
        var fold = verified(word, 64);
        try (var m = RecipeCountModel.forShell(List.of(MAKE), Map.of("T", valueOf(64)), Map.of("R", 64L), Set.of(), b)) {
            long held = b.reservedBytes();
            for (boolean summary : List.of(false, true)) for (int i = 0; i < 40; i++) {
                try (var pool = new CountScheduleContinuations<>(m, b)) {
                    left.set(i);
                    if (summary) pool.programs.put(word, fold);
                    else pool.remember(new BigInteger[]{valueOf(64)}, word);
                    check(left.get() >= 0, "swallowed interruption");
                } catch (CancellationException expected) {}
                check(b.reservedBytes() == held, "interrupted reservation leak");
            }
        }
        check(b.reservedBytes() == 0, "interrupted model leak");
    }

    private static long replay(boolean funded, long limit, boolean expect) {
        var b = budget(limit, 8192, Set.of());
        var stock = Map.of("R", 1L);
        try (var m = RecipeCountModel.create(new GraphCompiler<>(List.of(MAKE)), "T", 1, stock,
                Map.of(), Set.of(), Set.of(), true, b);
             var execution = CountExecution.deferred(m, b);
             var pool = new CountScheduleContinuations<>(m, b)) {
            try (var first = new IntegerCountBranch<>(m, execution, "T", 1, stock, Map.of(), Set.of(),
                    false, true, b, 1L, List.of(), pool)) {
                first.scheduledCandidate(new CountSchedule<>(m, new BigInteger[]{ONE}, b).retainWitnessForAssembly());
                BranchTurns.drive(first);
                PlanVerifier.verify(first.plan);
                PlanVerifier.verifyRuntimeInventory(first.plan);
            }
            try (var next = new IntegerCountBranch<>(m, execution, "T", 1, funded ? stock : Map.of(), Map.of(),
                    Set.of(), false, true, b, 1L, List.of(), pool)) {
                BranchTurns.drive(next);
                check(!next.proofContradiction && (next.state == IntegerCountBranch.State.FOUND) == expect,
                        "reuse supplied a proof or bypassed physical checks");
                check(b.diagnostics().contains("positive_program") && b.diagnostics().contains("exact_order"),
                        "did not exercise both caches");
                if (expect) {
                    PlanVerifier.verify(next.plan);
                    PlanVerifier.verifyRuntimeInventory(next.plan);
                }
                return b.searchWork();
            }
        } finally { check(b.reservedBytes() == 0, "branch leak"); }
    }

    public static void main(String[] args) {
        long cut = replay(true, 10_000, true);
        replay(true, cut - 1, false);
        replay(false, 10_000, false);
        System.out.println("Cross-branch validation cut " + cut);
        shared(false);
        shared(true);
        index();
        sparse();
        leases();
        exactKeys();
        switches(Set.of(PROGRAM));
        switches(Set.of(WITNESS));
        switches(Set.of(PROGRAM, WITNESS));
        failedReads();
        interruption();
    }
}
