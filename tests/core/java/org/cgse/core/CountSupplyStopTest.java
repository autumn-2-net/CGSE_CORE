// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A paid original-stock proof and a physical bill can mature in distinct ticks. */
public final class CountSupplyStopTest {
    private enum Stop { WORK, MEMORY, FAULT }
    private record Order(List<GraphRecipe<String>> recipes, int amount, Map<String, Long> stock,
                         boolean preserve, long budget) {}
    private record Event(boolean proved, Map<String, BigInteger> bill) {}

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static Order ring(boolean coupled, boolean second) {
        int n = coupled ? 12 : 217;
        int amount = coupled ? 7 : 9;
        List<GraphRecipe<String>> recipes = new ArrayList<>();
        if (coupled) {
            recipes.add(recipe("red", Map.of("m0", 1L, "a", 3L, "b", 1L), Map.of("m1", 1L)));
            recipes.add(recipe("blue", Map.of("m0", 1L, "a", 1L, "b", 3L), Map.of("m1", 1L)));
        } else {
            recipes.add(recipe("begin", Map.of("m0", 1L, "fuel", 1L, "b", 2L), Map.of("m1", 1L)));
            if (second) recipes.add(recipe("second", Map.of("m0", 1L, "fuel", 2L, "b", 2L), Map.of("m1", 1L)));
        }
        for (int i = 1; i < n; i++)
            recipes.add(recipe("arc" + i, Map.of("m" + i, 1L), Map.of("m" + (i + 1), 1L)));
        recipes.add(recipe("end", Map.of("m" + n, 1L), Map.of("m0", 1L, "G", 1L)));
        Map<String, Long> stock = coupled ? Map.of("m0", 1L, "a", 13L, "b", 14L)
                : Map.of("m0", 1L, "fuel", 7L, "b", 18L);
        return new Order(recipes, amount, stock, true, 60_000_000);
    }

    private static Order split(boolean alternatives) {
        var recipes = alternatives ? List.of(
                recipe("cycle", Map.of("S", 1L, "L", 1L), Map.of("A", 1L, "S", 1L)),
                recipe("ordinary", Map.of("Q", 1L), Map.of("A", 1L)),
                recipe("alternate", Map.of("Z", 1L), Map.of("A", 1L)),
                recipe("finish", Map.of("A", 1L, "R", 3L), Map.of("G", 1L))) :
                List.of(recipe("finish", Map.of("R", 3L), Map.of("G", 1L)));
        var stock = alternatives ? Map.of("S", 1L, "G", 1L, "R", 1L) : Map.of("R", 1L);
        return new Order(recipes, 2, stock, false, 2_000_000);
    }

    private static void replay(Order order, GraphPlan<String> p) {
        if (p.status().executable() || p.amount() != order.amount() || !p.target().equals("G"))
            throw new AssertionError("original stock cannot fund this order");
        var required = PlanVerifier.initialExact(p.steps(), p.recipes(), "G", p.amount(), p.seeds());
        var actual = new HashMap<String, BigInteger>();
        required.forEach((k, v) -> {
            var missing = v.subtract(BigInteger.valueOf(order.stock().getOrDefault(k, 0L)));
            if (missing.signum() > 0) actual.put(k, missing);
        });
        if (actual.isEmpty() || !actual.equals(p.missingExact()) || actual.containsKey("G"))
            throw new AssertionError("unpaid prefix " + actual + " vs " + p.missingExact());
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
    }

    private static void terminal(Order order, GraphPlan<String> p) {
        // Every forced finish costs three R even with a G in stock.
        // The long ring consumes at least one fuel per turn. The short
        // ring consumes 4 * 7 units from a combined stock of 27.
        if (!order.preserve()) {
            if (p.missing().getOrDefault("R", 0L) != 5) throw new AssertionError("wrong production deficit");
        } else if (order.stock().containsKey("fuel")) {
            if (!p.missing().equals(Map.of("fuel", 2L))) throw new AssertionError("unnecessary cycle token");
        } else if (!p.missing().equals(Map.of("b", 1L))) {
            // Three red and four blue cost exactly 13 a and 15 b.
            throw new AssertionError("wrong coupled bill " + p.missing());
        }
    }

