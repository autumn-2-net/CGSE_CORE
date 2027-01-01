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

    // Allow two paid columns but not the optional residual-ranking workspace.
    // Restore all headroom before the actual count search starts.
    private static void partial(GraphSupportNeighborhood<String> pool, GraphCompiler<String> compiler,
                                long amount, PlanningBudget budget) {
        long held = budget.availableBytes() - 1024;
        budget.reserve(held);
        try {
            offer(pool, compiler, A, amount);
            check(!pool.ready(), "Pressure did not defer expansion of the single source");
            offer(pool, null, B, amount);
            check(pool.ready(), "Two paid sources not admitted");
        } finally { budget.release(held); }
    }

    private static void offer(GraphSupportNeighborhood<String> pool, GraphCompiler<String> origin,
                              GraphRecipe<String> recipe, long amount) {
        var recipes = Map.of(recipe.id(), recipe);
        var graph = new GraphCompiler.Compiled<>(recipes, Map.of("T", recipe), List.of());
        String input = recipe.inputs().keySet().iterator().next();
        var failed = new GraphPlan<>("T", amount, false, new PlanStep.Batch(recipe.id(), amount), recipes,
                Map.of(input, amount), Map.of(), Map.of(input, amount - 1), PlanningStatus.refill(false), 0, 0);
        publish(pool, origin, graph, failed);
    }

    static <K> void publish(GraphSupportNeighborhood<K> pool, GraphCompiler<K> origin,
                            GraphCompiler.Compiled<K> graph, GraphPlan<K> candidate) {
        try (var transfer = pool.new Offer(origin, graph, candidate)) {
            while (!transfer.step()) {}
        }
    }

    private static PlanningBudget budget(AtomicBoolean cancelled) {
        return new PlanningBudget(0, 10_000_000, 128L << 20, cancelled::get, System::nanoTime);
    }

    private static void run(String mode) {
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
        try (var pool = new GraphSupportNeighborhood<>(compiler, "T", amount, stock, Set.of(), seeds,
                excluded, false, true, budget, START)) {
            pool.forward(channel, scope);
            pool.forward(channel, scope);
            if (mode.equals("snapshot-positive")) stock.clear();
            partial(pool, compiler, amount, budget);
            check(pool.beginTurn(), mode + " declined support");
            boolean observed = false, grew = false;
            int steps = 0;
            do {
                boolean finished = pool.step();
                if (!finished && mode.equals("growth") && !grew) {
                    offer(pool, compiler, C, amount);
                    grew = true;
                }
                var latest = channel.latest();
                long work = budget.nodes(), bytes = budget.reservedBytes();
                if (pool.verifiedWitness() != null)
                    check(latest.plan() != null, mode + " paid child not visible before completion");
                check(pool.confirmedInfeasible() == latest.status().originalInfeasible(), mode + " owner disagrees");
                check(channel.latest() == latest && work == budget.nodes() && bytes == budget.reservedBytes(),
                        mode + " observation changed the continuation");
                if (latest.revision() != 0) observed = true;
                if (finished) break;
                check(++steps < 100_000, mode + " stalled");
            } while (true);
            check(!mode.equals("growth") || grew, "Fixture did not reach a live child");
            var latest = channel.latest();
            check(observed == (proof || feasible), mode + " unexpected publication " + latest);
            check(latest.status().originalInfeasible() == proof, mode + " leaked or lost original proof");
            if (proof) check(!pool.ready() && !pool.beginTurn(), mode + " reopened a proved order");
            check((latest.plan() != null) == feasible, mode + " leaked or lost physical candidate");
            if (feasible) {
                var plan = latest.plan();
                check(plan.status().executable() && plan.amount() == 2 && plan.initial().equals(Map.of("A", 1L, "B", 1L)),
                        mode + " funded from the wrong inventory");
                check(plan.patternTimes().equals(Map.of("a", 1L, "b", 1L)), mode + " wrong support");
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            }
            if (grew) {
                check(pool.beginTurn(), "Additional source never scheduled");
                while (!pool.step()) {}
                var paid = channel.latest().plan();
                check(paid != null && paid.status().executable() && paid.initial().equals(STOCK)
                        && !channel.latest().status().originalInfeasible(), "Expanded support did not deliver");
                PlanVerifier.verify(paid);
                PlanVerifier.verifyRuntimeInventory(paid);
            }
            System.out.println(mode + " proof=" + latest.status().originalInfeasible() + " paid=" + feasible +
                    " steps=" + steps + " work=" + budget.nodes());
        }
        check(budget.reservedBytes() == 0, mode + " leaked memory");
        check(channel.latest().status().originalInfeasible() == proof && (channel.latest().plan() != null) == (feasible || mode.equals("growth")),
                mode + " close revoked a snapshot");
    }

    // No stock view calls offer(). A paid word published by a different
    // strategy is enough to seed the support cursor. Its extra A is not stock.
    private static void publication(boolean cancel, boolean blocked) {
        var stop = new AtomicBoolean();
        var b = budget(stop);
        var compiler = new GraphCompiler<>(List.of(A, B));
        var channel = new PlanChannel<String>(2);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 1), new PlanStep.Batch("a", 1)));
        var paid = new GraphPlan<>("T", 2, false, word, Map.of("a", A), Map.of("A", 2L), Map.of(),
                Map.of("A", 1L), PlanningStatus.refill(false), 0, 0);
        PlanVerifier.verify(paid.fundedForVerification());
        try (var pool = new GraphSupportNeighborhood<>(compiler, "T", 2, STOCK, Set.of(), Map.of(), Set.of(),
                false, true, b, START)) {
            pool.forward(channel, PlanChannel.Scope.EXACT);
            check(!pool.ready(), "Support ran without an input");
            channel.witness(paid, true);
            var before = channel.latest();
            check(pool.ready() && !before.status().originalInfeasible() && PlanRetention.preview(before.plan()),
                    "Paid word did not wake its consumer");
            if (blocked) {
                long held = b.availableBytes();
                b.reserve(held);
                try {
                    pool.step();
                    check(!pool.ready() && channel.latest() == before, "Denied index spun or revoked a receipt");
                } finally { b.release(held); }
            } else if (cancel) {
                CountFrontierChecks.visit(b, 1, pool::step);
                check(pool.ready() && b.reservedBytes() > 0, "Transfer never suspended");
                stop.set(true);
                try {
                    pool.step();
                    throw new AssertionError("Cancelled transfer resumed");
                } catch (CancellationException expected) { }
                check(channel.latest() == before, "Cancelled transfer altered the receipt");
            } else {
                while (pool.ready()) CountFrontierChecks.visit(b, 1, pool::step);
                var plan = channel.latest().plan();
                check(plan.status().executable() && !channel.latest().status().originalInfeasible() &&
                        plan.initial().equals(Map.of("A", 1L, "B", 1L)) &&
                        plan.patternTimes().equals(Map.of("a", 1L, "b", 1L)), "Paid A leaked into stock");
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            }
        }
        check(b.reservedBytes() == 0, "Publication cursor leaked");
    }

    private static void boundaries() {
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
            check(!pool.ready(), "Matching id accepted a foreign binding");
            try {
                offer(pool, new GraphCompiler<>(List.of(impostor)), impostor, 3);
                throw new AssertionError("Foreign scope accepted");
            } catch (IllegalArgumentException expected) { }
            offer(pool, compiler, A, 3);
            offer(pool, compiler, B, 3);
            check(pool.beginTurn(), "No resumed turn");
            cancelled.set(true);
            try {
                while (!pool.step()) { }
                throw new AssertionError("Cancellation ignored");
            } catch (CancellationException expected) { }
        }
        check(channel.latest().revision() == 0, "Cancellation or admission failure published evidence");
        check(budget.reservedBytes() == 0, "Cancelled fixture leaked memory");
    }

    private static void transfer(boolean omitted) {
        var budget = budget(new AtomicBoolean());
        var compiler = new GraphCompiler<>(omitted ? List.of(A, B, C) : List.of(A, B));
        var channel = new PlanChannel<String>(3);
        var stock = PlanningInventory.withAmount(STOCK, "wide", BigInteger.ONE.shiftLeft(63));
        var changed = PlanningInventory.withAmount(stock, "wide", BigInteger.ONE.shiftLeft(63).add(BigInteger.ONE));
        check(stock.equals(changed) && !PlanningInventory.sameAmounts(stock, changed), "Invalid width fixture");
        try (var proofs = new OrderProofs<String>(null, budget);
             var pool = new GraphSupportNeighborhood<>(compiler, "T", 3, stock, Set.of(), Map.of(), Set.of(),
                     false, true, budget, START)) {
            pool.forward(channel, PlanChannel.Scope.DELIVERY_ONLY);
            partial(pool, compiler, 3, budget);
            check(pool.beginTurn(), "No child to transfer");
            check(!pool.step(), "No suspended count search");
            check(pool.takeFullSearch(compiler, "T", 3, changed, Map.of(), Set.of(), Set.of(), false, true,
                    budget, START, proofs) == null, "Changed exact inventory accepted");
            if (omitted) {
                check(pool.takeFullSearch(compiler, "T", 3, stock, Map.of(), Set.of(), Set.of("c"), false, true,
                        budget, START, proofs) == null, "Changed exclusion made a restricted search look complete");
                check(pool.takeFullSearch(compiler, "T", 3, stock, Map.of(), Set.of(), Set.of(), false, true,
                        budget, START, proofs) == null, "Truncated support transferred as a full search");
                while (!pool.step()) {}
                check(pool.result() == null && !pool.confirmedInfeasible() && channel.latest().revision() == 0,
                        "Local proof escaped after refused transfers");
            } else {
                try (var child = pool.takeFullSearch(compiler, "T", 3, stock, Map.of(), Set.of(), Set.of(), false,
                        true, budget, START, proofs)) {
                    check(child != null, "Exact handoff declined");
                    child.forward(channel, PlanChannel.Scope.EXACT);
                    pool.close();
                    while (!child.step()) {}
                    check(child.confirmedInfeasible() && channel.latest().status().originalInfeasible() && !pool.confirmedInfeasible(),
                            "Transferred proof returned to its former owner");
                    check(!pool.beginTurn(), "Detached owner restarted");
                }
            }
        }
        check(budget.reservedBytes() == 0, "Transfer leaked memory");
    }

    private static void portfolio(PlanChannel.Scope scope) {
        var b = budget(new AtomicBoolean());
        var compiler = new GraphCompiler<>(List.of(A, B));
        var channel = new PlanChannel<String>(3);
        boolean exact = scope == PlanChannel.Scope.EXACT;
        try (var views = new GraphStockViewPortfolio<>(compiler, "T", 3, STOCK, Set.of(), Map.of(), Set.of(),
                false, true, CatalystPolicy.MINIMAL, b, START)) {
            views.forward(channel, scope);
            boolean done;
            do {
                done = views.step();
                check(!views.confirmedInfeasible() || exact, "Limited proof escaped");
                check(views.confirmedInfeasible() == channel.latest().status().originalInfeasible(), "View lost child verdict");
            } while (!done);
            check(channel.latest().status().originalInfeasible() == exact && channel.latest().plan() == null,
                    "Portfolio changed proof scope: " + scope);
        }
        check(b.reservedBytes() == 0, "Proof relay leaked");
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[] { "full", "reversed", "unrelated", "same-target",
                "hidden-input", "hidden-seed", "growth", "excluded", "derived", "acyclic", "nested", "delivery",
                "full-positive", "partial-positive", "snapshot-positive" } : args) run(mode);
        for (var scope : PlanChannel.Scope.values()) portfolio(scope);
        boundaries();
        publication(false, false);
        publication(true, false);
        publication(false, true);
        transfer(true);
        transfer(false);
    }
}
