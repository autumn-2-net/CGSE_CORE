// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Optional executable reordering of a finite bill, never a source of cutoff deficits. */
final class RefillRescheduling<K> implements AutoCloseable {
    private final GraphPlan<K> original;
    private GraphPlan<K> result;
    private final Map<K, Long> stock;
    private final Set<K> external;
    private final GraphCompiler<K> compiler;
    private final Set<String> excluded;
    private final boolean force;
    private final PlanningBudget budget;
    private enum Route { DEMAND, FIXED }
    private AnytimeQueue orders;
    private IncumbentOrder<K> fixed;
    private K reduced;
    private long memory;
    private Iterator<K> missing;
    private Map<K, BigInteger> held, goals;
    private DemandExpansion<K> searching;
    private AllocationSearch.Candidate<K> assembling;
    private RefillFrontier<K> comparing;
    private RefillWitnessCheck<K> replay;
    private List<GraphPlan<K>> alternatives;
    private GraphPlan<K> proposal;
    private boolean done;

    RefillRescheduling(GraphPlan<K> plan, Map<K, Long> stock, Set<K> external,
                       boolean force, boolean ignoreTargetStock, GraphCompiler<K> compiler,
                       Set<String> excluded, PlanningBudget budget) {
        original = result = plan;
        this.stock = ignoreTargetStock && stock.containsKey(plan.target()) ?
                PlanningInventory.withAmount(stock, plan.target(), BigInteger.ZERO) : stock;
        this.external = external; this.force = force; this.budget = budget;
        this.compiler = compiler;
        this.excluded = excluded;
        missing = plan.missingExact().keySet().iterator();
    }

    boolean step() {
        if (done) return true;
        String failure = budget.failureDetail();
        try {
            budget.checkpoint();
            if (replay != null) {
                if (!replay.step(proposal)) return false;
                boolean improved = replay.reducesBill(original);
                if (improved) {
                    result = proposal.feasible() ? proposal :
                            GraphPlan.ownedRefill(proposal, proposal.steps(), proposal.recipes(),
                                    proposal.initialExact(), proposal.missingExact(), original.result(), budget.nodes())
                                    .withAlternatives(alternatives);
                }
                replay.reset(); replay = null;
                alternatives = null;
                assembling.close(); assembling = null;
                proposal = null;
                if (!improved) return false;
                budget.note("refill_reschedule", "verified_finite_bill");
                return finish();
            }
            if (comparing != null) {
                if (!comparing.step()) return false;
                boolean better = comparing.primary() == proposal;
                if (better) alternatives = comparing.result().alternatives();
                comparing = null;
                if (better) {
                    verify();
                    return false;
                }
                proposal = null;
                assembling.close(); assembling = null;
            }
            if (assembling != null) {
                if (!assembling.step()) return false;
                proposal = assembling.plan;
                if (proposal != null && proposal.seeds().equals(original.seeds())) {
                    if (proposal.feasible()) verify();
                    else comparing = RefillFrontier.reduction(original, proposal, budget);
                } else {
                    proposal = null;
                    assembling.close(); assembling = null;
                }
                return false;
            }
            if (orders != null) return order();
            if (!missing.hasNext() || held == null && !prepare()) return finish();
            budget.check();
            K key = missing.next();
            if (external.contains(key) || held.getOrDefault(key, BigInteger.ZERO).signum() <= 0) return false;
            // One less purchased unit is a concrete finite opening. It can
            // require a different order, different counts or both.
            reduced = key;
            held.put(key, held.get(key).subtract(BigInteger.ONE));
            orders = new AnytimeQueue(budget);
            orders.add(Route.DEMAND);
            orders.add(Route.FIXED);
            return false;
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw limit;
            budget.failureDetail(failure);
            return finish();
        }
    }

    private boolean order() {
        var ticket = orders.select();
        if (ticket == null) {
            held.put(reduced, held.get(reduced).add(BigInteger.ONE));
            orders = null;
            return false;
        }
        PlanStep word;
        try (var turn = ticket.begin()) {
            if (ticket.key() == Route.FIXED) {
                if (fixed == null) fixed = new IncumbentOrder<>(original, held, goals, external, compiler.mode(), budget);
                if (!fixed.step()) return false;
                word = fixed.word();
                fixed.close(); fixed = null;
            } else {
                if (searching == null)
                    searching = new DemandExpansion<>(original.recipes(), held, goals, external, budget).protectFinalGoals();
                if (!searching.step()) return false;
                word = searching.result();
                searching.close(); searching = null;
            }
            ticket.finish();
        }
        if (word != null)
            assembling = new AllocationSearch.Candidate<>(word, original.recipes(), original.target(), original.amount(),
                    stock, original.seeds(), external, original.preserveSeeds(), force, true, budget,
                    System.nanoTime(), compiler.mode()).startupCatalog(compiler.mode() == GraphMode.FULL ?
                    compiler.verificationCatalog() : compiler.catalog(), excluded);
        return false;
    }

    private void verify() {
        replay = new RefillWitnessCheck<>(compiler, stock, external, original.seeds(), excluded, force, budget);
        replay.compareOpening(original);
        replay.fromAssembly(assembling);
    }

    private boolean prepare() {
        long support = original.seeds().size() + 1L;
        for (var recipe : original.recipes().values()) {
            budget.check();
            if (recipe.batchSensitiveInputs()) return false;
            support += recipe.inputs().size();
        }
        long bytes = 512 + support * 384;
        if (!budget.tryReserve(bytes)) return false;
        memory += bytes;
        held = new LinkedHashMap<>(); goals = new LinkedHashMap<>();
        for (var recipe : original.recipes().values()) for (K key : recipe.inputs().keySet()) fund(key);
        for (var seed : original.seeds().entrySet()) {
            fund(seed.getKey()); goals.put(seed.getKey(), BigInteger.valueOf(seed.getValue()));
        }
        fund(original.target());
        BigInteger reserve = goals.getOrDefault(original.target(), BigInteger.ZERO);
        if (force) reserve = reserve.max(PlanningInventory.exactAmount(stock, original.target()));
        goals.put(original.target(), reserve.add(BigInteger.valueOf(original.amount())));
        return true;
    }

    private void fund(K key) {
        budget.check();
        if (held.containsKey(key)) return;
        held.put(key, external.contains(key) ? original.initialExact().getOrDefault(key, BigInteger.ZERO) :
                PlanningInventory.exactAmount(stock, key).add(original.missingExact().getOrDefault(key, BigInteger.ZERO)));
    }
    private boolean finish() { done = true; return true; }
    GraphPlan<K> result() { return result; }
    @Override public void close() {
        if (searching != null) { searching.close(); searching = null; }
        if (fixed != null) { fixed.close(); fixed = null; }
        if (replay != null) { replay.reset(); replay = null; }
        if (assembling != null) { assembling.close(); assembling = null; }
        alternatives = null;
        orders = null;
        held = goals = null; comparing = null; proposal = null;
        budget.release(memory); memory = 0;
    }
}
