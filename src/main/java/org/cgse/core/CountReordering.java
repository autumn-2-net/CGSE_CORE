// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Reopen a paid count vector at smaller finite openings. A final-inventory
 * request is immutable. An automatic loan belongs only to the old word.
 * The fixed route changes the word, the demand route may also change counts.
 * Both issue proposals to the same verification and archive queue.
 */
final class CountReordering<K> implements AutoCloseable {
    private static final String FIXED = "count_reorder_fixed", DEMAND = "count_reorder_demand";

    static boolean enabled(PlanningBudget budget) {
        return budget.algorithmEnabled(FIXED) || budget.algorithmEnabled(DEMAND);
    }

    private final GraphCompiler<K> compiler;
    private final GraphPlan<K> original;
    private final Map<K, Long> stock, mandatory;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean force;
    private final PlanningBudget budget;
    private final Map<K, BigInteger> held = new LinkedHashMap<>(), goals = new LinkedHashMap<>();
    private final Iterator<GraphRecipe<K>> recipes;
    private Iterator<Map.Entry<String, GraphRecipe<K>>> displaced = Collections.emptyIterator();
    private RefillProducerOrder<K> domain;
    private Map<String, GraphRecipe<K>> support;
    private Iterator<K> inputs = Collections.emptyIterator();
    private final Iterator<Map.Entry<K, Long>> seeds;
    private final Iterator<Map.Entry<K, BigInteger>> missing;
    private final Set<K> returned = new HashSet<>(), skipped = new HashSet<>();
    private Iterator<K> outputs = Collections.emptyIterator();
    private CountOpeningBounds<K> bounds;
    private int checked;
    private SequenceSummary<K> summary;
    private boolean prepared;
    private long memory;
    private K reduced;
    private BigInteger previous, retry;
    private AnytimeQueue orders;
    private Fixed fixed;
    private Demand demand;
    private AllocationSearch.Candidate<K> receipt;

    CountReordering(GraphCompiler<K> compiler, GraphPlan<K> plan, Map<K, Long> held,
                    Set<K> external, Map<K, Long> mandatory, Set<String> excluded,
                    boolean force, PlanningBudget budget) {
        this.compiler = compiler;
        original = plan;
        stock = held;
        this.mandatory = mandatory;
        this.external = external;
        this.excluded = excluded;
        this.force = force;
        this.budget = budget;
        support = plan.recipes();
        recipes = plan.recipes().values().iterator();
        seeds = mandatory.entrySet().iterator();
        missing = plan.missingExact().entrySet().iterator();
    }

    GraphPlan<K> offered() { return receipt == null ? null : receipt.plan; }

    void summary(SequenceSummary<K> source) { summary = source; }

    // Only the variable-count move can use producers displaced by a
    // source change. The fixed word and its receipt keep their own IDs.
    void include(Map<String, GraphRecipe<K>> previous, RefillProducerOrder<K> order) {
        if (order == null || previous == support || compiler.mode() != GraphMode.FULL ||
                !budget.algorithmEnabled(DEMAND)) return;
        displaced = previous.entrySet().iterator();
        domain = order;
    }

    void share(RefillWitnessCheck<K> check) { check.fromAssembly(receipt); }

