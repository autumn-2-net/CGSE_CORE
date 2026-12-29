// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;

/** A finite first payment can unlock two feedback paths. A proposed credit is never a proof. */
public final class RefillOpeningTest {
    private static final BigInteger WIDE = BigInteger.ONE.shiftLeft(85);
    private static final Map<String, Long> STOCK =
            PlanningInventory.exactSnapshot(Map.of("ore", WIDE, "C", BigInteger.ONE));
    private static final GraphRecipe<String> PUSH = new GraphRecipe<>("push", "b-push", List.of(
            new GraphRecipe.Slot<>("A", 6, 0, false, false),
            new GraphRecipe.Slot<>("ore", 1, 1, false, false),
            new GraphRecipe.Slot<>("B", 15, 2, false, false)), Map.of("T", 15L));

    private static GraphRecipe<String> convert(String from, String to, long yield) {
        return new GraphRecipe<>(to, "b-" + to,
                List.of(new GraphRecipe.Slot<>(from, 1, 0, false, false)), Map.of(to, yield));
    }

    private static GraphCompiler<String> graph(boolean shared) {
        // A spare unrelated branch has several sources but cannot influence the choice for this order.
        return new GraphCompiler<>(List.of(convert("T", "C", 1), convert("T", "D", 1),
                convert("C", "A", 2), PUSH, convert(shared ? "C" : "D", "B", 3),
                convert("X", "Y", 1), new GraphRecipe<>("alsoY", "alsoY",
                    List.of(new GraphRecipe.Slot<>("Z", 1, 0, false, false)), Map.of("Y", 2L))));
    }

    private static GraphPlan<String> original() {
        var direct = new PlanStep.Batch(PUSH.id(), 4);
        var table = Map.of(PUSH.id(), PUSH);
        var initial = PlanVerifier.initialExact(direct, table, "T", 60, Map.of());
        return new GraphPlan<>("T", 60, true, direct, table, initial, Map.of(),
                Map.of("A", 24, "B", 60), GraphPlan.Result.MISSING_INPUT, 0, 0);
    }

    private static void verify(GraphPlan<String> plan) {
        for (var e : plan.missingExact().entrySet()) require(plan.initialExact().containsKey(e.getKey()));
        require(!plan.feasible() && !plan.missingExact().isEmpty() &&
                (plan.result() == GraphPlan.Result.MISSING_INPUT || plan.result() == GraphPlan.Result.MISSING_SEED));
        require(plan.initialExact().entrySet().stream().allMatch(e ->
                plan.missingExact().getOrDefault(e.getKey(), BigInteger.ZERO).equals(
                e.getValue().subtract(PlanningInventory.exactAmount(STOCK, e.getKey())).max(BigInteger.ZERO))));
        var paid = plan.fundedForVerification();
        PlanVerifier.verify(paid);
        PlanVerifier.verifyRuntimeInventory(paid);
    }

    static void additions() {
        var copy = new PlanningInventory.TopUp<>(STOCK);
        try { copy.finish(); throw new AssertionError(); }
        catch (IllegalStateException expected) { }
        while (copy.copyNext()) { }
        copy.add("ore", 1);
        copy.add("ore", WIDE);
        copy.add("extra", WIDE);
        copy.add("C", 13);
        copy.add("B", 15);
        var paid = copy.finish();
        require(PlanningInventory.exactAmount(paid, "ore").equals(WIDE.add(WIDE).add(BigInteger.ONE)));
        require(PlanningInventory.exactAmount(paid, "extra").equals(WIDE));
        require(PlanningInventory.exactAmount(STOCK, "ore").equals(WIDE) && !STOCK.containsKey("extra"));
        require(paid.get("C") == 14 && paid.get("B") == 15 && STOCK.get("C") == 1 && !STOCK.containsKey("B"));
        try { copy.add("X", 1); throw new AssertionError(); }
        catch (IllegalStateException expected) { }
        try { paid.remove("C"); throw new AssertionError(); }
        catch (UnsupportedOperationException expected) { }
    }