    private static boolean keeps(GraphPlan<String> paid, GraphPlan<String> next) {
        if (PlanRetention.sameWitness(paid, next)) return true;
        for (var e : next.missingExact().entrySet())
            if (e.getValue().compareTo(paid.missingExact().getOrDefault(e.getKey(), BigInteger.ZERO)) > 0) return false;
        for (var e : next.initialExact().entrySet())
            if (e.getValue().compareTo(paid.initialExact().getOrDefault(e.getKey(), BigInteger.ZERO)) > 0) return false;
        for (var e : next.seeds().entrySet())
            if (e.getValue() > paid.seeds().getOrDefault(e.getKey(), 0L)) return false;
        return true;
    }

    private static Set<Event> run(Order order, Event at, Stop stop) {
        var fault = new java.util.concurrent.atomic.AtomicBoolean();
        var b = new PlanningBudget(stop == Stop.FAULT ? 60_000 : 0, order.budget(), order.budget(),
                order.preserve() ? order.budget() : 8192, (order.preserve() ? 128L : 64L) << 20, () -> false, () -> {
                    if (fault.compareAndSet(true, false)) throw new IllegalStateException("post-certificate clock");
                    return 1L;
                });
        var owner = new GraphPlanningWork<>(new GraphCompiler<>(order.recipes()), "G", order.amount(),
                order.stock(), order.preserve(), true, b);
        var events = new LinkedHashSet<Event>();
        try {
            boolean proved = false;
            long revision = -1;
            while (!owner.step()) {
                var view = owner.latest();
                if (proved && !owner.originalProofComplete()) throw new AssertionError("lost stock proof");
                proved = owner.originalProofComplete();
                var p = view.plan();
                if (p != null && revision != view.revision()) {
                    replay(order, p);
                    for (var option : p.alternatives()) replay(order, option);
                    if (!proved && !p.status().conditionalPreview()) throw new AssertionError("unproved shortage");
                }
                revision = view.revision();
                if (!proved && p == null) continue;
                var event = new Event(proved, p == null ? Map.of() : p.missingExact());
                events.add(event);
                if (!event.equals(at)) continue;
                GraphPlan<String> answer;
                if (stop == Stop.FAULT) {
                    fault.set(true);
                    while (!owner.step()) {}
                    answer = owner.result();
                } else {
                    long before = b.nodes();
                    answer = owner.limited(new PlanningBudget.Exhausted(stop == Stop.WORK ?
                            PlanningStatus.Stop.SEARCH_LIMIT : PlanningStatus.Stop.MEMORY_LIMIT));
                    if (b.nodes() != before) throw new AssertionError("worked after interruption");
                }
                if (answer.status().executable() || proved && !owner.originalProofComplete())
                    throw new AssertionError("lost inventory proof " + stop);
                if (answer.missingExact().isEmpty()) {
                    if (p != null || answer.status().proof() != PlanningStatus.Proof.INFEASIBLE)
                        throw new AssertionError("proof or bill lost " + stop);
                } else {
                    replay(order, answer);
                    if (!owner.originalProofComplete() && !answer.status().conditionalPreview())
                        throw new AssertionError("overstated interruption");
                    // Settlement may already own a better primary. The old
                    // word or a componentwise improvement must still be paid.
                    for (var option : answer.alternatives()) replay(order, option);
                    if (p != null && !keeps(p, answer) && answer.alternatives().stream().noneMatch(o -> keeps(p, o)))
                        throw new AssertionError("lost the accepted payment " + event + " after " + stop);
                }
                return events;
            }
            if (at != null || !owner.originalProofComplete()) throw new AssertionError("missing proof or event " + at);
            var answer = owner.result();
            replay(order, answer);
            terminal(order, answer);
            System.out.println(order.recipes().size() + " recipes " + events + " work=" + b.searchWork());
            return events;
        } finally {
            owner.close();
            if (b.reservedBytes() != 0) throw new AssertionError("retained after stop");
        }
    }

    public static void main(String[] args) {
        for (var order : List.of(split(false), split(true), ring(true, false), ring(false, false), ring(false, true))) {
            var events = run(order, null, null);
            if (events.isEmpty()) throw new AssertionError("no incremental handoff");
            for (var event : events) {
                run(order, event, Stop.WORK);
                run(order, event, Stop.MEMORY);
                if (!order.preserve() && event.proved()) run(order, event, Stop.FAULT);
            }
        }
    }
}
