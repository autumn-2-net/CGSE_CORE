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
            return new RequestPlanningWork<>(fixed, captured, "out", 1, current, Set.of(), null,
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
        check(plan.feasible() && !account.workRejected() && account.reservedBytes() == 0, account.diagnostics());
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        return plan;
    }

    private static long replay(PlanningBudget budget) {
        var lane = budget.algorithmMetrics().algorithms().get(PlanReuseVerification.ID);
        return lane == null ? 0 : lane.searchTicks();
    }

    private static void alternative(boolean captured, int grant, int width, boolean cheaper) {
        var source = cheaper ? source(captured, width, "alternate", "wide") :
                source(captured, width, "wide", "alternate");
        var initial = budget(null);
        var owner = source.order(source.stock, initial);
        var old = PlanRetention.solve(owner, initial);
        var handle = owner.reuseCandidate();
        check(old.feasible() && handle != null && old.initialExact().size() == width, "original");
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
                check(plain.initialExact().equals(Map.of("backup", BigInteger.TWO)) &&
                        current.initialExact().equals(plain.initialExact()) && current.result() == plain.result() &&
                        offered.searchWork() == cold.searchWork() && offered.compilationWork() == cold.compilationWork() &&
                        offered.diagnostics().contains("reason=" + (cheaper ? "replay_budget" : "stock")) &&
                        replay(offered) == 0, offered.diagnostics());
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
        var cancelled = budget(null);
        var pending = source.order(source.stock, cancelled);
        long before = cancelled.serviceTicks();
        pending.reuseCandidate(retry);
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
            catch (CancellationException expected) { check(pending.latest().plan() == null, "published after stop"); }
        } finally { pending.close(); }
        check(cancelled.reservedBytes() == 0, "preflight leaked");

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
        check(!unfunded.feasible() && unfunded.missingExact().equals(preview.missingExact()) &&
                stale.diagnostics().contains("reason=stock") && replay(stale) == 0 && stale.reservedBytes() == 0 &&
                !preview.feasible() && owner.reuseCandidate() == null, "stale retry or changed owner");
    }

    public static void main(String[] args) {
        for (boolean captured : List.of(false, true)) {
            for (int grant : List.of(1, 32)) {
                alternative(captured, grant, 24, false);
                alternative(captured, grant, 32, true);
                alternative(captured, grant, 64, true);
                alternative(captured, grant, 256, true);
            }
            retry(captured);
        }
        System.out.println("RequestInventoryReuseTest: PASS");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
