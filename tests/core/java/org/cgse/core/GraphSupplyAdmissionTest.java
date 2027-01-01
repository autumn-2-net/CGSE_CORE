// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** A regional bill, a proof on stock and a joint terminal quote are separate events. */
public final class GraphSupplyAdmissionTest {
    private static final String SERIES = "graph.series", BALANCE = "graph.balance",
            QUOTES = "graph.terminal_prices", PAYMENT = "graph.positive_refill";

    private record Order(List<GraphRecipe<String>> rules, Map<String, Long> stock, int amount, boolean recycle) {}

    // With d direct lots (including the costly alternative) and c conversions,
    // d+c >= 38 and 13d-4c >= 75 imply d >= 14 and R >= 16d+5c+75 >= 419.
    // Fourteen direct lots and 24 conversions attain it. The recycle version
    // can run the return after every direct lot, starting with just one Z.
    private static Order order(boolean recycle, boolean reverse, long raw) {
        var rows = new ArrayList<GraphRecipe<String>>();
        for (String id : List.of("direct", "other")) {
            var inputs = new ArrayList<>(List.of(new GraphRecipe.Slot<>("R", id.equals("direct") ? 16 : 23),
                    new GraphRecipe.Slot<>("Q", 2)));
            if (recycle) inputs.add(new GraphRecipe.Slot<>("Z", 1));
            var outputs = new LinkedHashMap<String, Long>();
            outputs.put("A", 10L);
            outputs.put("B", 13L);
            if (recycle) outputs.put("X", 1L);
            rows.add(new GraphRecipe<>(id, id, inputs, outputs));
        }
        rows.add(1, new GraphRecipe<>("convert", "convert", List.of(new GraphRecipe.Slot<>("B", 4),
                new GraphRecipe.Slot<>("R", 5), new GraphRecipe.Slot<>("Q", 4)), Map.of("A", 10L)));
        rows.add(2, new GraphRecipe<>("goal", "goal", List.of(new GraphRecipe.Slot<>("A", 25),
                new GraphRecipe.Slot<>("B", 5), new GraphRecipe.Slot<>("R", 5)), Map.of("goal", 1L)));
        if (recycle) rows.add(new GraphRecipe<>("return", "return", List.of(new GraphRecipe.Slot<>("X", 1)),
                Map.of("Z", 1L)));
        if (reverse) Collections.reverse(rows);
        var stock = new LinkedHashMap<String, Long>();
        stock.put("R", raw);
        stock.put("Q", 228L);
        if (recycle) stock.put("Z", 1L);
        return new Order(rows, stock, 15, recycle);
    }

    private static long visits(AlgorithmMetrics metrics, String service) {
        var usage = metrics.algorithms().get(service);
        return usage == null ? 0 : usage.dispatches();
    }

    private static void verify(Order order, GraphPlan<String> proposal) {
        if (proposal.amount() != order.amount || !proposal.target().equals("goal"))
            throw new AssertionError("Wrong order");
        var paid = proposal.fundedForVerification();
        PlanVerifier.verify(paid);
        PlanVerifier.verifyRuntimeInventory(paid);
    }

    private record Run(GraphPlan<String> first, GraphPlan<String> result, boolean proof, AlgorithmMetrics metrics) {}

    private static Run run(Order order, Set<String> off, int work, GraphMode mode, boolean force) {
        var b = new PlanningBudget(0, work, work, 8192, 64L << 20, () -> false, () -> 0L).disableAlgorithms(off);
        b.enableAlgorithmMetrics();
        var graph = new GraphPlanningWork<>(new GraphCompiler<>(order.rules), "goal", order.amount, order.stock, Set.of(),
                Map.of(), order.recycle, force, b, mode).catalysts(CatalystPolicy.MINIMAL);
        GraphPlan<String> first = null;
        try {
            boolean done;
            do {
                done = graph.step();
                if (first == null && graph.latest().plan() != null) {
                    first = graph.latest().plan();
                    verify(order, first);
                }
            } while (!done);
            var answer = graph.result();
            var last = graph.latest();
            if (PlanRetention.usable(answer)) {
                if (answer != last.plan()) throw new AssertionError("Stale publication");
                verify(order, answer);
                answer.alternatives().forEach(option -> verify(order, option));
            }
            if (last.status().originalInfeasible() && (mode != GraphMode.FULL || order.stock.getOrDefault("R", 0L) >= 419))
                throw new AssertionError("Escaped or false shortage proof");
            var trace = b.algorithmMetrics();
            for (var id : off) if (visits(trace, id) != 0) throw new AssertionError("Disabled service ran " + id);
            long pricing = visits(trace, "count_supply_pricing") + visits(trace, "count_supply_corner");
            if (visits(trace, QUOTES) != pricing)
                throw new AssertionError("Unattributed price turns " + visits(trace, QUOTES) + "/" + pricing);
            return new Run(first, answer, last.status().originalInfeasible(), trace);
        } finally {
            graph.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Retained workspace");
        }
    }

