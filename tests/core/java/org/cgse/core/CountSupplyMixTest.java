// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** Costs across feedback conversions, including a short first choice that
 * hides the feedback path. Each optimum below has an independent witness. */
public final class CountSupplyMixTest {
    private static int checks;
    private static final long MEMORY = 128L << 20;

    public static void main(String[] args) {
        for (boolean first : new boolean[]{true, false})
            for (boolean reverse : new boolean[]{true, false})
                for (boolean spread : new boolean[]{true, false}) {
                    feedback(213, 3742, first, reverse, spread);
                    feedback(249, 1_100_000_000_409L, first, reverse, spread);
                }
        parallelOrders(false, false);
        parallelOrders(true, false);
        parallelOrders(true, true);
        unreachableRepresentative();
        cancellation();
        System.out.println("CountSupplyMixTest PASS checks=" + checks);
    }

    private static void feedback(int length, long demand, boolean first, boolean reverse, boolean spread) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        int u = reverse ? 10 : 3, v = reverse ? 3 : 10;
        var fresh = recipe("fresh", "R", 1, "S", v);
        var blend = recipe("blend", "R", 1, "S", u, "A", 1);
        recipes.add(recipe("finish", "G", 1, "R", 1, "Q", 2));
        recipes.add(first ? fresh : blend);
        recipes.add(first ? blend : fresh);
        recipes.add(recipe("base", "S", 7, "P", 1));
        String prev = "R";
        long total = 0;
        for (int i = 0; i < length; i++) {
            String key = "m" + i;
            int opening = spread ? 2 + i % 3 : i == 0 ? 91 : 0;
            if (opening != 0) stock.put(key, (long) opening);
            total += opening;
            recipes.add(recipe("arc" + i, key, 1, prev, 1));
            prev = key;
        }
        recipes.add(recipe("pool", "A", 1, prev, 4));

