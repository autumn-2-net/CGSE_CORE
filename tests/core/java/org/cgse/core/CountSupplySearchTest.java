// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** A token goes around the ring once per delivery. Its initial home is
 * needed at every restart and can never be purchased as a raw material. */
public final class CountSupplySearchTest {
    private static final long WORK = 60_000_000, MEMORY = 128L << 20;
    private static int checks;

    public static void main(String[] args) throws Exception {
        for (boolean reversed : List.of(false, true)) for (int amount : List.of(1, 7))
            for (String mode : List.of("required", "upstream", "alias", "external", "returned"))
                activationDebit(mode, reversed, amount);
        for (int n : new int[]{4, 217}) for (boolean preserve : new boolean[]{false, true}) {
            var recipes = loop(n);
            Collections.shuffle(recipes, new Random(4947 + n));
            var compiler = new GraphCompiler<>(recipes);
            for (int supplied : new int[]{7, 9, 8, 7}) {
                // A complete independent witness is the nine turns around
                // the directed ring, after adding exactly the missing fuel.
                var stock = Map.of("m0", 1L, "fuel", (long) supplied, "b", 18L);
                var expected = supplied == 9 ? Map.of() : Map.of("fuel", valueOf(9 - supplied));
                var plan = solve(compiler, stock, preserve, Set.of(), 9, supplied != 9);
                check(plan != null && plan.missingExact().equals(expected), "Fuel accounting " + n + " " + expected);
                if (n > 100) {
                    var budget = budget(MEMORY, new AtomicBoolean());
                    var request = new GraphPlanner<>(compiler).plan("G", 9, stock, preserve, true, budget);
                    check(request.missingExact().equals(expected) &&
                            (request.status().executable() || request.status().plan() == PlanningStatus.Plan.REFILL), "Public preview");
                    verify(request, stock, Set.of());
                    check(budget.reservedBytes() == 0, "Public owner leaked memory");
                }
            }
            var pair = Map.of("m0", 1L, "fuel", 8L, "b", 15L);
            var both = solve(compiler, pair, preserve, Set.of(), 9, true);
            check(both != null && both.missingExact().equals(Map.of("fuel", ONE, "b", valueOf(3))), "Two shortages");
            var one = solve(compiler, pair, preserve, Set.of("b"), 9, true);
            check(one != null && one.missingExact().equals(Map.of("fuel", ONE)), "External source charged");
            var cold = solve(compiler, Map.of("fuel", 12L, "b", 24L), preserve, Set.of(), 9, false);
            check(cold == null, "Imported a cycle token");
        }
        blended();
        coProductConversion();
        coupledShortages();
        limits();
        System.out.println("CountSupplySearchTest PASS checks=" + checks);
    }