    boolean step(RefillEffort effort) {
        budget.checkpoint();
        // PaymentBook has finished borrowing this verified proposal.
        if (receipt != null) { receipt.close(); receipt = null; }
        if (orders != null) return order(effort);
        if (bounds != null) {
            if (!bounds.step()) return false;
            while (checked < bounds.size()) {
                budget.charge(1);
                K key = bounds.key(checked);
                if (original.missingExact().containsKey(key) && (bounds.usedUp(checked) ||
                        !returned.contains(key) && !goals.containsKey(key) && !external.contains(key) &&
                        !original.seeds().containsKey(key) && bounds.repeatedReduction(checked))) {
                    if (budget.tryReserveSpare(64)) {
                        memory += 64;
                        skipped.add(key);
                    }
                }
                checked++;
                if (budget.yieldRequested()) return false;
            }
            bounds.close();
            bounds = null;
        }
        if (retry != null) {
            launch(retry);
            retry = null;
            return false;
        }
        do {
            budget.charge(1);
            if (!prepared) {
                if (inputs.hasNext()) {
                    if (!fund(inputs.next())) return true;
                } else if (outputs.hasNext()) {
                    K key = outputs.next();
                    if (original.missingExact().containsKey(key) && !returned.contains(key)) {
                        if (!budget.tryReserveAfterCache(64)) return true;
                        memory += 64;
                        returned.add(key);
                    }
                } else if (displaced.hasNext()) {
                    var entry = displaced.next();
                    var recipe = entry.getValue();
                    if (!recipe.id().equals(entry.getKey()) || original.recipes().containsKey(recipe.id()) ||
                            excluded.contains(recipe.id()) || recipe.batchSensitiveInputs() ||
                            !domain.contains(compiler, recipe)) continue;
                    long bytes = 96L + (support == original.recipes() ? 128L + 96L * support.size() : 0L);
                    if (!budget.tryReserveSpare(bytes)) continue;
                    memory += bytes;
                    if (support == original.recipes()) support = new LinkedHashMap<>();
                    support.put(recipe.id(), recipe);
                    inputs = recipe.inputs().keySet().iterator();
                    outputs = recipe.outputs().keySet().iterator();
                } else if (recipes.hasNext()) {
                    var recipe = recipes.next();
                    if (recipe.batchSensitiveInputs()) return true;
                    if (support != original.recipes()) support.put(recipe.id(), recipe);
                    inputs = recipe.inputs().keySet().iterator();
                    outputs = recipe.outputs().keySet().iterator();
                } else if (seeds.hasNext()) {
                    var seed = seeds.next();
                    if (!fund(seed.getKey())) return true;
                    goals.put(seed.getKey(), BigInteger.valueOf(seed.getValue()));
                } else {
                    K target = original.target();
                    if (!fund(target)) return true;
                    BigInteger reserve = goals.getOrDefault(target, BigInteger.ZERO);
                    if (force) reserve = reserve.max(PlanningInventory.exactAmount(stock, target));
                    goals.put(target, reserve.add(BigInteger.valueOf(original.amount())));
                    prepared = true;
                    // One projection checks every coordinate, including
                    // terminals shared by several branches of the word.
                    if (returned.size() < original.missingExact().size()) {
                        bounds = new CountOpeningBounds<>(support.values(), goals, held, external, budget);
                        return false;
                    }
                }
            } else {
                if (!missing.hasNext()) return true;
                var gap = missing.next();
                reduced = gap.getKey();
                previous = held.get(reduced);
                if (external.contains(reduced) || previous == null || previous.signum() <= 0 || skipped.contains(reduced)) continue;
                // At a reusable opening, try actual stock first. Keep the
                // adjacent integer opening too: zero stock may not start a cycle.
                BigInteger adjacent = previous.subtract(BigInteger.ONE);
                if (original.seeds().getOrDefault(reduced, 0L) > mandatory.getOrDefault(reduced, 0L)
                        && gap.getValue().compareTo(BigInteger.ONE) > 0) {
                    retry = adjacent;
                    launch(previous.subtract(gap.getValue()));
                } else launch(adjacent);
                return false;
            }
        } while (budget.continueTurn());
        return false;
    }

    private boolean fund(K key) {
        if (held.containsKey(key)) return true;
        if (!budget.tryReserveAfterCache(384)) return false;
        memory += 384;
        held.put(key, external.contains(key) ? original.initialExact().getOrDefault(key, BigInteger.ZERO) :
                PlanningInventory.exactAmount(stock, key).add(original.missingExact().getOrDefault(key, BigInteger.ZERO)));
        return true;
    }

    private void launch(BigInteger opening) {
        held.put(reduced, opening);
        orders = new AnytimeQueue(budget);
        // Reordering cannot change a terminal debit. If the old word
        // already starts at this opening or its balance is short, let the
        // variable-count lane handle the change to the end inventory.
        if (budget.algorithmEnabled(FIXED) && returned.contains(reduced) && (summary == null ||
                summary.required(reduced).compareTo(opening) > 0 &&
                summary.delta(reduced).add(opening).compareTo(goals.getOrDefault(reduced, BigInteger.ZERO)) >= 0))
            orders.add(fixed = new Fixed(), FIXED);
        if (budget.algorithmEnabled(DEMAND)) orders.add(demand = new Demand(), DEMAND);
    }

