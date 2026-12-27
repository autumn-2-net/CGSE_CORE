// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exercise an actual child count engine through the stock portfolio's event boundary. */
public final class SupportRelayTest {
    private static final long START = 1234;
    private static final GraphRecipe<String> A = route("a", "A", "T");
    private static final GraphRecipe<String> B = route("b", "B", "T");
    private static final GraphRecipe<String> C = route("c", "C", "T");
    private static final Map<String, Long> STOCK = Map.of("A", 1L, "B", 1L, "C", 1L);

    private static GraphRecipe<String> route(String id, String from, String to) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1)), Map.of(to, 1L));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Object get(Object instance, String name) throws ReflectiveOperationException {
        var field = instance.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static void set(Object instance, String name, Object value) throws ReflectiveOperationException {
        var field = instance.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(instance, value);
    }

    private static void offer(GraphSupportNeighborhood<String> pool, GraphCompiler<String> origin,
                              GraphRecipe<String> recipe, long amount) {
        var recipes = Map.of(recipe.id(), recipe);
        var graph = new GraphCompiler.Compiled<>(recipes, Map.of("T", recipe), List.of());
        String input = recipe.inputs().keySet().iterator().next();
        var failed = new GraphPlan<>("T", amount, false, new PlanStep.Batch(recipe.id(), amount), recipes,
                Map.of(input, amount), Map.of(), Map.of(input, amount - 1), GraphPlan.Result.MISSING_INPUT, 0, 0);
        if (origin == null) pool.offer(graph, failed);
        else pool.offer(origin, graph, failed);
    }

    private static PlanningBudget budget(AtomicBoolean cancelled) {
        return new PlanningBudget(0, 10_000_000, 128L << 20, cancelled::get, System::nanoTime);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        var cancelled = new AtomicBoolean();
        var budget = budget(cancelled);
        var compiler = switch (mode) {
            case "reversed" -> new GraphCompiler<>(List.of(B, A));
            case "same-target", "growth", "excluded", "partial-positive" -> new GraphCompiler<>(List.of(A, B, C));
            case "hidden-input" -> new GraphCompiler<>(List.of(A, B, route("replenish", "C", "A")));
            case "hidden-seed" -> new GraphCompiler<>(List.of(A, B, route("seed", "C", "S")));
            case "unrelated" -> new GraphCompiler<>(List.of(A, B, route("elsewhere", "C", "S")));
            case "derived" -> new GraphCompiler<>(List.of(A, B), GraphMode.FULL,
                    new GraphCompiler<>(List.of(A, B, C)).verificationCatalog());
            case "acyclic" -> new GraphCompiler<>(List.of(A, B), GraphMode.ACYCLIC,
                    new GraphCompiler<>(List.of(A, B, C)).verificationCatalog());
            default -> new GraphCompiler<>(List.of(A, B));
        };
        var scope = switch (mode) {
            case "nested" -> PlanChannel.Scope.SUBSET;
            case "delivery" -> PlanChannel.Scope.DELIVERY_ONLY;
            default -> PlanChannel.Scope.EXACT;
        };
        boolean proof = Set.of("full", "reversed", "unrelated").contains(mode);
        boolean feasible = mode.endsWith("positive");
        long amount = feasible || mode.equals("hidden-seed") ? 2L : 3L;
        var seeds = mode.equals("hidden-seed") ? Map.of("S", 1L) : Map.<String, Long>of();
        var excluded = mode.equals("excluded") ? Set.of("c") : Set.<String>of();
        var channel = new PlanChannel<String>(amount);
        var stock = new LinkedHashMap<>(STOCK);
        try (var views = new GraphStockViewPortfolio<>(compiler, "T", amount, stock, Set.of(), seeds,
                excluded, false, true, CatalystPolicy.MINIMAL, budget, START)) {
            views.forward(channel, scope);
            views.forward(channel, scope);
            var pool = (GraphSupportNeighborhood<String>) get(views, "neighborhood");
            if (mode.equals("snapshot-positive")) stock.clear();
            offer(pool, compiler, A, amount);
            offer(pool, null, B, amount);
            // Freeze this turn's two proposals. Residual admission has its own tests.
            ((GraphResidualSources<?>) get(pool, "residual")).close();
            check(pool.beginTurn(500_000), mode + " declined support");
            set(views, "jointActive", true);
            boolean observed = false, grew = false;
            int steps = 0;
            do {
                boolean finished = views.step();
                var search = (IntegerCountSearch<String>) get(pool, "search");
                if (search == null) check(!(boolean) get(pool, "exactSearch"), mode + " stale scope after release");
                if (search != null && mode.equals("growth") && !grew) {
                    offer(pool, compiler, C, amount);
                    grew = true;
                }
                var latest = channel.latest();
                long work = budget.nodes(), bytes = budget.reservedBytes();
                if (search != null && search.confirmedPlan() != null)
                    check(latest.plan() != null, mode + " paid child not visible before completion");
                if (search != null && search.confirmedInfeasible())
                    check(latest.originalInfeasible() == proof, mode + " wrong mid-turn scope");
                check(views.confirmedInfeasible() == latest.originalInfeasible(), mode + " owner disagrees");
                check(channel.latest() == latest && work == budget.nodes() && bytes == budget.reservedBytes(),
                        mode + " observation changed the continuation");
                if (latest.revision() != 0) observed = true;
                if (finished || !(boolean) get(views, "jointActive")) break;
                check(++steps < 100_000, mode + " stalled");
            } while (true);
            check(!mode.equals("growth") || grew, "Fixture did not reach a live child");
            var latest = channel.latest();
            check(observed == (proof || feasible), mode + " unexpected publication " + latest);
            check(latest.originalInfeasible() == proof, mode + " leaked or lost original proof");
            if (proof) check(!pool.retained() && !pool.beginTurn(500_000), mode + " reopened a proved order");
            check((latest.plan() != null) == feasible, mode + " leaked or lost physical candidate");
            if (feasible) {
                var plan = latest.plan();
                check(plan.feasible() && plan.amount() == 2 && plan.initial().equals(Map.of("A", 1L, "B", 1L)),
                        mode + " funded from the wrong inventory");
                check(plan.patternTimes().equals(Map.of("a", 1L, "b", 1L)), mode + " wrong support");
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            }
            System.out.println(mode + " proof=" + latest.originalInfeasible() + " paid=" + feasible +
                    " steps=" + steps + " work=" + budget.nodes());
        }
        check(budget.reservedBytes() == 0, mode + " leaked memory");
        check(channel.latest().originalInfeasible() == proof && (channel.latest().plan() != null) == feasible,
                mode + " close revoked a snapshot");
    }

    private static void boundaries() throws Exception {
        var cancelled = new AtomicBoolean();
        var budget = budget(cancelled);
        var compiler = new GraphCompiler<>(List.of(A, B, C));
        var channel = new PlanChannel<String>(3);
        try (var pool = new GraphSupportNeighborhood<>(compiler, "T", 3, STOCK, Set.of(), Map.of(), Set.of(),
                false, true, budget, START)) {
            try {
                pool.forward(new PlanChannel<>(2), PlanChannel.Scope.EXACT);
                throw new AssertionError("Wrong amount accepted");
            } catch (IllegalArgumentException expected) { }
            pool.forward(channel, PlanChannel.Scope.EXACT);
            try {
                pool.forward(new PlanChannel<>(3), PlanChannel.Scope.EXACT);
                throw new AssertionError("Owner replacement accepted");
            } catch (IllegalStateException expected) { }
            var impostor = route("a", "C", "T");
            offer(pool, null, impostor, 3);
            check(((Map<?, ?>) get(pool, "pool")).isEmpty(), "Matching id accepted a foreign binding");
            try {
                offer(pool, new GraphCompiler<>(List.of(impostor)), impostor, 3);
                throw new AssertionError("Foreign scope accepted");
            } catch (IllegalArgumentException expected) { }
            offer(pool, compiler, A, 3);
            offer(pool, compiler, B, 3);
            ((GraphResidualSources<?>) get(pool, "residual")).close();
            check(!pool.beginTurn(1), "An unadmitted turn started");
            check(pool.beginTurn(500_000), "No resumed turn");
            cancelled.set(true);
            try {
                while (!pool.step()) { }
                throw new AssertionError("Cancellation ignored");
            } catch (CancellationException expected) { }
        }
        check(channel.latest().revision() == 0, "Cancellation or admission failure published evidence");
        check(budget.reservedBytes() == 0, "Cancelled fixture leaked memory");
    }

    private static void transfer(boolean omitted) throws Exception {
        var budget = budget(new AtomicBoolean());
        var compiler = new GraphCompiler<>(omitted ? List.of(A, B, C) : List.of(A, B));
        var local = new GraphCompiler<>(List.of(A, B), GraphMode.FULL, compiler.verificationCatalog());
        var channel = new PlanChannel<String>(3);
        var stock = PlanningInventory.withAmount(STOCK, "wide", BigInteger.ONE.shiftLeft(63));
        var changed = PlanningInventory.withAmount(stock, "wide", BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE));
        check(stock.equals(changed) && !PlanningInventory.sameAmounts(stock, changed), "Invalid width fixture");
        try (var proofs = new OrderProofs<String>(null, budget);
             var pool = new GraphSupportNeighborhood<>(compiler, "T", 3, stock, Set.of(), Map.of(), Set.of(),
                     false, true, budget, START);
             var child = new IntegerCountSearch<>(local, "T", 3, stock, Map.of(), Set.of(), Set.of(),
                     false, true, budget, START)) {
            pool.forward(channel, PlanChannel.Scope.EXACT);
            child.forward(channel, PlanChannel.Scope.DELIVERY_ONLY);
            set(pool, "search", child);
            check(pool.takeFullSearch(compiler, "T", 3, changed, Map.of(), Set.of(), Set.of(), false, true,
                    budget, START, proofs) == null, "Changed exact inventory accepted");
            if (omitted) {
                check(pool.takeFullSearch(compiler, "T", 3, stock, Map.of(), Set.of(), Set.of("c"), false, true,
                        budget, START, proofs) == null, "Changed exclusion made a restricted search look complete");
                check(pool.takeFullSearch(compiler, "T", 3, stock, Map.of(), Set.of(), Set.of(), false, true,
                        budget, START, proofs) == null, "Truncated support transferred as a full search");
                while (!child.step()) { }
                check(child.confirmedInfeasible() && !channel.latest().originalInfeasible(),
                        "Local proof escaped after refused transfers");
            } else {
                check(pool.takeFullSearch(compiler, "T", 3, stock, Map.of(), Set.of(), Set.of(), false, true,
                        budget, START, proofs) == child, "Exact handoff declined");
                child.forward(channel, PlanChannel.Scope.EXACT);
                pool.close();
                while (!child.step()) { }
                check(channel.latest().originalInfeasible() && !pool.confirmedInfeasible(),
                        "Transferred proof returned to its former owner");
                check(!pool.beginTurn(500_000), "Detached owner restarted");
            }
        }
        check(budget.reservedBytes() == 0, "Transfer leaked memory");
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[] { "full", "reversed", "unrelated", "same-target",
                "hidden-input", "hidden-seed", "growth", "excluded", "derived", "acyclic", "nested", "delivery",
                "full-positive", "partial-positive", "snapshot-positive" } : args) run(mode);
        boundaries();
        transfer(true);
        transfer(false);
    }
}
