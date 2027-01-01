// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Complete supply permits proof sharing; only identical columns permit replacing an arm. */
public final class CountSearchOwnershipTest {
    private static final long STARTED = 1234;

    public static void main(String[] args) {
        for (int order = 0; order < 6; order++) for (int fuel : new int[]{8, 9, 12}) {
            handoff(order, fuel, false);
            handoff(order, fuel, true);
        }
        scopeGuards();
        orderedScopes();
        soleOwner();
        cancellation();
        System.out.println("Count search ownership: 36 ordered/full-scope controls, independent firing, scope guards, sole ownership and cancellation passed");
    }

    private static List<GraphRecipe<String>> recipes(int order) {
        var result = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 9; i++) for (int fuel = 1; fuel <= 2; fuel++)
            result.add(new GraphRecipe<>("r" + i + "/" + fuel, "binding/" + i + "/" + fuel,
                    List.of(new GraphRecipe.Slot<>("F", fuel), new GraphRecipe.Slot<>("A" + i, 1)),
                    Map.of(i == 8 ? "G" : "A" + (i + 1), 1L)));
        Collections.shuffle(result, new Random(order));
        return result;
    }

    private static void orderedScopes() {
        var compiler = new GraphCompiler<>(recipes(0));
        var stock = PlanningInventory.exactSnapshot(Map.of("F", BigInteger.ONE.shiftLeft(64), "A0", BigInteger.ONE));
        var different = PlanningInventory.exactSnapshot(Map.of("F", BigInteger.ONE.shiftLeft(65), "A0", BigInteger.ONE));
        for (boolean reverse : new boolean[] {false, true}) {
            var seeds = new LinkedHashMap<String, Long>();
            for (int i = 1; i <= 6; i++) seeds.put("A" + (reverse ? 7 - i : i), 1L);
            var budget = budget(new AtomicBoolean());
            try (var search = new IntegerCountSearch<>(compiler, "G", 1, stock, seeds, Set.of(), Set.of(),
                    false, true, budget, STARTED); var proofs = new OrderProofs<String>(null, budget)) {
                check(search.prepare() && search.admitted(), "No ordered model to transfer");
                check(search.joinFullSearch(compiler, "G", 1, different, seeds, Set.of(), Set.of(),
                        false, true, budget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED,
                        "Equal capped stock hid a different planning amount");
                check(search.joinFullSearch(compiler, "G", 1, stock, seeds, Set.of(), Set.of(),
                        false, true, budget, STARTED, proofs) == IntegerCountSearch.Handoff.TRANSFERRED,
                        "Capturing seeds reordered an unchanged closure");
                check(proofs.model.keys.subList(1, seeds.size() + 1).equals(List.copyOf(seeds.keySet())),
                        "The transferred model lost seed traversal order");
            }
            check(budget.reservedBytes() == 0, "Ordered handoff leaked");
        }
    }

    private static PlanningBudget budget(AtomicBoolean cancelled) {
        return new PlanningBudget(0, 40_000_000, 256L << 20, cancelled::get, System::nanoTime);
    }

    private static IntegerCountSearch<String> scout(GraphCompiler<String> compiler, Map<String, Long> stock,
                                                     PlanningBudget budget) {
        var search = new IntegerCountSearch<>(compiler, "G", 1, stock, Map.of(), Set.of(), Set.of(),
                false, true, budget, STARTED);
        check(!search.step(), "Fixture did not retain a live frontier");
        return search;
    }

    private static void handoff(int order, int fuel, boolean differentOrder) {
        var recipes = recipes(order);
        var full = new GraphCompiler<>(recipes);
        var localRecipes = new ArrayList<>(recipes);
        if (differentOrder) Collections.reverse(localRecipes);
        var stock = Map.of("F", (long) fuel, "A0", 1L);
        var budget = budget(new AtomicBoolean());
        var localCompiler = new GraphCompiler<>(localRecipes);
        try (var model = RecipeCountModel.forProofs(localCompiler, "G", 1, stock, Map.of(), Set.of(), Set.of(), true, budget);
             var search = new IntegerCountSearch<>(localCompiler, "G", 1, stock, Map.of(), Set.of(), Set.of(),
                     false, true, budget, STARTED);
             var proofs = new OrderProofs<>(RecipeCountModel.forProofs(full, "G", 1, stock, Map.of(),
                     Set.of(), Set.of(), true, budget), budget)) {
            // Both transitions are necessary irrespective of count order. Use
            // the ordinary program-to-count and order-to-count handoffs.
            var localClause = requiredTransition(model, 0);
            check(search.prepare() && search.admitted(), "No local model for the program view");
            search.importProgramConflicts(model, Map.of(), List.of(localClause));
            check(!search.step(), "No paid frontier for the handoff");
            long global = budget.searchWork(), local = budget.threadSearchTicks();
            proofs.publish(proofs.model, List.of(requiredTransition(proofs.model, 8)));
            long compiled = budget.compilationWork(), access = budget.cacheAccessWork();
            check(!search.sharesOrderProofs(proofs), "Independent search reported a shared order journal");
            var joined = search.joinFullSearch(full, "G", 1, stock, Map.of(), Set.of(), Set.of(),
                    false, true, budget, STARTED, proofs);
            check(budget.compilationWork() == compiled && budget.cacheAccessWork() > access,
                    "A known closure was compiled a second time during transfer");
            check(search.sharesOrderProofs(proofs), "Joined cursors can race a shared order journal");
            check(joined == (differentOrder ? IntegerCountSearch.Handoff.SHARED : IntegerCountSearch.Handoff.TRANSFERRED),
                    "Different recipe order lost its independent search: " + joined);
            check(search.admitted() && budget.threadSearchTicks() >= local && budget.searchWork() >= global,
                    "Handoff forgot the model or refunded completed work");
            check(proofs.forModel(model).contains(localClause), "Outgoing clause lost its recipe coordinates");
            check(proofs.forModel(model).contains(requiredTransition(model, 8)),
                    "Incoming clause lost its recipe coordinates");
            long paid = budget.searchWork();
            check(search.joinFullSearch(full, "G", 1, stock, Map.of(), Set.of(), Set.of(), false, true,
                    budget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED && budget.searchWork() == paid,
                    "Repeated handoff repeated work");
            finish(search, recipes, stock, fuel >= 9);
        }
        check(budget.reservedBytes() == 0, "Joined search leaked a model or branch");
    }

    private static CountConflict requiredTransition(RecipeCountModel<String> model, int step) {
        Map<Integer, BigInteger> terms = new LinkedHashMap<>();
        for (int i = 0; i < model.recipes.size(); i++)
            if (model.recipes.get(i).id().startsWith("r" + step + "/")) terms.put(i, BigInteger.ONE);
        check(terms.size() == 2, "Wrong transition support");
        return new CountConflict(List.of(new ExactLinearProgram.Constraint(terms, BigInteger.ZERO)));
    }

    private static void scopeGuards() {
        var recipes = recipes(0);
        var full = new GraphCompiler<>(recipes);
        var stock = Map.of("F", 9L, "A0", 1L);
        var budget = budget(new AtomicBoolean());
        try (var search = scout(full, stock, budget); var proofs = new OrderProofs<String>(null, budget)) {
            var otherBudget = budget(new AtomicBoolean());
            check(search.joinFullSearch(full, "A8", 1, stock, Map.of(), Set.of(), Set.of(), false, true, budget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED, "Changed goal reused");
            check(search.joinFullSearch(full, "G", 2, stock, Map.of(), Set.of(), Set.of(), false, true, budget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED, "Changed amount reused");
            check(search.joinFullSearch(full, "G", 1, Map.of("F", 10L, "A0", 1L), Map.of(), Set.of(), Set.of(), false, true, budget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED, "Changed stock reused");
            check(search.joinFullSearch(full, "G", 1, stock, Map.of("A0", 1L), Set.of(), Set.of(), false, true, budget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED, "Changed seed reused");
            check(search.joinFullSearch(full, "G", 1, stock, Map.of(), Set.of("F"), Set.of(), false, true, budget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED, "Changed external supply reused");
            check(search.joinFullSearch(full, "G", 1, stock, Map.of(), Set.of(), Set.of(), true, true, budget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED, "Changed preservation reused");
            check(search.joinFullSearch(full, "G", 1, stock, Map.of(), Set.of(), Set.of(), false, false, budget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED, "Changed production semantics reused");
            check(search.joinFullSearch(full, "G", 1, stock, Map.of(), Set.of(), Set.of(), false, true, otherBudget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED, "Foreign budget accepted");
            check(search.joinFullSearch(full, "G", 1, stock, Map.of(), Set.of(), Set.of(), false, true, budget, STARTED + 1, proofs) == IntegerCountSearch.Handoff.DECLINED, "Foreign request accepted");
            check(search.joinFullSearch(full, "G", 1, stock, Map.of(), Set.of(), Set.of(recipes.get(0).id()), false, true, budget, STARTED, proofs) == IntegerCountSearch.Handoff.DECLINED, "Changed allowed supply reused");
            var expanded = new ArrayList<>(recipes);
            expanded.add(new GraphRecipe<>("new", "new", List.of(new GraphRecipe.Slot<>("A0", 1)), Map.of("G", 1L)));
            check(join(search, new GraphCompiler<>(expanded), stock, budget, proofs) == IntegerCountSearch.Handoff.DECLINED, "New producer omitted from supply scope");
            for (int change = 0; change < 3; change++) {
                var replacement = new ArrayList<>(recipes);
                var first = replacement.get(0);
                var slots = new ArrayList<>(first.slots());
                if (change == 1) slots.set(0, new GraphRecipe.Slot<>("F", 1, 7, true));
                replacement.set(0, new GraphRecipe<>(first.id(), change == 0 ? "new/binding" : first.binding(), slots,
                        change == 2 ? Map.of(first.outputs().keySet().iterator().next(), 2L) : first.outputs()));
                var changed = new GraphCompiler<>(replacement);
                changed.countClosure("G", Set.of(), Set.of(), budget);
                long work = budget.threadTicks(), service = budget.serviceTicks();
                check(join(search, changed, stock, budget, proofs) == IntegerCountSearch.Handoff.DECLINED,
                        "Recipe id hid a semantic change");
                check(work == budget.threadTicks() && service < budget.serviceTicks(),
                        "A failed scope match consumed order work");
            }
            check(proofs.model == null, "Declined scope attached proofs");
            long held = budget.availableBytes() - 1;
            budget.reserve(held);
            try { check(join(search, full, stock, budget, proofs) == IntegerCountSearch.Handoff.DECLINED, "Memory admission bypassed"); }
            finally { budget.release(held); }
            check(search.admitted() && !search.partitionComplete(), "Declined memory mutated live ownership");
            // An unrelated recipe outside the full goal closure changes no premise.
            var unrelated = new ArrayList<>(recipes);
            unrelated.add(new GraphRecipe<>("irrelevant", "irrelevant", List.of(new GraphRecipe.Slot<>("U", 1)), Map.of("V", 1L)));
            check(join(search, new GraphCompiler<>(unrelated), stock, budget, proofs) == IntegerCountSearch.Handoff.TRANSFERRED,
                    "Unrelated catalog entry disabled exact reuse");
            finish(search, recipes, stock, true);
        }
        check(budget.reservedBytes() == 0, "Scope rejection leaked memory");
    }

    private static void soleOwner() {
        var recipes = recipes(1);
        var compiler = new GraphCompiler<>(recipes);
        var stock = Map.of("F", 9L, "A0", 1L);
        var budget = budget(new AtomicBoolean());
        try (var proofs = new OrderProofs<String>(null, budget);
             var neighborhood = new GraphSupportNeighborhood<>(compiler, "G", 1, stock, Set.of(), Map.of(), Set.of(),
                     false, true, budget, STARTED)) {
            // Each complete path needs extra fuel. Together the two previews
            // expose all sources, including the 9-fuel route in the full model.
            for (int path = 0; path < 2; path++) {
                var sources = new LinkedHashMap<String, GraphRecipe<String>>();
                var steps = new ArrayList<PlanStep>();
                long fuel = 0;
                for (int i = 0; i < 9; i++) {
                    String prefix = "r" + i + "/";
                    var recipe = recipes.stream().filter(r -> r.id().startsWith(prefix)).skip(path).findFirst().orElseThrow();
                    sources.put(recipe.id(), recipe);
                    steps.add(new PlanStep.Batch(recipe.id(), 1));
                    fuel += recipe.inputs().get("F");
                }
                check(fuel > 9, "Preview is already funded");
                var candidate = new GraphPlan<>("G", 1, false, new PlanStep.Sequence(steps), sources,
                        Map.of("A0", 1L, "F", fuel), Map.of(), Map.of("F", fuel - 9), PlanningStatus.refill(false), 0, 0);
                PlanVerifier.verify(candidate.fundedForVerification());
                SupportRelayTest.publish(neighborhood, compiler, new GraphCompiler.Compiled<>(sources, Map.of(), List.of()), candidate);
            }
            check(neighborhood.beginTurn(), "Full support never started");
            IntegerCountSearch<String> taken;
            do {
                check(!neighborhood.step(), "Exhausted the local search before transfer");
                taken = neighborhood.takeFullSearch(compiler, "G", 1, stock, Map.of(), Set.of(), Set.of(),
                        false, true, budget, STARTED, proofs);
            } while (taken == null);
            try (var owned = taken) {
                check(!neighborhood.ready() && !neighborhood.beginTurn(), "Former owner restarted transferred work");
                check(neighborhood.takeFullSearch(compiler, "G", 1, stock, Map.of(), Set.of(), Set.of(),
                        false, true, budget, STARTED, proofs) == null, "Second transfer duplicated the search");
                neighborhood.close();
                neighborhood.close();
                finish(owned, recipes, stock, true);
            }
        }
        check(budget.reservedBytes() == 0, "Transfer cleanup leaked memory");
    }

    private static void cancellation() {
        var compiler = new GraphCompiler<>(recipes(0));
        var stock = Map.of("F", 9L, "A0", 1L);
        var cancelled = new AtomicBoolean();
        var budget = budget(cancelled);
        try (var search = scout(compiler, stock, budget); var proofs = new OrderProofs<String>(null, budget)) {
            cancelled.set(true);
            try { join(search, compiler, stock, budget, proofs); throw new AssertionError("Cancelled handoff completed"); }
            catch (CancellationException expected) { /* Original owner still releases the frontier. */ }
        }
        check(budget.reservedBytes() == 0, "Cancelled scope check leaked memory");
    }

    private static IntegerCountSearch.Handoff join(IntegerCountSearch<String> search, GraphCompiler<String> compiler,
                                                    Map<String, Long> stock, PlanningBudget budget, OrderProofs<String> proofs) {
        return search.joinFullSearch(compiler, "G", 1, stock, Map.of(), Set.of(), Set.of(), false, true, budget, STARTED, proofs);
    }

    private static void finish(IntegerCountSearch<String> search, List<GraphRecipe<String>> recipes,
                               Map<String, Long> stock, boolean expected) {
        while (!search.step()) {}
        var plan = search.result();
        check(expected ? plan != null : plan == null && search.infeasible(), "Changed conclusion after handoff");
        if (plan != null) {
            var inventory = new HashMap<>(stock);
            var catalog = new HashMap<String, GraphRecipe<String>>();
            recipes.forEach(r -> catalog.put(r.id(), r));
            replay(plan.steps(), catalog, inventory);
            check(inventory.getOrDefault("G", 0L) >= 1, "Primitive replay missed the goal");
        }
    }

    private static void replay(PlanStep step, Map<String, GraphRecipe<String>> recipes, Map<String, Long> stock) {
        if (step instanceof PlanStep.Batch batch) {
            check(batch.runs() < 100, "Unexpected unbounded fixture witness");
            var recipe = recipes.get(batch.recipe());
            check(recipe != null, "Unknown primitive");
            for (long i = 0; i < batch.runs(); i++) {
                recipe.inputs().forEach((k, v) -> { check(stock.getOrDefault(k, 0L) >= v, "Unfunded primitive"); stock.merge(k, -v, Long::sum); });
                recipe.outputs().forEach((k, v) -> stock.merge(k, v, Long::sum));
            }
        } else if (step instanceof PlanStep.Sequence sequence) sequence.children().forEach(s -> replay(s, recipes, stock));
        else if (step instanceof PlanStep.Repeat repeat) {
            check(repeat.times() < 100, "Unexpected unbounded fixture repeat");
            for (long i = 0; i < repeat.times(); i++) replay(repeat.body(), recipes, stock);
        }
    }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