    private static Run full(Order order, int work, Set<String> off) {
        var run = run(order, off, work, GraphMode.FULL, true);
        if (!off.contains(QUOTES) && visits(run.metrics, QUOTES) == 0)
            throw new AssertionError("Eligible supplier suppressed by " + off);
        if (!order.recycle && !off.contains(BALANCE) && visits(run.metrics, BALANCE) == 0)
            throw new AssertionError("Eligible balance suppressed by " + off);
        return run;
    }

    private static void dag() {
        var shortfall = order(false, false, 418);
        for (var off : List.of(Set.<String>of(), Set.of(SERIES))) {
            var run = full(shortfall, 5000, off);
            if (!run.proof || !run.result.missing().equals(Map.of("R", 1L)) || run.result.alternatives().isEmpty())
                throw new AssertionError("Lost joint repair or its archive " + run.result.missing());
        }
        for (var off : List.of(Set.of(SERIES), Set.of(BALANCE), Set.of(SERIES, BALANCE))) {
            for (boolean reverse : List.of(false, true)) {
                var early = full(order(false, reverse, 418), 1500, off);
                if (early.first == null || early.proof || visits(early.metrics, PAYMENT) == 0 ||
                        !early.result.missing().equals(Map.of("R", 265L)))
                    throw new AssertionError("Lost conditional payment " + off + " " + reverse);
            }
            if (!full(order(false, false, 419), 5000, off).result.status().executable())
                throw new AssertionError("Lost stock solution " + off);
        }
        full(shortfall, 5000, Set.of(QUOTES));
        var plain = full(shortfall, 1500, Set.of(SERIES, BALANCE, QUOTES));
        if (plain.first == null || plain.proof) throw new AssertionError("Lost ordinary payment");
    }

    // Publish a sibling's first receipt between pricing turns. A funded
    // attempt cannot pay this order (R < 419). Its failure must leave the
    // in-flight relaxed demand available, even if its sibling runs out of space.
    private static void lateOpening(boolean pressure, boolean cancel) {
        var order = order(false, false, 418);
        var b = new PlanningBudget(0, 5000, 5000, 8192, 64L << 20, () -> false, () -> 0L);
        boolean[] asked = {false}, ready = {false};
        boolean attempted = false;
        long occupied = 0;
        try (var search = new CountSupplySearch<>(new GraphCompiler<>(order.rules), "goal", order.amount,
                order.stock, Set.of(), false, b, 0)) {
            search.preferStockWhen(() -> { asked[0] = true; return ready[0]; });
            while (!search.step()) {
                if (occupied > 0) { b.release(occupied); occupied = 0; }
                ready[0] = asked[0];
                if (!attempted && search.fundedStockTried() && search.result() == null) {
                    attempted = true;
                    if (pressure) { occupied = b.availableBytes(); b.reserve(occupied); }
                    if (cancel) b.cancel();
                }
            }
            if (cancel || !attempted) throw new AssertionError("Missed the late stock turn");
            var paid = search.result();
            if (paid == null || !paid.missing().equals(Map.of("R", 265L)))
                throw new AssertionError("Lost the pending relaxed demand");
            verify(order, paid);
        } catch (CancellationException stopped) {
            if (!cancel || !attempted) throw stopped;
        } finally {
            b.release(occupied);
            if (b.reservedBytes() != 0) throw new AssertionError("Late stock attempt retained memory");
        }
    }

    private static void cycle() {
        var shortage = order(true, false, 418);
        var run = full(shortage, 5000, Set.of(BALANCE));
        if (!run.result.missing().equals(Map.of("R", 1L)) || visits(run.metrics, SERIES) != 0)
            throw new AssertionError("Failed to price the return " + run.result.missing());
        var funded = full(order(true, false, 419), 5000, Set.of(BALANCE)).result;
        if (!funded.status().executable() || funded.initial().getOrDefault("Z", 0L) != 1 ||
                !funded.patternTimesExact().containsKey("return"))
            throw new AssertionError("Unverified recycle");
        for (var restricted : List.of(run(shortage, Set.of(BALANCE), 5000, GraphMode.ACYCLIC, true),
                run(shortage, Set.of(BALANCE), 5000, GraphMode.FULL, false))) {
            if (visits(restricted.metrics, QUOTES) != 0)
                throw new AssertionError("Quote crossed the domain or forced-craft boundary");
        }
    }

