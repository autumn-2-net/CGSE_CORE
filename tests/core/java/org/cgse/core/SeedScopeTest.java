// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Explicit terminal minima do not cap borrowed catalysts. A producer
 * can also change a resource from a net loan to a net consumable. */
public final class SeedScopeTest {
    private static GraphRecipe<String> pure(String id, long a, boolean x) {
        var in = new ArrayList<GraphRecipe.Slot<String>>();
        in.add(new GraphRecipe.Slot<>("A", a));
        if (x) in.add(new GraphRecipe.Slot<>("X", 1));
        return new GraphRecipe<>(id, id, in, x ? Map.of("A", a, "X", 1L, "T", 1L) : Map.of("A", a, "T", 1L));
    }

    private static GraphPlan<String> optimize(List<GraphRecipe<String>> catalog, GraphPlan<String> original,
            Map<String, Long> stock, Map<String, Long> reserve, boolean flexible, int maximum) {
        return optimize(catalog, original, stock, reserve, flexible, maximum, true, Set.of(), p -> {});
    }

    private static GraphPlan<String> optimize(List<GraphRecipe<String>> catalog, GraphPlan<String> original,
            Map<String, Long> stock, Map<String, Long> reserve, boolean flexible, int maximum, boolean force,
            Set<String> external, java.util.function.Consumer<GraphPlan<String>> audit) {
        var b = new PlanningBudget(0, 2_000_000, () -> false);
        PlanVerifier.verify(original.fundedForVerification());
        try (var probe = new SeedOptimization<>(
                     new GraphCompiler<>(catalog), original, stock, reserve, external, Set.of(), force, b, flexible)) {
            probe.publishTo(p -> {
                PlanVerifier.verify(p.fundedForVerification());
                audit.accept(p);
                var bound = p.seedOptimality();
                if (bound != null
                        && (bound.lowerTypeBound() > maximum || bound.cardinalityProven() && bound.types() > maximum))
                    throw new AssertionError("Invalid early bound " + bound);
            });
            while (!probe.step()) {
            }
            var plan = probe.result();
            PlanVerifier.verify(plan.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
            return plan;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
        }
    }

    private static void cheaperType(boolean flexible, long cap, boolean reverse) {
        var both = pure("both", 1, true);
        var only = pure("only", cap, false);
        var stock = Map.of("A", 1L);
        var p = new GraphPlan<>("T", 1, true, new PlanStep.Batch("both", 1), Map.of("both", both), both.inputs(),
                both.inputs(), Map.of("X", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        // No X is required if we borrow cap-1 more A. All A are returned.
        var plan = optimize(reverse ? List.of(only, both) : List.of(both, only), p, stock, stock, flexible, 1);
        var cert = plan.seedOptimality();
        if (!plan.seeds().equals(Map.of("A", cap)) || !plan.missing().equals(Map.of("A", cap - 1)) || cert == null
                || !cert.cardinalityProven() || !cert.quantitiesParetoProven())
            throw new AssertionError("A minimum became a cap");
    }

    private static void cheaperAmount() {
        var pair = pure("pair", 2, false);
        var stock = Map.of("A", 2L);
        var p = new GraphPlan<>("T", 1, true, new PlanStep.Batch("pair", 1), Map.of("pair", pair), stock, stock,
                Map.of(), GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
        var plan = optimize(List.of(pair, pure("single", 1, false)), p, stock, Map.of("A", 1L), false, 1);
        if (!plan.feasible() || !plan.seeds().equals(Map.of("A", 1L))
                || !plan.seedOptimality().quantitiesParetoProven())
            throw new AssertionError("Fixed type trial");
    }

    private static void consumable(boolean supplied) {
        var prep = new GraphRecipe<>("prep", "prep", List.of(new GraphRecipe.Slot<>("T", 2)), Map.of("A", 1L));
        var fire = new GraphRecipe<>("fire", "fire",
                List.of(new GraphRecipe.Slot<>("T", 1), new GraphRecipe.Slot<>("A", 1)), Map.of("T", 5L));
        var stock = supplied ? Map.of("T", 3L, "A", 1L) : Map.of("T", 3L);
        var loan = Map.of("T", 3L);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("prep", 1), new PlanStep.Batch("fire", 1)));
        var p = new GraphPlan<>("T", 2, true, word, Map.of("prep", prep, "fire", fire), loan, loan, Map.of(),
                GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
        // With A in stock, fire alone leaves at least 3 T after delivery
        // and can replenish A. Without A, 2 T still cannot start both.
        var plan = optimize(List.of(prep, fire), p, stock, Map.of(), false, 1);
        var bound = plan.seedOptimality();
        if (!plan.feasible() || bound == null || !bound.cardinalityProven() || !bound.quantitiesParetoProven()
                || !plan.seeds().equals(Map.of("T", supplied ? 1L : 3L)))
            throw new AssertionError("Changed debit domain");
    }

    private static GraphRecipe<String> row(String id, Map<String, Long> in, Map<String, Long> out) {
        var slots = in.entrySet()
                            .stream()
                            .sorted(Map.Entry.comparingByKey())
                            .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue()))
                            .toList();
        return new GraphRecipe<>(id, id, slots, out);
    }

    private static GraphPlan<String> before(GraphRecipe<String> r, long amount, Map<String, Long> initial,
            Map<String, Long> seeds, Map<String, Long> missing) {
        return new GraphPlan<>("T", amount, true, new PlanStep.Batch(r.id(), 1), Map.of(r.id(), r), initial, seeds,
                missing,
                missing.isEmpty() ? GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL : GraphPlan.Result.MISSING_INPUT, 0,
                0);
    }

    private static void paidDebit(boolean excess) {
        var main = row("old", Map.of("A", 1L, "X", 1L), Map.of("X", 1L, "T", 1L));
        var one = Map.of("A", 1L);
        var sub = excess ? row("cycle", Map.of("A", 6L), Map.of("A", 5L, "T", 1L)) : row("debit", one, Map.of("T", 1L));
        var start = Map.of("A", 2L, "X", 1L);
        var p = before(main, 1, start, main.inputs(), excess ? main.inputs() : start);
        // One paid A can be consumed; the other A is mandatory. Borrowing
        // four more on the fixed invoice would require declaring a loan.
        var plan = optimize(List.of(main, sub), p, excess ? one : Map.of(), one, false, excess ? 2 : 1);
        if (!excess && (!plan.seeds().equals(one) || !plan.missing().equals(Map.of("A", 2L))))
            throw new AssertionError("Lost prepaid unit");
        if (excess
                && (!plan.seeds().equals(Map.of("A", 5L)) || !plan.initial().equals(Map.of("A", 6L))
                        || !plan.missing().equals(Map.of("A", 5L))))
            throw new AssertionError("Bridge financing must be returned, not spent");
    }

    private static void partialCredit(boolean force, boolean quantity) {
        var extra = Map.of("T", 1L, "X", 1L);
        var main = quantity ? row("old", Map.of("T", 2L, "U", 1L), Map.of("T", 4L))
                            : row("old", Map.of("T", 1L, "U", 1L, "X", 1L), Map.of("T", force ? 3L : 2L, "X", 1L));
        var sub = row("grow", Map.of("T", 1L, "U", 1L), Map.of("T", 2L));
        var stock = force ? Map.of("T", 2L, "U", 1L, "X", 1L) : Map.of("U", 1L);
        var p = before(main, 2, force ? main.inputs() : Map.of("T", 2L, "U", 1L, "X", 1L),
                quantity ? Map.of("T", 2L) : extra, force ? Map.of() : Map.of("T", 2L, "X", 1L));
        // The second T is for delivery, not the turnover prefix. One
        // real push produces both required outputs, with positive net.
        var plan = optimize(List.of(main, sub), p, stock, Map.of(), false, 1, force, Set.of(), trial -> {
            if (trial.seeds().getOrDefault("T", 0L) > 1 && trial.seedOptimality() != null
                    && trial.seedOptimality().quantitiesParetoProven())
                throw new AssertionError("False Pareto bound");
        });
        if (!plan.seeds().equals(Map.of("T", 1L)) || plan.initial().get("T") != 2L
                || !plan.patternTimesExact().equals(Map.of("grow", BigInteger.ONE)) || force != plan.feasible())
            throw new AssertionError("Overstated required target gain");
    }

    private static void removedCoordinate() {
        var both = row("both", Map.of("A", 2L, "B", 1L), Map.of("A", 2L, "B", 1L, "T", 1L));
        var single = pure("single", 1, false);
        var other = row("other", Map.of("B", 1L, "U", 1L), Map.of("T", 1L));
        var p = before(both, 1, both.inputs(), new TreeMap<>(both.inputs()), Map.of());
        var minimum = Map.of("A", 1L);
        var plan = optimize(List.of(both, single, other), p, both.inputs(), minimum, false, 1);
        if (!plan.seeds().equals(minimum) || !plan.seedOptimality().cardinalityProven())
            throw new AssertionError("Removed a different coordinate");
    }

    private static void externalTarget() {
        var cost = pure("old", 1, false);
        var other = row("other", Map.of("U", 1L), Map.of("T", 1L));
        var p = before(cost, 1, cost.inputs(), cost.inputs(), Map.of());
        var plan = optimize(
                List.of(cost, other), p, Map.of("A", 1L, "U", 1L), Map.of(), false, 0, true, Set.of("T"), x -> {});
        if (!plan.seeds().isEmpty() || !plan.patternTimesExact().containsKey("other"))
            throw new AssertionError("Virtual raw supply erased production");
    }

    private static void roleSwitch() {
        var cost = pure("old", 1, false);
        var other = row("other", Map.of("A", 1L), Map.of("T", 1L));
        var p = before(cost, 1, cost.inputs(), cost.inputs(), Map.of());
        var plan = optimize(List.of(cost, other), p, cost.inputs(), Map.of(), false, 0);
        if (!plan.seeds().isEmpty()) throw new AssertionError("Net debit blocked by rejected loan");
    }

    private static void independent() {
        var old = row("old", Map.of("X", 1L, "Y", 1L), Map.of("X", 1L, "Y", 1L, "T", 1L));
        var other = row("other", Map.of("A", 1L, "B", 1L), Map.of("A", 1L, "B", 1L, "T", 1L));
        var extra = row("bad", Map.of("A", 1L, "U", 1L), Map.of("T", 1L));
        var p = before(old, 1, old.inputs(), old.inputs(), Map.of());
        var plan =
                optimize(List.of(old, other, extra), p, Map.of("X", 1L, "Y", 1L, "A", 1L, "B", 1L), Map.of(), false, 2);
        if (!plan.seedOptimality().quantitiesParetoProven()) throw new AssertionError("Mixed proof scopes");
    }

    private static void offRouteDebit() {
        var cost = pure("old", 1, false);
        var off = row("sink", Map.of("A", 1L), Map.of("W", 1L));
        var p = before(cost, 1, cost.inputs(), cost.inputs(), Map.of());
        // old; sink has net -1 A, produces T and needs no retained A.
        // Dropping the sink is safe for reachability but not for inferring
        // that every possible word must return all its starting A.
        var plan = optimize(List.of(cost, off), p, cost.inputs(), Map.of(), false, 0);
        if (!plan.seeds().isEmpty() && plan.seedOptimality().quantitiesParetoProven())
            throw new AssertionError("Mistook an off-route debit for a loan");
    }

    private static void physicalSources(boolean reusableFirst) {
        var old = row("old", Map.of("X", 1L), Map.of("X", 1L, "T", 1L));
        var consume = row("consume", Map.of("A", 1L), Map.of("T", 1L));
        var reuse = new GraphRecipe<>(
                "reuse", "reuse", List.of(new GraphRecipe.Slot<>("A", 1L, 0, true, true)), Map.of("A", 1L, "T", 1L));
        var p = before(old, 1, old.inputs(), old.inputs(), old.inputs());
        var catalog = reusableFirst ? List.of(reuse, consume, old) : List.of(old, consume, reuse);
        var plan = optimize(catalog, p, Map.of(), Map.of(), true, 0);
        if (!plan.seeds().isEmpty() || !plan.missing().equals(Map.of("A", 1L))
                || !plan.patternTimesExact().containsKey("consume"))
            throw new AssertionError("Logical return hid a purchasable material");
    }

    private static void buyAndRetain() {
        var old = row("old", Map.of("X", 1L), Map.of("X", 1L, "T", 1L));
        var other = row("other", Map.of("A", 1L), Map.of("T", 1L));
        var held = Map.of("A", 1L);
        var both = Map.of("X", 1L, "A", 1L);
        var p = before(old, 1, both, both, Map.of("X", 1L));
        var plan = optimize(List.of(old, other), p, held, held, true, 1);
        if (!plan.seeds().equals(held) || !plan.missing().equals(held) || plan.initial().get("A") != 2L)
            throw new AssertionError("Buying a new unit must leave the explicit minimum");
    }

    private static void externalFeed(boolean input) {
        var old = pure("old", 1, false);
        var other = input ? row("feed", Map.of("T", 3L, "U", 1L), Map.of("T", 4L))
                          : row("feed", Map.of("U", 1L), Map.of("T", 1L));
        var waste = row("side", Map.of("T", 1L), Map.of("W", 1L));
        var p = before(old, 1, old.inputs(), old.inputs(), Map.of());
        var plan = optimize(List.of(old, other, waste), p, Map.of("A", 1L, "U", 1L), Map.of(), false, 0, true,
                Set.of("T"), x -> {});
        if (!plan.seeds().isEmpty() || !plan.patternTimesExact().equals(Map.of("feed", BigInteger.ONE))
                || plan.initial().getOrDefault("T", 0L) != (input ? 3 : 0) || !plan.feasible())
            throw new AssertionError("External input and forced output are independent");
    }

    private static void grossShort() {
        // There is enough T in stock for delivery. The second recipe
        // still cannot satisfy the physical production obligation.
        var old = row("old", Map.of("X", 1L, "U", 1L, "T", 1L), Map.of("X", 1L, "T", 4L));
        var other = row("short", Map.of("T", 1L, "U", 1L), Map.of("T", 2L));
        var both = Map.of("X", 1L, "T", 1L);
        var p = before(old, 3, old.inputs(), both, Map.of());
        var plan = optimize(
                List.of(old, other), p, Map.of("T", 4L, "X", 1L, "U", 1L), Map.of(), false, 2, true, Set.of(), x -> {
                    if (x.patternTimesExact().containsKey("short")) throw new AssertionError("Credited unmade units");
                });
        if (!plan.seeds().equals(both)) throw new AssertionError("Partial gain");
    }

    private static void cachedDebit(int mode, boolean exclude) {
        var old = pure("old", 1, false);
        var off = row("side", Map.of("A", 1L), Map.of("Q", 1L));
        var p = before(old, 1, old.inputs(), old.inputs(), Map.of());
        var compiler = new GraphCompiler<>(List.of(old, off));
        var b = new PlanningBudget(0, 2_000_000, () -> false);
        if (mode == 1 && LargeSourceSelectionTest.prepareIndex(compiler, b) == null)
            throw new AssertionError("Missing consumer index");
        if (mode == 2) {
            try (var builder = new GraphCatalogIndex.Builder<>(compiler.catalog(), b)) {
                for (int i = 0; i < compiler.catalog().size(); i++) builder.add(compiler.catalog().get(i), i);
                while (!builder.step()) {
                }
                if (builder.result() == null) throw new AssertionError("Missing catalog index");
                compiler.rememberCatalogIndex(builder.result());
            }
        }
        try (var search = new SeedOptimization<>(compiler, p, old.inputs(), Map.of(), Set.of(),
                     exclude ? Set.of("side") : Set.of(), true, b, false)) {
            while (!search.step()) {
            }
            var result = search.result();
            PlanVerifier.verify(result);
            var proof = result.seedOptimality();
            if (proof == null || proof.cardinalityProven() != exclude || proof.quantitiesParetoProven() != exclude)
                throw new AssertionError("Debit coverage " + mode + " excluded=" + exclude + " " + proof);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked debit index");
        }
    }

    private static void grossAlternative(boolean feed, boolean reverse) {
        var old = row("old", Map.of("X", 1L), Map.of("X", 1L, "T", 2L));
        var shortRow = row("short", Map.of("U", 1L), Map.of("T", 1L));
        var two = row("double", Map.of("V", 1L), Map.of("T", 2L));
        var both = row("both", Map.of("U", 1L, "T", 1L), Map.of("T", 2L));
        var rows = new ArrayList<>(reverse ? List.of(old, two, shortRow) : List.of(old, shortRow, two));
        if (feed) rows.add(both);
        var stock = new TreeMap<>(Map.of("X", 1L, "U", 1L, "V", 1L));
        if (feed) stock.put("T", 1L);
        var held = feed ? Map.<String, Long>of() : Map.of("T", 1L);
        var p = before(old, feed ? 2 : 1, old.inputs(), feed ? old.inputs() : Map.of("X", 1L, "T", 1L), Map.of());
        var plan = optimize(rows, p, stock, held, false, held.size());
        if (!plan.seeds().equals(held) || !plan.patternTimesExact().equals(Map.of("double", BigInteger.ONE)))
            throw new AssertionError("A short route hid physical production");
    }

    private static void purchasedReserve() {
        var old = row("old", Map.of("X", 1L), Map.of("X", 1L, "T", 1L));
        var alt = row("alt", Map.of("A", 1L), Map.of("T", 1L));
        var held = Map.of("A", 1L);
        var initial = Map.of("A", 1L, "X", 1L);
        var p = before(old, 1, initial, initial, initial);
        var plan = optimize(List.of(old, alt), p, Map.of(), held, true, 1);
        if (!plan.seeds().equals(held) || !plan.missing().equals(Map.of("A", 2L)))
            throw new AssertionError("Buying and retaining one material");
    }

    private static void externalReserve(boolean input, boolean reverse) {
        var old = row("old", Map.of("X", 1L), Map.of("X", 1L, "T", 2L));
        var other = row("other", input ? Map.of("V", 1L, "T", 1L) : Map.of("V", 1L), Map.of("T", input ? 2L : 1L));
        var flat = row("flat", Map.of("T", 2L, "U", 1L), Map.of("T", 2L));
        var rows = input ? (reverse ? List.of(old, other, flat) : List.of(old, flat, other)) : List.of(old, other);
        var stock = Map.of("X", 1L, "U", 1L, "V", 1L);
        var held = input ? Map.<String, Long>of() : Map.of("T", 1L);
        var p = before(old, input ? 2 : 1, old.inputs(), input ? old.inputs() : Map.of("X", 1L, "T", 1L), Map.of());
        var plan = optimize(rows, p, stock, held, false, held.size(), true, Set.of("T"), x -> {});
        if (!plan.seeds().equals(held) || !plan.patternTimesExact().equals(Map.of("other", BigInteger.ONE))
                || !plan.missing().isEmpty())
            throw new AssertionError("External stock can pay the reserve but cannot replace production");
    }

    private static void purchasedLoan() {
        var reuse = new GraphRecipe<>(
                "reuse", "reuse", List.of(new GraphRecipe.Slot<>("A", 1L, 0, true, true)), Map.of("A", 1L, "T", 1L));
        var spend = row("spend", Map.of("A", 1L), Map.of("T", 1L));
        var p = before(reuse, 1, reuse.inputs(), reuse.inputs(), reuse.inputs());
        var plan = optimize(List.of(reuse, spend), p, Map.of(), Map.of(), true, 0);
        if (!plan.seeds().isEmpty() || !plan.patternTimesExact().containsKey("spend"))
            throw new AssertionError("The old reusable source masked a paid alternative");
    }

    public static void main(String[] args) {
        String selection = args.length == 0 ? "tacspxmbrdegiouwzfhklqynvj" : args[0];
        if (selection.contains("p")) paidDebit(false);
        if (selection.contains("x")) paidDebit(true);
        if (selection.contains("m")) partialCredit(true, false);
        if (selection.contains("b")) partialCredit(true, true);
        if (selection.contains("r")) partialCredit(false, false);
        if (selection.contains("d")) removedCoordinate();
        if (selection.contains("e")) externalTarget();
        if (selection.contains("g")) roleSwitch();
        if (selection.contains("i")) independent();
        if (selection.contains("o")) offRouteDebit();
        if (selection.contains("u")) physicalSources(false);
        if (selection.contains("w")) physicalSources(true);
        if (selection.contains("z")) buyAndRetain();
        if (selection.contains("q"))
            for (boolean reverse : List.of(false, true)) grossAlternative(true, reverse);
        if (selection.contains("y"))
            for (boolean reverse : List.of(false, true)) grossAlternative(false, reverse);
        if (selection.contains("n")) purchasedReserve();
        if (selection.contains("v")) {
            externalReserve(false, false);
            externalReserve(true, false);
            externalReserve(true, true);
        }
        if (selection.contains("j")) purchasedLoan();
        if (selection.contains("f")) externalFeed(false);
        if (selection.contains("h")) externalFeed(true);
        if (selection.contains("k")) grossShort();
        if (selection.contains("l"))
            for (int i = 0; i < 3; i++) {
                cachedDebit(i, false);
                cachedDebit(i, true);
            }
        if (selection.contains("t"))
            for (long q : new long[] {2, 19, Long.MAX_VALUE}) {
                cheaperType(false, q, false);
                cheaperType(true, q, true);
            }
        if (selection.contains("a")) cheaperAmount();
        if (selection.contains("c")) consumable(true);
        if (selection.contains("s")) consumable(false);
    }
}
