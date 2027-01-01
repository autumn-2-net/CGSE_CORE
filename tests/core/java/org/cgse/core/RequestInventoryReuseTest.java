// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

import static org.cgse.core.CapturedRecipe.*;

/** A stale handle must leave enough allowance for the ordinary alternate route. */
public final class RequestInventoryReuseTest {
    private static final long ROOM = 10_000_000;

    private record Source(GraphCompiler<String> fixed, CapturedCatalog<String> captured, Map<String, Long> stock) {
        RequestPlanningWork<String> order(Map<String, Long> current, PlanningBudget budget) {
            return order(current, budget, false);
        }

        RequestPlanningWork<String> order(Map<String, Long> current, PlanningBudget budget, boolean replan) {
            var checkpoint = replan ? new GraphJobRuntime.ReplanCheckpoint<>(1, "out", 1, Map.of(), Map.of()) : null;
            return new RequestPlanningWork<>(fixed, captured, "out", 1, current, Set.of(), checkpoint,
                    false, false, "DEFAULT", CatalystPolicy.MINIMAL, false, false, budget, () -> false, ignored -> {});
        }
    }

    private static Source source(boolean captured, int width, String... ids) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (String id : ids) {
            var slots = new ArrayList<GraphRecipe.Slot<String>>();
            var inputs = new ArrayList<Input<String>>();
            boolean wide = id.equals("wide");
            for (int i = 0; i < (wide ? width : 1); i++) {
                String key = wide ? "item" + i : "backup";
                if (wide) stock.put(key, 2L);
                slots.add(new GraphRecipe.Slot<>(key, 2));
                inputs.add(new Input<>(2, List.of(new Candidate<>(new Amount<>(key, 1), null, false))));
            }
            recipes.add(new GraphRecipe<>(id, id, slots, Map.of("out", 1L)));
            entries.add(new CapturedCatalog.Entry<>(id, id,
                    new CapturedRecipe<>(inputs, List.of(new Amount<>("out", 1)), false, false)));
        }
        return new Source(captured ? null : new GraphCompiler<>(recipes),
                captured ? new CapturedCatalog<>(entries) : null, stock);
    }

    private static PlanningBudget budget(PlanningBudget reference) {
        var account = new PlanningBudget(0, reference == null ? ROOM : reference.searchWork(),
                reference == null ? ROOM : Math.max(1, reference.compilationWork()), 0, 128L << 20,
                () -> false, System::nanoTime);
        account.enableAlgorithmMetrics();
        return account;
    }

    private static GraphPlan<String> run(PlanningScheduler scheduler, RequestPlanningWork<String> request,
                                         PlanningBudget account) {
        var plan = scheduler.submitProgressive(request, account).join();
        check(plan.status().executable() && !account.workRejected() && account.reservedBytes() == 0, account.diagnostics());
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        return plan;
    }

    private static long replay(PlanningBudget budget) {
        var lane = budget.algorithmMetrics().algorithms().get(PlanReuseVerification.ID);
        return lane == null ? 0 : lane.searchTicks();
    }

    private static void checkAlternate(GraphPlan<String> plain, PlanningBudget cold, GraphPlan<String> current,
                                       PlanningBudget offered, boolean cheaper) {
        check(plain.initialExact().equals(Map.of("backup", BigInteger.TWO)) &&
                current.initialExact().equals(plain.initialExact()) && current.status().equals(plain.status()) &&
                offered.searchWork() == cold.searchWork() && offered.compilationWork() == cold.compilationWork() &&
                offered.diagnostics().contains("reason=" + (cheaper ? "replay_budget" : "stock")) &&
                replay(offered) == 0, offered.diagnostics());
    }

    private static void alternative(boolean captured, int grant, int width, boolean cheaper) {
        var source = cheaper ? source(captured, width, "alternate", "wide") :
                source(captured, width, "wide", "alternate");
        var initial = budget(null);
        var owner = source.order(source.stock, initial);
        var old = PlanRetention.solve(owner, initial);
        var handle = owner.reuseCandidate();
        check(old.status().executable() && handle != null && old.initialExact().size() == width, "original");
        // Use the last key of the actual receipt, independently of map order.
        var tail = List.copyOf(old.initialExact().keySet()).get(width - 1);
        var stock = new LinkedHashMap<>(source.stock);
        stock.put("backup", 2L);
        try (var scheduler = new PlanningScheduler(1, 4, grant, Long.MAX_VALUE)) {
            for (long quantity : cheaper ? List.of(3L) : List.of(0L, 1L)) {
                if (quantity == 0) stock.remove(tail);
                else stock.put(tail, quantity);
                var measure = budget(null);
                run(scheduler, source.order(stock, measure), measure);
                var cold = budget(measure);
                var plain = run(scheduler, source.order(stock, cold), cold);
                var offered = budget(measure);
                var next = source.order(stock, offered).reuseCandidate(handle);
                var current = run(scheduler, next, offered);
                checkAlternate(plain, cold, current, offered, cheaper);
            }
            // When funding and verification can succeed, the current order
            // must actually pay them, just as for an explicit public word.
            stock.put(tail, 3L);
            var paid = budget(null);
            var fresh = run(scheduler, source.order(stock, paid).reuseCandidate(handle), paid);
            var raw = budget(null);
            run(scheduler, source.order(stock, raw).reuseCandidate(old), raw);
            check(fresh.initialExact().equals(old.initialExact()) && replay(paid) > 0 &&
                    replay(paid) == replay(raw) && paid.compilationWork() == raw.compilationWork(), paid.diagnostics());
        }
    }

    private static void cancelPreflight(Source source, RequestPlanningWork.ReuseCandidate<String> handle, boolean replan) {
        var cancelled = budget(null);
        var pending = source.order(source.stock, cancelled, replan);
        long before = cancelled.serviceTicks();
        pending.reuseCandidate(handle);
        check(cancelled.serviceTicks() == before, "blocking setter");
        try {
            for (int i = 0; i < 32; i++) {
                long mark = cancelled.serviceTicks();
                check(!pending.resume(null).finished() && cancelled.serviceTicks() - mark <= PlanningBudget.WORK_SCALE,
                        "unsliced preflight");
            }
            check(cancelled.cacheAccessWork() > 0 && cancelled.searchWork() == 0 &&
                    cancelled.compilationWork() == 0, "paid before the key matched");
            cancelled.cancel();
            try { pending.resume(null); throw new AssertionError("lost cancellation"); }
            catch (CancellationException expected) {
                check(pending.latest().plan() == null && pending.latest().receipt() == null &&
                        pending.reuseCandidate() == null, "published after stop");
            }
        } finally { pending.close(); }
        check(cancelled.reservedBytes() == 0, "preflight leaked");
    }

    // A rebuilt catalog invalidates direct transfer. Replans never carry a
    // transfer receipt. Both still have to decline unaffordable replay.
    private static void rebuilt(boolean captured, boolean replan, boolean cheaper) {
        var ids = cheaper ? new String[]{"alternate", "wide"} : new String[]{"wide", "alternate"};
        var original = source(captured, 64, ids);
        var initial = budget(null);
        var owner = original.order(original.stock, initial, replan);
        var old = PlanRetention.solve(owner, initial);
        var handle = owner.reuseCandidate();
        check(old.status().executable() && handle != null && old.initialExact().size() == 64, "original");
        var stock = new LinkedHashMap<>(original.stock);
        var keys = List.copyOf(old.initialExact().keySet());
        stock.put(keys.get(keys.size() - 1), cheaper ? 3L : 1L);
        stock.put("backup", 2L);
        for (int grant : List.of(1, 32)) {
            try (var scheduler = new PlanningScheduler(1, 4, grant, Long.MAX_VALUE)) {
                var cold = budget(null);
                var plain = run(scheduler, source(captured, 64, ids).order(stock, cold, replan), cold);
                var offered = budget(cold);
                var order = source(captured, 64, ids).order(stock, offered, replan).reuseCandidate(handle);
                var current = run(scheduler, order, offered);
                checkAlternate(plain, cold, current, offered, cheaper);
            }
        }
        cancelPreflight(source(captured, 64, ids), handle, replan);
        var paid = budget(null);
        var clone = source(captured, 64, ids).order(original.stock, paid, replan).reuseCandidate(handle);
        var replayed = PlanRetention.solve(clone, paid);
        check(replayed.status().executable() && replayed.steps() == old.steps() && replay(paid) > 0 &&
                paid.reservedBytes() == 0 && !paid.diagnostics().contains("identical_request"), paid.diagnostics());
        PlanVerifier.verifyRuntimeInventory(replayed);
        java.lang.ref.Reference.reachabilityFence(original);
    }

    private static void retry(boolean captured) {
        var source = source(captured, 1025, "wide");
        var shortStock = new LinkedHashMap<>(source.stock);
        shortStock.remove("item1024");
        var initial = budget(null);
        var owner = source.order(shortStock, initial);
        var preview = PlanRetention.solve(owner, initial);
        var retry = owner.retryCandidate();
        check(retry != null && owner.retryCandidate(source.stock) == null && owner.reuseCandidate() == null &&
                preview.missingExact().equals(Map.of("item1024", BigInteger.TWO)), "preview");
        cancelPreflight(source, retry, false);

        for (int grant : List.of(1, 32)) {
            try (var scheduler = new PlanningScheduler(1, 4, grant, Long.MAX_VALUE)) {
                var cold = budget(null);
                run(scheduler, source.order(source.stock, cold), cold);
                var offered = budget(cold);
                var order = source.order(source.stock, offered).reuseCandidate(retry);
                var refreshed = run(scheduler, order, offered);
                check(refreshed.initialExact().equals(preview.initialExact()) && order.reuseCandidate() != null &&
                        replay(offered) > 0 && offered.diagnostics().contains("accepted;") &&
                        offered.searchWork() >= refreshed.initialExact().size() &&
                        (captured ? offered.compilationWork() > 0 : offered.compilationWork() == 0),
                        offered.diagnostics());
            }
        }
        var stale = budget(null);
        var unfunded = PlanRetention.solve(source.order(shortStock, stale).reuseCandidate(retry), stale);
        check(!unfunded.status().executable() && unfunded.missingExact().equals(preview.missingExact()) &&
                stale.diagnostics().contains("reason=stock") && replay(stale) == 0 && stale.reservedBytes() == 0 &&
                !preview.status().executable() && owner.reuseCandidate() == null, "stale retry or changed owner");
    }

    public static void main(String[] args) {
        for (boolean captured : List.of(false, true)) {
            for (int grant : List.of(1, 32)) {
                alternative(captured, grant, 24, false);
                alternative(captured, grant, 32, true);
                alternative(captured, grant, 64, true);
                alternative(captured, grant, 256, true);
            }
            for (boolean replan : List.of(false, true)) {
                rebuilt(captured, replan, false);
                rebuilt(captured, replan, true);
            }
            retry(captured);
        }
        System.out.println("RequestInventoryReuseTest: PASS");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