    private static void require(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static long replay(boolean shared, int stop, long limit, boolean migrate) throws Exception {
        var world = new PlanningMemory(1 << 22);
        var budget = new PlanningBudget(0, 1 << 18, limit, () -> false, System::nanoTime).memory(world);
        var reference = original();
        var compiler = graph(shared);
        var other = migrate ? Executors.newSingleThreadExecutor() : null;
        try (var order = new RefillProducerOrder<>(compiler, reference.missingExact().keySet(), Set.of(), Set.of(), budget)) {
            while (!order.step()) { }
            try (var search = new RefillPlanningSearch<>(compiler, reference, order, STOCK, Set.of(),
                    Set.of(), true, false, budget).retainTrades(true)) {
                int step = 0;
                while (true) {
                    if (step == stop) {
                        budget.cancel();
                        try { search.step(); throw new AssertionError(); }
                        catch (CancellationException expected) { }
                        verify(search.publication());
                        return -1;
                    }
                    var done = other != null && (step & 1) != 0 ? other.submit(search::step).get() : search.step();
                    step++;
                    if (done) break;
                }
                var result = search.publication();
                require(result.result() == GraphPlan.Result.MISSING_INPUT);
                if (limit == 1 << 12) require(result.missingExact().equals(reference.missingExact()));
                verify(result);
                for (var option : result.alternatives()) verify(option);
                if (!shared && limit > 1 << 18) {
                    require(result.missingExact().equals(Map.of("A", BigInteger.valueOf(4), "B", BigInteger.valueOf(15))));
                    require(result.refillOptimality() == null && result.netProductionVerified());
                }
                System.out.printf("shared=%s limit=%d migrate=%s n=%d work=%d bill=%s peak=%d%n",
                        shared, limit, migrate, step, budget.nodes(), result.missingExact(), budget.peakBytes());
                return budget.nodes();
            }
        } finally {
            if (other != null) other.shutdownNow();
            try {
                require(world.used() == 0 && budget.reservedBytes() == 0);
                require(STOCK.size() == 2 && PlanningInventory.exactAmount(STOCK, "ore").equals(WIDE));
            } finally {
                budget.closeMemory();
            }
        }
    }

    private static void noDoubleCredit() {
        var reference = original();
        var budget = new PlanningBudget(0, 1 << 18, () -> false);
        try (var attempt = new RefillOpening<>(graph(true), reference, PUSH, STOCK,
                Set.of(), Map.of(), Set.of(), true, budget, false)) {
            // Both producers can individually spend the single C. Their combined payment is impossible.
            while (!attempt.step()) { }
            require(attempt.result() == null);
            verify(reference);
        }
        require(budget.reservedBytes() == 0);
    }

    private static void quotedBatch(boolean shared, boolean excluded) {
        var step = new PlanStep.Batch(PUSH.id(), 1);
        var table = Map.of(PUSH.id(), PUSH);
        var initial = PlanVerifier.initialExact(step, table, "T", 11, Map.of());
        var original = new GraphPlan<>("T", 11, false, step, table, initial, Map.of(),
                Map.of("A", 6, "B", 15), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var budget = new PlanningBudget(0, 1 << 16, () -> false);
        var skip = excluded ? Set.of("A") : Set.<String>of();
        try (var attempt = new RefillOpening<>(graph(shared), original, PUSH, STOCK,
                Set.of(), Map.of(), skip, true, budget, true)) {
            // End the search turn after the quote. Only its exact assembly
            // may finish. No new stock search may start in this interval.
            boolean done = attempt.step();
            while (!done) done = attempt.step(false);
            if (shared || excluded) require(attempt.result() == null);
            else {
                require(attempt.result() != null);
                verify(attempt.result());
                require(attempt.result().missingExact().equals(
                        Map.of("A", BigInteger.valueOf(4), "B", BigInteger.valueOf(15))));
                require(attempt.result().patternTimes().equals(Map.of("A", 1L, PUSH.id(), 1L)));
            }
        }
        verify(original);
        require(budget.reservedBytes() == 0);
    }

    public static void main(String[] args) throws Exception {
        quotedBatch(false, false);
        quotedBatch(true, false);
        quotedBatch(false, true);
        additions();
        noDoubleCredit();
        long work = replay(false, -1, 1 << 22, false);
        require(work == replay(false, -1, 1 << 22, true));
        replay(true, -1, 1 << 22, false);
        replay(false, -1, 1 << 12, false);
        require(replay(false, 2, 1 << 22, false) == -1);
        require(replay(false, 10, 1 << 22, false) == -1);
    }
}
