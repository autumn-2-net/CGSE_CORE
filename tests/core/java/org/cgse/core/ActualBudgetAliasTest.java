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
            public boolean advance(PlanningScheduler.Slice s) { s.next(); return true; }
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
    static void run(String mode) throws Exception {
        boolean separate = mode.endsWith("Other");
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
            if (fresh && value instanceof GraphPlan<?> plan && !plan.feasible()) throw new AssertionError(plan.result());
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
                "request requestOther graphOther preparedOther compileOther captureOther catalystOther").split(" ");
        for (var mode : args) run(mode);
    }
}