    // Stock closes before the first bill. Pricing must keep its own ticket
    // after the balance cursor retires. Each of seven lots needs four inputs.
    private static void afterProof() {
        var both = new LinkedHashMap<String, Long>();
        both.put("A", 1L);
        both.put("B", 1L);
        var rows = List.of(new GraphRecipe<>("red", "red", List.of(new GraphRecipe.Slot<>("a", 3),
                        new GraphRecipe.Slot<>("b", 1)), both),
                new GraphRecipe<>("blue", "blue", List.of(new GraphRecipe.Slot<>("a", 1),
                        new GraphRecipe.Slot<>("b", 3)), both),
                new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("A", 1),
                        new GraphRecipe.Slot<>("B", 1)), Map.of("goal", 1L)));
        var order = new Order(rows, Map.of("a", 7L, "b", 12L), 7, false);
        var run = full(order, 5000, Set.of());
        if (!run.proof || !run.result.missing().equals(Map.of("b", 9L)) || run.result.alternatives().isEmpty())
            throw new AssertionError("Lost paid frontier after stock proof");
    }

    private static void stop(boolean cancel, boolean memory) {
        var order = order(true, false, 418);
        var b = TerminalBillHandoffTest.budget().disableAlgorithms(Set.of(BALANCE));
        b.enableAlgorithmMetrics();
        var graph = new GraphPlanningWork<>(new GraphCompiler<>(order.rules), "goal", order.amount, order.stock, true, true, b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            while (graph.latest().plan() == null)
                if (graph.step()) throw new AssertionError("No live quote");
            var first = graph.latest();
            if (!first.plan().missing().equals(Map.of("R", 1L)) || first.status().originalInfeasible())
                throw new AssertionError("Unexpected first receipt");
            if (cancel) {
                b.cancel();
                try {
                    graph.step();
                    throw new AssertionError("Cancelled quote delivered");
                } catch (CancellationException expected) {
                    if (graph.latest() != first) throw new AssertionError("Publication after cancellation");
                }
            } else {
                var retained = TerminalBillHandoffTest.cut(graph, b, memory);
                verify(order, retained);
                if (!PlanRetention.sameWitness(retained, first.plan()) || graph.latest().status().originalInfeasible())
                    throw new AssertionError("Interrupted payment changed the evidence");
            }
        } finally {
            graph.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Interrupted supplier retained memory");
            if (graph.waitingFor() != null || !b.algorithmMetrics().instances().equals(b.algorithmMetrics().instances()))
                throw new AssertionError("Interrupted supplier still waiting");
        }
    }

    private static void retirement() {
        var order = order(false, false, 418);
        var b = TerminalBillHandoffTest.budget();
        b.enableAlgorithmMetrics();
        var graph = new GraphPlanningWork<>(new GraphCompiler<>(order.rules), "goal", order.amount, order.stock,
                false, true, b).catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!graph.latest().status().originalInfeasible())
                if (graph.step()) throw new AssertionError("No continuation after the stock proof");
            var retired = b.algorithmMetrics();
            if (graph.latest().plan() == null || graph.waitingFor() != null)
                throw new AssertionError("Pending stock proof or invoice");
            while (!graph.step()) {}
            var settled = b.algorithmMetrics();
            for (var id : List.of(PAYMENT, QUOTES)) {
                var before = retired.algorithms().get(id);
                var after = settled.algorithms().get(id);
                if (before == null || before.dispatches() != after.dispatches() ||
                        before.queuedNanos() != after.queuedNanos() || before.waitingNanos() != after.waitingNanos())
                    throw new AssertionError("Retired service still pending " + id);
            }
            if (!graph.result().missing().equals(Map.of("R", 1L))) throw new AssertionError("Lost improvement");
        } finally {
            graph.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Retired supplier retained memory");
        }
    }

    // Before the first possible payment turn, merely allowing the strategy
    // must not debit the source or reserve space for a speculative prefix.
    private static void paymentAdmission() {
        var order = order(false, false, 418);
        var on = TerminalBillHandoffTest.budget().disableAlgorithms(Set.of(SERIES, BALANCE, QUOTES));
        var off = TerminalBillHandoffTest.budget().disableAlgorithms(Set.of(SERIES, BALANCE, QUOTES, PAYMENT));
        on.enableAlgorithmMetrics();
        off.enableAlgorithmMetrics();
        var active = new GraphPlanningWork<>(new GraphCompiler<>(order.rules), "goal", order.amount, order.stock,
                false, true, on).catalysts(CatalystPolicy.MINIMAL);
        var control = new GraphPlanningWork<>(new GraphCompiler<>(order.rules), "goal", order.amount, order.stock,
                false, true, off).catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!active.step()) {
                var trace = on.algorithmMetrics();
                if (trace.algorithms().containsKey(PAYMENT)) break;
                if (control.step() || on.searchTicks() != off.searchTicks() ||
                        trace.compilationTicks() != off.algorithmMetrics().compilationTicks() ||
                        on.reservedBytes() != off.reservedBytes())
                    throw new AssertionError("Unscheduled payment charged work or memory " +
                            (on.searchTicks() - off.searchTicks()) + "/" + (on.reservedBytes() - off.reservedBytes()));
            }
            while (visits(on.algorithmMetrics(), PAYMENT) == 0)
                if (active.step()) throw new AssertionError("No payment turn");
            var receipt = on.algorithmMetrics().algorithms().get(PAYMENT);
            if (receipt.admittedSearchTicks() == 0 || receipt.peakVisitBytes() == 0)
                throw new AssertionError("Payment setup missing from its ticket");
        } finally {
            active.close();
            control.close();
            if (on.reservedBytes() != 0 || off.reservedBytes() != 0) throw new AssertionError("Unreleased payment");
        }
    }

    // Four units of raw input are necessary if the sibling terminals
    // cannot start. A coproduct can release one sibling after the first lot.
    // Any such channel invalidates the restricted shortage argument.
    private static void support() {
        for (boolean coupled : List.of(false, true)) {
            var rows = new ArrayList<GraphRecipe<String>>();
            for (int i = 0; i < 32; i++) {
                var side = "side" + i;
                rows.add(new GraphRecipe<>(side, side,
                        List.of(new GraphRecipe.Slot<>("other" + i, 1)), Map.of("goal", 1L)));
            }
            rows.add(new GraphRecipe<>("main", "main", List.of(new GraphRecipe.Slot<>("basic", 2)),
                    coupled ? Map.of("goal", 1L, "other0", 1L) : Map.of("goal", 1L)));
            for (boolean reverse : List.of(false, true)) {
                if (reverse) Collections.reverse(rows);
                var order = new Order(rows, Map.of("basic", 3L), 2, false);
                for (var off : List.of(Set.<String>of(), Set.of("graph.quantity"))) {
                    var run = run(order, off, 100_000, GraphMode.FULL, true);
                    if (coupled) {
                        if (!run.result.status().executable() || run.proof) throw new AssertionError("Omitted a possible firing");
                    } else {
                        if (!run.proof || !run.result.missing().equals(Map.of("basic", 1L)))
                            throw new AssertionError("Wrong terminal minimum");
                        if (off.isEmpty() && visits(run.metrics, "graph.quantity") == 0)
                            throw new AssertionError("Restricted analysis bypassed its service");
                    }
                }
            }
        }
    }

    private static void parallel() throws Exception {
        for (int width : new int[]{2, 4}) {
            try (var scheduler = new PlanningScheduler(width, 4, 128, 2_000_000L)) {
                for (boolean cycle : new boolean[]{false, true}) {
                    for (boolean reverse : new boolean[]{false, true}) {
                        for (long raw : new long[]{418, 419}) {
                            var order = order(cycle, reverse, raw);
                            // The reversed cyclic order needs ~140k to certify its best bill.
                            // Keep the tight budget on the simple order as a separate gate.
                            long base = reverse || cycle ? 200_000 : 5_000;
                            var limit = PlanningBudget.parallelWorkLimit(base, width, true);
                            var b = new PlanningBudget(0, limit, () -> false);
                            var graph = new GraphPlanningWork<>(new GraphCompiler<>(order.rules), "goal",
                                    order.amount, order.stock, Set.of(), Map.of(), order.recycle, true,
                                    b, GraphMode.FULL).catalysts(CatalystPolicy.MINIMAL);
                            var answer = scheduler.submit(graph, b).get(10, java.util.concurrent.TimeUnit.SECONDS);
                            verify(order, answer);
                            answer.alternatives().forEach(option -> verify(order, option));
                            if (answer.status().executable() != (raw == 419) ||
                                    graph.latest().status().originalInfeasible() != (raw == 418) ||
                                    !answer.missing().equals(raw == 418 ? Map.of("R", 1L) : Map.of()))
                                throw new AssertionError("Wrong parallel outcome " + answer.status() + " " + answer.missing());
                            if (b.reservedBytes() != 0 || b.searchWork() > limit || b.compilationWork() > limit)
                                throw new AssertionError("Leaked or overran parallel budget");
                        }
                    }
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        parallel();
        support();
        retirement();
        paymentAdmission();
        afterProof();
        lateOpening(false, false);
        lateOpening(true, false);
        lateOpening(false, true);
        dag();
        cycle();
        stop(false, false);
        stop(false, true);
        stop(true, false);
    }
}
