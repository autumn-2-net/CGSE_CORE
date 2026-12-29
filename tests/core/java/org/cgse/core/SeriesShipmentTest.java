// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Co-products, competing raw debits and final deliveries share one stock. */
public final class SeriesShipmentTest {
    private static GraphRecipe<String> recipe(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream()
                .map(port -> new GraphRecipe.Slot<>(port.getKey(), port.getValue())).toList(), outputs);
    }

    private static List<GraphRecipe<String>> sources(long scale, boolean reverse) {
        var direct = recipe("direct", Map.of("ore", 2 * scale), Map.of("board", 1L, "wire", 2L));
        var other = recipe("other", Map.of("scrap", 2L), Map.of("board", 1L, "wire", 1L));
        var parts = new LinkedHashMap<String, Long>();
        for (var part : reverse ? List.of("ore", "board", "wire") : List.of("wire", "board", "ore"))
            parts.put(part, part.equals("ore") ? scale : 1L);
        var finish = recipe("finish", parts, Map.of("T", 2L));
        return reverse ? List.of(other, direct, finish) : List.of(direct, other, finish);
    }

    private static GraphPlan<String> solve(List<GraphRecipe<String>> rules, GraphMode mode,
            Map<String, Long> opening, Map<String, Long> seeds, Set<String> external, long amount,
            boolean force, long spare, int stop) {
        var budget = new PlanningBudget(0, 250_000, 250_000, 8192, 32L << 20,
                () -> false, System::nanoTime, true);
        long occupied = budget.availableBytes() - spare;
        if (!budget.tryReserve(occupied)) throw new AssertionError();
        var compiler = new GraphCompiler<>(rules, mode, rules);
        int calls = 0;
        try (var search = new SeriesBatchAllocation<>(compiler, "T", amount, opening, seeds, external, force, true,
                budget, System.nanoTime())) {
            search.allowBill();
            while (true) {
                if (++calls == stop) budget.cancel();
                if (search.step()) break;
            }
            if (search.minimumShortfall() || search.directBill()) throw new AssertionError("False proof or bill");
            var plan = search.result();
            if (plan == null) return null;
            if (!plan.feasible() || !plan.missingExact().isEmpty()) throw new AssertionError("Unfunded word");
            for (var e : plan.initialExact().entrySet())
                if (e.getValue().compareTo(PlanningInventory.exactAmount(opening, e.getKey())) > 0)
                    throw new AssertionError("Double debit " + e);
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            return plan;
        } catch (CancellationException interrupted) {
            if (calls != stop) throw interrupted;
            return null;
        } catch (PlanningBudget.Exhausted interrupted) {
            if (interrupted.limit() != PlanningBudget.Limit.MEMORY_LIMIT || occupied == 0) throw interrupted;
            return null;
        } finally {
            budget.release(occupied);
            if (budget.reservedBytes() != 0) throw new AssertionError("Lease after " + calls);
        }
    }

    private static final long FULL = 32L << 20;

    // Both presses make a plate. The faster one can spend the only
    // feed for the cover. Scrap can fund the wire instead. The two
    // presses draw different lots, so a one-for-one swap cannot help.
    private static void reserveCover(GraphMode mode, boolean reverse) {
        var wire = recipe("wire", Map.of("ore", 1L), Map.of("plate", 1L, "wire", 2L));
        var cover = recipe("cover", Map.of("ore", 2L), Map.of("plate", 1L, "cover", 1L));
        var wind = recipe("wind", Map.of("scrap", 1L), Map.of("wire", 2L));
        var cast = recipe("cast", Map.of("scrap", 2L), Map.of("cover", 1L));
        var finish = new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("plate", 1L, 0),
                new GraphRecipe.Slot<>("wire", 2L, 1), new GraphRecipe.Slot<>("cover", 1L, 2)), Map.of("T", 1L));
        var rows = reverse ? List.of(finish, cast, cover, wind, wire) : List.of(wire, wind, cover, cast, finish);
        var stock = Map.of("ore", 2L, "scrap", 1L);
        var word = solve(rows, mode, stock, Map.of(), Set.of(), 1, true, FULL, 0);
        if (word == null || !word.patternTimesExact().keySet().equals(Set.of("cover", "wind", "finish")))
            throw new AssertionError("Committed ore before checking the cover");
        var shortOne = Map.of("ore", 1L, "scrap", 1L);
        if (solve(rows, mode, shortOne, Map.of(), Set.of(), 1, true, FULL, 0) != null)
            throw new AssertionError("Used the same ore twice");
    }

    // The plate order consumes all ore. The wire and cover demands then
    // force the unique split, even when the two initial shares are far off.
    private static void bulkTransfers() {
        long lots = (1L << 44) + 7;
        for (long forWire : new long[] {1, lots / 5, lots - 1}) {
            var wire = recipe("wire", Map.of("ore", 1L), Map.of("plate", 1L, "wire", 4L));
            var cover = recipe("cover", Map.of("ore", 1L), Map.of("plate", 1L, "cover", 5L));
            var finish = recipe("finish", Map.of("plate", lots, "wire", 4 * forWire,
                    "cover", 5 * (lots - forWire)), Map.of("T", 1L));
            for (var rules : List.of(List.of(wire, cover, finish), List.of(finish, cover, wire))) {
                var budget = new PlanningBudget(0, 32_768, 1L << 20, () -> false, System::nanoTime);
                try (var route = new ShipmentRouting<>(new GraphCompiler<>(rules), budget, Map.of("ore", lots),
                        Map.of(), finish, BigInteger.ONE, 0)) {
                    while (!route.step(budget.remainingWork())) {}
                    if (route.best == null || route.paid() || route.best.length != 2)
                        throw new AssertionError("Long shipment not covered from stock");
                    for (int i = 0; i < route.best.length; i++) {
                        long expected = route.sources.get(i).id().equals("wire") ? forWire : lots - forWire;
                        if (route.best[i] != expected) throw new AssertionError("Transfer changed stock");
                    }
                }
                if (budget.reservedBytes() != 0) throw new AssertionError("Outstanding routing charge");
            }
        }
    }

    public static void main(String[] args) {
        bulkTransfers();
        for (var mode : GraphMode.values()) for (boolean reverse : List.of(false, true)) reserveCover(mode, reverse);
        for (var mode : GraphMode.values()) for (boolean reverse : List.of(false, true))
            for (long scale : new long[]{1, 1000}) {
                var rules = sources(scale, reverse);
                var exact = Map.of("ore", 4 * scale, "scrap", 2L, "T", 9L);
                var plan = solve(rules, mode, exact, Map.of(), Set.of(), 3, true, FULL, 0);
                // Two finished lots consume two ore units. The other two
                // afford one direct batch. Exactly one scrap batch remains.
                if (plan == null || !plan.patternTimesExact().equals(
                        Map.of("finish", BigInteger.TWO, "other", BigInteger.ONE, "direct", BigInteger.ONE)))
                    throw new AssertionError("Lost shared delivery " + mode + " " + reverse);
                var shortOne = Map.of("ore", 4 * scale - 1, "scrap", 2L, "T", 9L);
                if (solve(rules, mode, shortOne, Map.of(), Set.of(), 3, true, FULL, 0) != null)
                    throw new AssertionError("Spent assembly share");
                var fromStock = Map.of("ore", scale, "scrap", 2L, "T", 2L);
                var rest = solve(rules, mode, fromStock, Map.of(), Set.of(), 3, false, FULL, 0);
                if (rest == null || !BigInteger.ONE.equals(rest.patternTimesExact().get("finish")))
                    throw new AssertionError("Ignored opening target");
                if (solve(rules, mode, exact, Map.of("ore", scale), Set.of(), 3, true, FULL, 0) != null ||
                        solve(rules, mode, shortOne, Map.of(), Set.of("ore"), 3, true, FULL, 0) != null)
                    throw new AssertionError("Unsupported ownership");
            }
        var rules = sources(1, false);
        var exact = Map.of("ore", 4L, "scrap", 2L);
        for (int step = 1; step <= 60; step++)
            solve(rules, GraphMode.FULL, exact, Map.of(), Set.of(), 3, true, FULL, step);
        for (long available : new long[]{1024, 3200, 4000, 5300, 7600, 9200, 12000, 1 << 18})
            solve(rules, GraphMode.FULL, exact, Map.of(), Set.of(), 3, true, available, 0);
        var huge = PlanningInventory.exactSnapshot(Map.of("ore", BigInteger.ONE.shiftLeft(129)));
        var plan = solve(rules, GraphMode.FULL, huge, Map.of(), Set.of(), 17, true, FULL, 0);
        if (plan == null || !BigInteger.valueOf(27).equals(plan.initialExact().get("ore")))
            throw new AssertionError("Wide stock drift");
        System.out.println("SeriesShipmentTest PASS");
    }
}