    private static void coupledShortages() throws Exception {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 2; i++) {
            for (int cost : new int[]{1, 5}) {
                var in = new LinkedHashMap<>(Map.of("tool" + i, 2L, "ore" + i, (long) cost));
                if (i > 0) in.put("m0", 1L);
                recipes.add(recipe("enter" + i + "_" + cost, in, Map.of("hold" + i, 1L)));
            }
            recipes.add(recipe("release" + i, Map.of("hold" + i, 1L), Map.of("tool" + i, 2L, "m" + i, 1L)));
        }
        for (int i = 1; i <= 207; i++)
            recipes.add(recipe("step" + i, Map.of("m" + i, 1L), Map.of("m" + (i + 1), 1L)));
        recipes.add(recipe("finish", Map.of("m208", 1L, "a", 1L, "b", 1L), Map.of("G", 1L)));
        // Both loops can turn eight times using the cheap inputs and
        // returning both tools. Only the last step can make G.
        try (var scheduler = new PlanningScheduler(1, 8, 128, 1_000_000)) {
            for (long b : new long[]{7, 8}) {
                var stock = Map.of("tool0", 2L, "tool1", 2L, "ore0", 8L, "ore1", 8L, "a", 7L, "b", b);
                Collections.shuffle(recipes, new Random(121 + b));
                var compiler = new GraphCompiler<>(recipes);
                var budget = new PlanningBudget(0, 450000, 450000, 450000, MEMORY, () -> false, System::nanoTime);
                budget.enableMetrics();
                var request = new RequestPlanningWork<>(compiler, "G", 8, stock, Set.of(), null, true, false,
                        "REPORT_MISSING_ITEMS", new CatalystPolicy(16, 10), false, false,
                        budget, () -> false, report -> { throw new AssertionError("Unexpected fallback"); });
                var plan = scheduler.submit(request, budget).get(20, java.util.concurrent.TimeUnit.SECONDS);
                var expected = b == 7 ? Map.of("a", ONE, "b", ONE) : Map.of("a", ONE);
                check(plan.missingExact().equals(expected), "Wrong raw materials " + plan.missingExact());
                verify(plan, stock, Set.of());
                // A global stop during optional seed optimization may retain
                // the first verified bill. It must fit the original request.
                var attempts = request.attempts();
                var paid = request.costs();
                check(plan.status().plan() == PlanningStatus.Plan.REFILL && attempts.fallback() == null &&
                        attempts.primary().status().originalInfeasible(), "Lost original shortage proof " + attempts);
                check(attempts.primary().status().plan() == plan.status().plan() && paid.fallback() == null &&
                        paid.totalSearchWork() == budget.searchWork() && paid.totalCompilationWork() == budget.compilationWork(),
                        "Verified bill did not use just the primary account " + attempts);
                check(budget.reservedBytes() == 0 && compiler.cacheMetrics().activeSearches() == 0, "Leaked request");
            }
        }
    }

    private static ArrayList<GraphRecipe<String>> loop(int n) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(recipe("begin", Map.of("m0", 1L, "fuel", 1L, "b", 2L), Map.of("m1", 1L)));
        for (int i = 1; i < n; i++)
            recipes.add(recipe("arc" + i, Map.of("m" + i, 1L), Map.of("m" + (i + 1), 1L)));
        recipes.add(recipe("end", Map.of("m" + n, 1L), Map.of("m0", 1L, "G", 1L)));
        return recipes;
    }

    private static void blended() {
        var recipes = loop(12);
        recipes.remove(0);
        recipes.add(recipe("red", Map.of("m0", 1L, "a", 3L, "b", 1L), Map.of("m1", 1L)));
        recipes.add(recipe("blue", Map.of("m0", 1L, "a", 1L, "b", 3L), Map.of("m1", 1L)));
        // Each turn requires four units in total. Neither single source
        // is mandatory. Seven turns cost at least 28, but only 27 exist.
        for (int i = 0; i < 4; i++) {
            Collections.shuffle(recipes, new Random(i + 51));
            var compiler = new GraphCompiler<>(recipes);
            var bill = solve(compiler, Map.of("m0", 1L, "a", 13L, "b", 14L), true, Set.of(), 7, true);
            check(bill != null && !bill.missingExact().isEmpty(), "Coupled cut was not found");
            // Three red and four blue fit exactly. A relaxed source
            // choice cannot prove a deficit after the stock change.
            solve(compiler, Map.of("m0", 1L, "a", 13L, "b", 15L), true, Set.of(), 7, false);
        }
    }

    private static void coProductConversion() {
        // A joint run costs one fuel and makes X and Y. For X demand q+1,
        // converting once needs two joint runs, and the final assembly
        // also costs one. More conversions can only raise the Y demand.
        for (long q : new long[]{3, 10, 27}) for (long price : new long[]{0, 1, 4, 25}) {
            var conversion = price == 0 ? Map.of("Y", 1L) : Map.of("Y", 1L, "fuel", price);
            var recipes = new ArrayList<>(List.of(
                    recipe("joint", Map.of("fuel", 1L), Map.of("X", 1L, "Y", 1L)),
                    recipe("convert", conversion, Map.of("X", q)),
                    recipe("make", Map.of("fuel", 1L, "X", q + 1, "Y", 1L), Map.of("G", 1L))));
            long minimum = Math.min(q + 2, price + 3);
            for (int order = 0; order < 2; order++) {
                var compiler = new GraphCompiler<>(List.copyOf(recipes));
                for (long fuel : new long[]{0, q, q + 2}) {
                    var stock = Map.of("fuel", fuel);
                    var expected = fuel >= minimum ? Map.of() : Map.of("fuel", valueOf(minimum - fuel));
                    var plan = solve(compiler, stock, true, Set.of(), 1, fuel < minimum);
                    check(plan != null && plan.missingExact().equals(expected),
                            "Joint production " + q + " conversion " + price + " stock " + fuel);
                }
                Collections.reverse(recipes);
            }
        }
    }

    private static GraphPlan<String> solve(GraphCompiler<String> compiler, Map<String, Long> stock, boolean preserve,
                                           Set<String> external, int amount, boolean blocked) {
        var budget = budget(MEMORY, new AtomicBoolean());
        GraphPlan<String> plan;
        try (var search = new CountSupplySearch<>(compiler, "G", amount, stock, external, preserve, budget, System.nanoTime())) {
            while (!search.step()) {}
            check(search.blocked() == blocked, "Unexpected shortage proof " + stock + " " + budget.diagnostics());
            plan = search.result();
            if (plan != null) {
                verify(plan, stock, external);
                for (var option : plan.alternatives()) verify(option, stock, external);
                long owned = search.takeCharge();
                check(owned > 0, "Missing witness charge");
                budget.release(owned);
            }
        }
        check(budget.reservedBytes() == 0, "Unreleased workspace");
        return plan;
    }

    // The relaxed raw-material floor excludes per-push configuration.
    // A second binding can share its entire count column without needing
    // the same physical debit. A returned token is borrowed only once.
    private static void activationDebit(String mode, boolean reversed, int amount) {
        var rows = new ArrayList<GraphRecipe<String>>();
        boolean upstream = mode.equals("upstream"), returned = mode.equals("returned");
        boolean external = mode.equals("external"), alias = mode.equals("alias");
        if (upstream) rows.add(new GraphRecipe<>("prep", "prep", List.of(
                new GraphRecipe.Slot<>("R", 4)), Map.of("A", 1L)));
        rows.add(new GraphRecipe<>("press", "press", List.of(
                new GraphRecipe.Slot<>(upstream ? "A" : "R", upstream ? 1 : 4),
                new GraphRecipe.Slot<>(external ? "chip" : "R", 1, 1, true, returned)),
                returned ? Map.of("G", 1L, "R", 1L) : Map.of("G", 1L)));
        if (alias) rows.add(new GraphRecipe<>("plain", "plain",
                List.of(new GraphRecipe.Slot<>("R", 4)), Map.of("G", 1L)));
        if (reversed) Collections.reverse(rows);
        var stock = Map.of("R", 2L);
        var emitters = external ? Set.of("chip") : Set.<String>of();
        var budget = new PlanningBudget(0, 100_000, 8L << 20, () -> false, System::nanoTime);
        try (var search = new CountSupplySearch<>(new GraphCompiler<>(rows), "G", amount,
                stock, emitters, true, budget, 0)) {
            while (!search.step()) {}
            var plan = search.result();
            int premium = alias || external ? 0 : returned ? 1 : amount;
            check(plan != null && plan.missingExact().equals(Map.of("R", valueOf(4L * amount - 2 + premium))),
                    "Activation bill " + mode + " " + amount + " reversed=" + reversed);
            check(search.blocked() && search.tight() == (premium == 0), "Activation scope " + mode);
            verify(plan, stock, emitters);
            for (var option : plan.alternatives()) verify(option, stock, emitters);
        }
        check(budget.reservedBytes() == 0, "Activation trial retained memory");
    }

    private static void verify(GraphPlan<String> plan, Map<String, Long> stock, Set<String> external) {
        var needed = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "G", plan.amount(), plan.seeds());
        Map<String, BigInteger> bill = new HashMap<>();
        for (var item : needed.entrySet()) {
            if (external.contains(item.getKey())) continue;
            var gap = item.getValue().subtract(PlanningInventory.exactAmount(stock, item.getKey()));
            if (gap.signum() > 0) bill.put(item.getKey(), gap);
        }
        check(plan.missingExact().equals(bill), "Physical prefix and bill disagree");
        check(!bill.containsKey("G") && bill.keySet().stream().noneMatch(k -> k.startsWith("m")), "Bought a produced item");
        PlanVerifier.verify(plan.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
    }

    private static void limits() {
        var compiler = new GraphCompiler<>(loop(49));
        for (long memory : new long[]{4096, 65_536, MEMORY}) {
            var cancel = new AtomicBoolean();
            var budget = budget(memory, cancel);
            try (var search = new CountSupplySearch<>(compiler, "G", 55, Map.of("m0", 1L), Set.of(),
                    true, budget, System.nanoTime())) {
                if (memory == MEMORY) {
                    for (int i = 0; i < 12; i++) check(!search.step(), "Control ended before handoff");
                    cancel.set(true);
                    try {
                        while (!search.step()) {}
                        throw new AssertionError("Cancellation swallowed");
                    } catch (CancellationException expected) {
                        check(search.result() == null, "Cancelled witness published");
                    }
                } else {
                    while (!search.step()) {}
                    check(search.result() == null, "Unexpected low memory witness");
                }
            }
            check(budget.reservedBytes() == 0, "Exit retained workspace");
        }
    }

    private static PlanningBudget budget(long bytes, AtomicBoolean cancel) {
        return new PlanningBudget(0, WORK, WORK, WORK, bytes, cancel::get, System::nanoTime);
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void check(boolean condition, String reason) {
        checks++;
        if (!condition) throw new AssertionError(reason);
    }
}
