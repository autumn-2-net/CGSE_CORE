// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** A direct reservation and a second order using the first order's actual account.
 * All operations are through public entry points. One FIFO worker per scheduler. */
public final class ActualBudgetAliasTest {
    static final int MEMORY = 32 << 20;
    static PlanningBudget budget(PlanningMemory pool) {
        return new PlanningBudget(0, 1_000_000, MEMORY, () -> false, System::nanoTime).memory(pool);
    }
    static PlanningScheduler.Work<Integer> ordinary() {
        return new PlanningScheduler.Work<>() {
            public boolean advance(PlanningScheduler.Slice s) { s.nextUncharged(); return true; }
            public Integer result() { return 7; }
        };
    }
    static PlanningScheduler.Work<?> guest(String kind, PlanningBudget actual) {
        var rule = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("T", 1L));
        var list = List.of(rule);
        var stock = Map.of("raw", 1L);
        return switch (kind) {
            case "ordinary" -> ordinary();
            case "compile" -> new GraphCompiler<>(list).begin("T", Map.of(), Set.of(), actual);
            case "capture" -> new CapturedCatalog<String>(List.of()).begin("T", 1, stock, false, true, actual);
            case "catalyst" -> new CatalystPlanningWork<>(CatalystPolicy.MINIMAL, actual,
                    p -> new GraphPlanningWork<>(new GraphCompiler<>(list), "T", 1, stock, false, true, actual));
            case "prepared" -> new PreparedCatalog<>(list, Map.of()).build(actual);
            case "graph" -> new GraphPlanningWork<>(new GraphCompiler<>(list), "T", 1, stock, false, true, actual);
            case "request" -> new RequestPlanningWork<>(new GraphCompiler<>(list), "T", 1, stock, Set.of(), null,
                    false, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, false, false, actual,
                    () -> false, ignored -> {});
            default -> throw new IllegalArgumentException(kind);
        };
    }
    static boolean refusal(Throwable e) {
        return e instanceof IllegalStateException || e instanceof IllegalArgumentException;
    }

    // A queued proof already owns its actual account, even before it can
    // enter its first worker scope or report activeBudget() to that worker.
    static void proof(boolean separate) throws Exception {
        var pool = new PlanningMemory(MEMORY);
        var real = budget(pool);
        var admission = budget(pool);
        var rule = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("T", 1L));
        var target = CapturedProof.fixedTarget(new GraphCompiler<>(List.of(rule)), "T", 1, Map.of(), Set.of(),
                Map.of(), false, true, GraphMode.FULL, true, 1_000_000, MEMORY);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        real.reserve(64);
        try (var proof = new CapturedProofWork(target, real, 1_000_000, MEMORY);
             var main = new PlanningScheduler(1, 2, 16, Long.MAX_VALUE);
             var other = new PlanningScheduler(1, 1, 16, Long.MAX_VALUE)) {
            var blocker = main.submit(new PlanningScheduler.Work<Integer>() {
                public boolean advance(PlanningScheduler.Slice slice) {
                    entered.countDown();
                    try {
                        if (!resume.await(8, TimeUnit.SECONDS)) throw new AssertionError("Blocked worker");
                    } catch (InterruptedException e) { throw new AssertionError(e); }
                    return true;
                }
                public Integer result() { return 1; }
            }, budget(pool));
            if (!entered.await(8, TimeUnit.SECONDS)) throw new AssertionError("Did not hold worker");
            var pending = main.submit(proof, admission);
            long held = pool.used(), work = real.nodes();
            try {
                try {
                    (separate ? other : main).submit(ordinary(), real).get(5, TimeUnit.SECONDS);
                    throw new AssertionError("Queued proof budget accepted twice");
                } catch (ExecutionException e) {
                    if (!refusal(PlanRetention.cause(e))) throw new AssertionError("Wrong refusal", e);
                }
                if (pending.isDone() || pool.used() != held || real.nodes() != work)
                    throw new AssertionError("Queued proof charged or retired");
            } finally { resume.countDown(); }
            blocker.get(8, TimeUnit.SECONDS);
            var answer = pending.get(8, TimeUnit.SECONDS);
            var replay = CapturedProof.verifyAgainst(answer, target, 1_000_000, MEMORY);
            if (real.nodes() <= work || real.reservedBytes() != 64 || pool.used() != 64 ||
                    !replay.anchored() || !replay.checked().contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE))
                throw new AssertionError("Unsettled proof or lost caller buffer " + replay);
        } finally {
            resume.countDown();
            real.release(64);
            real.closeMemory();
            admission.closeMemory();
        }
        if (pool.used() != 0) throw new AssertionError("Proof reservation leaked");
    }

    static void run(String mode) throws Exception {
        boolean separate = mode.endsWith("Other");
        if (mode.startsWith("proof")) {
            proof(separate);
            return;
        }
        boolean fresh = mode.startsWith("fresh");
        boolean reverse = mode.startsWith("reverse") || mode.startsWith("late");
        boolean late = mode.startsWith("late");
        String kind = reverse || mode.startsWith("direct") ? "ordinary" :
                mode.startsWith("compile") ? "compile" :
                mode.startsWith("capture") ? "capture" :
                mode.startsWith("catalyst") ? "catalyst" :
                mode.toLowerCase(Locale.ROOT).contains("prepared") ? "prepared" :
                mode.toLowerCase(Locale.ROOT).contains("graph") ? "graph" : "request";
        var pool = new PlanningMemory(MEMORY);
        var real = budget(pool);
        var admission = reverse ? budget(pool) : real;
        var actual = fresh ? budget(pool) : real;
        var outer = kind.equals("ordinary") ? actual : budget(pool);
        var ready = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        var owner = new PlanningScheduler.Work<Integer>() {
            int calls, closes;
            boolean held;
            public PlanningBudget activeBudget() { return late && calls == 0 ? admission : real; }
            public boolean advance(PlanningScheduler.Slice slice) {
                if (++calls == 1 && late) return false;
                if (slice.budget() != real) throw new AssertionError("wrong account");
                if (!held) {
                    real.reserve(32);
                    held = true;
                    ready.complete(null);
                    return false;
                }
                real.reserve(1);
                real.release(1);
                return true;
            }
            public CompletableFuture<?> waitingFor() { return held ? resume : null; }
            public Integer result() { return 11; }
            public void close() { closes++; if (held) real.release(32); }
        };
        try (var main = new PlanningScheduler(1, 2, 32, 10_000_000L);
             var other = new PlanningScheduler(1, 1, 32, 10_000_000L)) {
            CompletableFuture<Integer> first;
            try {
                first = main.submit(owner, admission);
                CompletableFuture.anyOf(ready, first).get(5, TimeUnit.SECONDS);
            } catch (ExecutionException | IllegalArgumentException | IllegalStateException ex) {
                // A scheduler may forbid unrelated active ledgers up front.
                if (!reverse || ready.isDone() || !refusal(PlanRetention.cause(ex)) || pool.used() != 0) throw ex;
                return;
            }
            // This FIFO marker starts only after work() has unpinned the parked account.
            main.submit(ordinary(), budget(pool)).get(5, TimeUnit.SECONDS);
            if (first.isDone() || pool.used() != 32 || real.nodes() != 0) throw new AssertionError("park");
            if (mode.equals("lateCancel")) {
                real.cancel();
                try {
                    first.get(5, TimeUnit.SECONDS);
                    throw new AssertionError("parked stage ignored cancellation");
                } catch (CancellationException expected) {}
                if (owner.closes != 1 || pool.used() != 0 || real.reservedBytes() != 0 || main.pendingRequests() != 0)
                    throw new AssertionError("parked stage still owns state");
                return;
            }
            Throwable denied = null;
            Object value = null;
            try {
                value = (separate ? other : main).submit(guest(kind, actual), outer).get(5, TimeUnit.SECONDS);
            } catch (ExecutionException | IllegalStateException | IllegalArgumentException ex) {
                denied = PlanRetention.cause(ex);
            }
            long charged = real.nodes(), held = pool.used(), local = real.reservedBytes();
            resume.complete(null);
            Throwable outcome = null;
            try {
                if (first.get(5, TimeUnit.SECONDS) != 11) throw new AssertionError("wrong result");
            } catch (ExecutionException | CancellationException ex) { outcome = PlanRetention.cause(ex); }
            System.out.println(mode + " refused=" + denied + " charged=" + charged + " held=" + held +
                    " local=" + local + " first=" + outcome + " closes=" + owner.closes + " end=" + pool.used());
            if (fresh && value instanceof GraphPlan<?> plan && !plan.status().executable()) throw new AssertionError(plan.status());
            if ((fresh ? denied != null || value == null : !refusal(denied)) || charged != 0 || held != 32 ||
                    local != 32 || outcome != null || owner.closes != 1 || real.reservedBytes() != 0 ||
                    pool.used() != 0 || main.pendingRequests() != 0 || other.pendingRequests() != 0)
                throw new AssertionError("cross-order accounting: " + mode, outcome);
            if (reverse) {
                // The stage was only borrowed. A new submission must be
                // able to use this same account after the first one drains.
                if (other.submit(ordinary(), real).get(5, TimeUnit.SECONDS) != 7)
                    throw new AssertionError("borrowed account was retired");
                real.cancel();
                if (admission.explicitlyCancelled()) throw new AssertionError("stale listener");
            }
        } finally {
            resume.complete(null);
            real.closeMemory(); admission.closeMemory(); actual.closeMemory(); outer.closeMemory();
        }
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = ("direct freshPrepared freshGraph freshRequest reverse reverseOther lateOther lateCancel " +
                "request requestOther graphOther preparedOther compileOther captureOther catalystOther proof proofOther").split(" ");
        for (var mode : args) run(mode);
    }
}