        // x blends, y direct firings and z returns imply
        // x+y >= demand+z and 4x <= total+z. Each blend beyond total/4
        // therefore requires at least one extra return. An optimal plan
        // advances the opening stock, makes as many cheap blends as it can
        // without a return, then completes the order with direct firings.
        long x = u < v ? total / 4 : 0;
        long price = (u * x + v * (demand - x) + 6) / 7;
        var compiler = new GraphCompiler<>(recipes);
        for (int i = 0; i < 4; i++) {
            long gap = i == 0 ? 0 : i == 1 ? 1 : price / 3;
            stock.put("P", price - gap);
            stock.put("Q", 2 * demand - (i == 3 ? 1 : 0));
            var exact = new HashMap<String, BigInteger>();
            if (gap != 0) exact.put("P", valueOf(gap));
            if (i == 3) exact.put("Q", ONE);
            var budget = budget(new AtomicBoolean());
            var plan = new GraphPlanner<>(compiler).plan("G", demand, stock, true, true, budget);
            check(plan.missingExact().equals(exact) && (exact.isEmpty() ? plan.status().executable() :
                    plan.status().plan() == PlanningStatus.Plan.REFILL),
                    "Expected " + exact + " got " + plan.status() + " " + plan.missingExact() + " " + budget.diagnostics());
            var needed = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "G", demand, plan.seeds());
            var bill = new HashMap<String, BigInteger>();
            for (var item : needed.entrySet()) {
                var shortfall = item.getValue().subtract(valueOf(stock.getOrDefault(item.getKey(), 0L)));
                if (shortfall.signum() > 0) bill.put(item.getKey(), shortfall);
            }
            check(bill.equals(exact), "Physical prefixes do not attain the bound");
            PlanVerifier.verify(plan.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
            check(budget.reservedBytes() == 0, "Unreleased order");
            var silent = budget(new AtomicBoolean());
            var owner = new GraphPlanner<>(compiler).begin("G", demand, stock, true, true, silent).missingPreview(false);
            try {
                while (!owner.step()) {}
                check(exact.isEmpty() ? owner.result().status().executable() : owner.originalProofComplete() &&
                        owner.result().status().proof() == PlanningStatus.Proof.INFEASIBLE, "Preview changed feasibility");
            } finally {
                owner.close();
            }
            check(silent.reservedBytes() == 0, "Non-preview owner leaked");
        }
    }

    private static void parallelOrders(boolean batches, boolean remainder) {
        // Many small components share the same precursor supplier. No
        // component by itself is large and no single price proves a
        // deficit. The outer selection can also skip every loop.
        for (boolean raw : new boolean[]{false, true}) {
            var recipes = new ArrayList<GraphRecipe<String>>();
            var ingredients = new ArrayList<GraphRecipe.Slot<String>>();
            var stock = new LinkedHashMap<String, Long>();
            int demand = 1421;
            long cost = 0;
            for (int part = 0; part < 10; part++) {
                var id = Integer.toString(part);
                String key = "R" + id, aux = "A" + id, resource = raw ? "P" : "S";
                int u = part + 1, v = 9 + part;
                int lot = batches ? 2 + part % 3 : 1;
                ingredients.add(new GraphRecipe.Slot<>(key, 1));
                recipes.add(recipe("fresh" + id, key, 1, resource, v));
                recipes.add(recipe("mix" + id, key, 1, aux, 1, resource, u));
                int total = 0;
                String prev = key;
                for (int i = 0; i < 22; i++) {
                    String intermediate = "slot" + id + "_" + i;
                    int amount = 2 + (part + i) % 3;
                    if (batches && !remainder && i == 21) amount += (4 - (total + amount) % 4) % 4;
                    total += amount;
                    stock.put(intermediate, (long) amount);
                    recipes.add(recipe("arc" + id + "_" + i, intermediate, 1, prev, 1));
                    prev = intermediate;
                }
                recipes.add(recipe("recycle" + id, aux, lot, prev, 4));
                // After using the opening lots, topping up one partial
                // lot may be cheaper. Any later lot consumes four units
                // to return at most four, so it cannot lower the bill.
                int blends = lot * (total / 4);
                int extra = 4 - total % 4;
                cost += Math.min(u * blends + v * (demand - blends),
                        u * (blends + lot) + v * (demand + extra - blends - lot));
            }
            if (!raw) recipes.add(recipe("supply", "S", 11, "P", 1));
            recipes.add(new GraphRecipe<>("finish", "finish", ingredients, Map.of("G", 1L)));
            long minimum = raw ? cost : (cost + 10) / 11;
            for (int order = 0; order < 3; order++) {
                var compiler = new GraphCompiler<>(recipes);
                for (int gap : new int[]{0, 1}) {
                    stock.put("P", minimum - gap);
                    var budget = budget(new AtomicBoolean());
                    var plan = new GraphPlanner<>(compiler).plan("G", demand, stock, false, true, budget);
                    check(gap == 0 ? plan.status().executable() : plan.status().plan() == PlanningStatus.Plan.REFILL &&
                            plan.missingExact().equals(Map.of("P", ONE)), "Parallel component bill " + plan.missingExact());
                    var initial = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "G", demand, plan.seeds());
                    check(valueOf(minimum).equals(initial.get("P")), "Joint price was not attained");
                    PlanVerifier.verify(plan.fundedForVerification());
                    PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
                    check(budget.reservedBytes() == 0, "Parallel components retained a count model");
                }
                Collections.shuffle(recipes, new Random(0x77148L + order));
            }
        }
    }

    /** The aggregate floor may assign all runs to a producer needing
     * a missing read arc. A bad split must not suppress the original model. */
    private static void unreachableRepresentative() {
        var bad = new GraphRecipe<>("unseeded", "unseeded", List.of(
                new GraphRecipe.Slot<>("ore", 1), new GraphRecipe.Slot<>("K", 1)), Map.of("R", 1L, "K", 1L));
        var compiler = new GraphCompiler<>(List.of(recipe("finish", "G", 1, "R", 1), bad,
                recipe("fresh", "R", 1, "ore", 1)));
        var stock = Map.of("ore", 27L);
        var budget = budget(new AtomicBoolean());
        try (var model = RecipeCountModel.forProofs(compiler, "G", 27, stock, Map.of(),
                     Set.of(), Set.of(), true, budget);
             var bounds = new CountSupplyBounds(model.recipes.size(), model.constraints, budget);
             var search = new CountCyclicStockSearch<>(compiler, "G", 27, stock, Set.of(),
                     Map.of(), Set.of(), true, true, budget, System.nanoTime())) {
            while (!bounds.step()) {}
            int representative = model.recipes.indexOf(bad);
            check(representative >= 0 && bounds.proposal(representative).equals(valueOf(27)),
                    "Fixture did not start on the unseeded equivalent producer");
            search.startAtFloors(model.recipes, bounds);
            while (!search.step()) {}
            var result = search.result();
            check(result != null && result.status().executable() && !result.patternTimesExact().containsKey("unseeded"),
                    "Original projection could not recover from rejected split");
            PlanVerifier.verify(result);
            PlanVerifier.verifyRuntimeInventory(result);
        }
        check(budget.reservedBytes() == 0, "Leaked after restart");
    }

    private static void cancellation() {
        // A path that crosses multiple propagation slices. Interrupt the
        // lower bound at different points and release every partial index.
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate(), 2, ONE), valueOf(-245)));
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE, 159, ONE.negate()), ZERO));
        for (int i = 159; i > 2; i--)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE, i - 1, ONE.negate()), ONE));
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, TWO), ZERO));
        boolean finished = false;
        for (int n = 0; !finished && n < 128; n++) {
            var stop = new AtomicBoolean();
            var budget = budget(stop);
            try (var bounds = new CountSupplyBounds(160, rows, budget)) {
                for (int i = 0; i < n && !finished; i++) finished = bounds.step();
                if (finished) check(bounds.blocked() && bounds.shortage(rows.size() - 1).equals(valueOf(333)),
                        "Shared cost omitted or counted twice");
                else {
                    stop.set(true);
                    try {
                        while (!bounds.step()) {}
                        throw new AssertionError("Lost cancellation");
                    } catch (CancellationException expected) {}
                }
            }
            check(budget.reservedBytes() == 0, "Partial supply path retained");
        }
        check(finished, "Failed to converge");
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, MEMORY, stop::get, System::nanoTime);
    }

    private static GraphRecipe<String> recipe(String name, String output, int n, Object... inputs) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < inputs.length; i += 2)
            slots.add(new GraphRecipe.Slot<>((String) inputs[i], (int) inputs[i + 1]));
        return new GraphRecipe<>(name, name, slots, Map.of(output, (long) n));
    }

    private static void check(boolean condition, String why) {
        if (!condition) throw new AssertionError(why);
        checks++;
    }
}