    private boolean order(RefillEffort effort) {
        var ticket = orders.select();
        if (ticket == null) {
            held.put(reduced, previous);
            orders.finish();
            orders = null;
            return false;
        }
        Ordering route = ticket.key() == fixed ? fixed : demand;
        try (var turn = ticket.begin()) {
            var previousFailure = budget.failureDetail();
            TaskState state;
            try {
                state = route.advance(effort);
            } catch (PlanningBudget.Exhausted limit) {
                if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
                // A declined optional workspace only ends this route.
                budget.failureDetail(previousFailure);
                state = TaskState.FINISHED;
            }
            if (receipt != null) turn.progress();
            if (state == TaskState.FINISHED) {
                ticket.finish();
                route.close();
                if (route == fixed) fixed = null;
                else demand = null;
            }
        }
        return false;
    }

    // Each route owns its cursor and the assembly of its proposed word.
    // A ready receipt transfers to the book independently of completion.
    private abstract class Ordering implements AutoCloseable {
        private AllocationSearch.Candidate<K> assembling;

        abstract TaskState search(RefillEffort effort);
        abstract void releaseSearch();
        boolean more() { return false; }

        final TaskState advance(RefillEffort effort) {
            if (assembling == null) return search(effort);
            if (!assembling.step()) return TaskState.YIELDED;
            if (assembling.plan != null) receipt = assembling;
            else assembling.close();
            assembling = null;
            return more() ? TaskState.RUNNABLE : TaskState.FINISHED;
        }

        final TaskState propose(PlanStep word, Map<String, GraphRecipe<K>> bindings) {
            if (word == null) return TaskState.FINISHED;
            budget.produced(word, null);
            assembling = new AllocationSearch.Candidate<>(word, bindings, original.target(), original.amount(),
                    stock, mandatory, external, original.preserveSeeds(), force, true, budget,
                    System.nanoTime(), compiler.mode()).startupCatalog(compiler.mode() == GraphMode.FULL ?
                    compiler.verificationCatalog() : compiler.catalog(), excluded);
            return TaskState.RUNNABLE;
        }

        @Override public final void close() {
            if (assembling != null) { assembling.close(); assembling = null; }
            releaseSearch();
        }
    }

    private final class Fixed extends Ordering {
        private IncumbentOrder<K> cursor;

        @Override TaskState search(RefillEffort effort) {
            if (cursor == null) cursor = new IncumbentOrder<>(original, held, goals, external, compiler.mode(), budget);
            if (!cursor.step()) return TaskState.YIELDED;
            var word = cursor.word();
            releaseSearch();
            return propose(word, original.recipes());
        }

        @Override void releaseSearch() {
            if (cursor != null) { cursor.close(); cursor = null; }
        }
    }

    private final class Demand extends Ordering {
        private DemandExpansion<K> cursor;

        @Override TaskState search(RefillEffort effort) {
            if (cursor == null) cursor = new DemandExpansion<>(support, held, goals, external, budget).protectFinalGoals();
            else if (cursor.result() != null) {
                // A former loan is an optional return target. Issue the
                // first proposal before reserving space for a tighter goal.
                var goal = BigInteger.valueOf(original.seeds().get(reduced));
                if (reduced.equals(original.target())) goal = goal.add(BigInteger.valueOf(original.amount()));
                if (!cursor.replenish(reduced, goal)) return TaskState.FINISHED;
            }
            if (!cursor.step()) return effort.stop(cursor) ? TaskState.FINISHED : TaskState.YIELDED;
            var word = cursor.result();
            if (word == null || original.seeds().getOrDefault(reduced, 0L) <= mandatory.getOrDefault(reduced, 0L))
                releaseSearch();
            return propose(word, support);
        }

        @Override boolean more() { return cursor != null; }

        @Override void releaseSearch() {
            if (cursor != null) { cursor.close(); cursor = null; }
        }
    }

    @Override public void close() {
        if (bounds != null) bounds.close();
        bounds = null;
        if (demand != null) demand.close();
        if (fixed != null) fixed.close();
        if (receipt != null) receipt.close();
        demand = null; fixed = null; receipt = null;
        if (orders != null) orders.finish();
        orders = null;
        budget.release(memory); memory = 0;
    }
}
