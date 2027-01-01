// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Optional private-intermediate macro view. Failure never excludes original interleavings. */
final class CountRecovery<K> implements AutoCloseable {

    private final PlanningBudget budget;
    private final CountMacroCompilation<K> catalog;
    private CountDerivedCompiler<K> child;
    private IntegerCountSearch<K> search;
    private final IntegerCountBranch<K> owner;
    private final Deque<Collection<GraphRecipe<K>>> candidates = new ArrayDeque<>();
    private CountFuelCompilation<K> compiling;
    private CountRecoveryFuel<K> fuel;
    private CountRecoveryFuel<K>.Pricing pricing;
    private int attemptedFuel;
    private CountRecoveryFuel<K>.Allocation allocation;
    private boolean expanded;
    private CountChainSchedule<K> entry;
    private Map<K, Long> entryStock;
    private boolean entryTried, entryActive;
    private boolean pricedFuel, importing;
    private PlanStep witness;
    private PlanStep production;
    private PlanRewrite.Cursor lift;
    private long memory;

    CountRecovery(IntegerCountBranch<K> branch) {
        owner = branch;
        budget = branch.budget;
        entryTried = !CountSchedule.Strategy.CHAIN.enabled(budget);
        catalog = new CountMacroCompilation<>(branch.model, budget);
    }

    private boolean activate() {
        var complete = catalog.recipes();
        if (catalog.view() == CountMacroCompilation.View.CONTRACTED) {
            if (catalog.preferred().size() < complete.size()) candidates.addLast(catalog.preferred());
            candidates.addLast(complete);
        }
        // A contracted program with no returned input has no fuel pair.
        // The owning immutable view already established this during assembly.
        if (catalog.mayReturnInputs() && CountRecoveryFuel.enabled(budget)) {
            compiling = new CountFuelCompilation<>(owner.model, complete, budget);
            return false;
        }
        return ordinaryView();
    }

    private boolean ordinaryView() {
        if (candidates.isEmpty()) return true;
        begin(candidates.removeFirst());
        return false;
    }

    private boolean startFuel(boolean priced) {
        // Entry construction can revisit the original opening after an
        // unsuccessful lift. Issue each view at most once per opening.
        int bit = 1 << ((entryActive ? 2 : 0) + (priced ? 1 : 0));
        if ((attemptedFuel & bit) != 0) return false;
        attemptedFuel |= bit;
        pricedFuel = priced;
        if (priced) pricing = fuel.pricing();
        else begin(fuel.recipes());
        return true;
    }

    private void begin(Collection<GraphRecipe<K>> recipes) {
        expanded = false;
        child = catalog.compiler(recipes);
    }

    private boolean advanceCompiler() {
        if (!child.step() || budget.yieldRequested()) return false;
        if (child.result() == null) return next();
        search = new IntegerCountSearch<>(child.result(), owner.target, owner.amount,
                pricing != null ? pricing.stock() : entryActive ? entryStock : owner.stock,
                owner.seeds, owner.external, Set.of(), owner.preserve, owner.force, budget, owner.started, null, false);
        importing = fuel == null;
        return false;
    }

    private boolean beginEntry() {
        entryTried = true;
        try (var observation = budget.algorithm(CountSchedule.Strategy.CHAIN.id)) {
            entry = CountChainSchedule.entries(owner.model, budget);
        }
        return false;
    }

    private boolean activateEntry() {
        if (entryActive) return false;
        if (entryStock == null) return false;
        entryActive = true;
        fuel.initialStock(entryStock);
        return true;
    }

    boolean step() {
        if (lift != null) return advanceLift();
        if (catalog.view() == CountMacroCompilation.View.BUILDING) {
            if (!catalog.step()) return false;
            switch (catalog.view()) {
                case CONTRACTED, UNCHANGED -> { return activate(); }
                case EXTENDED -> begin(catalog.recipes());
                case UNAVAILABLE -> { return true; }
                case BUILDING -> throw new IllegalStateException("Incomplete view");
            }
            return child == null;
        }
        if (compiling != null) {
            if (!compiling.step()) return false;
            fuel = compiling.take();
            compiling.close();
            compiling = null;
            if (fuel == null) return ordinaryView();
            startFuel(false);
            return false;
        }
        if (pricing != null && child == null) {
            if (!pricing.step()) return false;
            if (pricing.recipes() == null) return next();
            begin(pricing.recipes());
            return false;
        }
        if (search == null) return child == null || advanceCompiler();
        if (importing) {
            if (!search.prepare()) return false;
            if (budget.yieldRequested()) return false;
            search.importProgramConflicts(owner.model, catalog.bodies(), owner.knownChoices());
            importing = false;
            if (budget.yieldRequested()) return false;
        }
        if (entry != null && entryStock == null) {
            try (var observation = budget.algorithm(CountSchedule.Strategy.CHAIN.id)) {
                if (!entry.step()) return false;
                entryStock = entry.entryStock();
                if (entryStock == null) { entry.close(); entry = null; }
                else {
                    budget.attribute(entry.witness());
                    budget.note("count_recovery_entries", "original_prefix_verified; stocked_phase_returns");
                }
            }
            return search.result() != null && search.result().status().executable() ? afterFixed() : next();
        }
        if (allocation != null) {
            try (var costs = budget.trace(PlanningCostTrace.Stage.RESTORE)) {
                if (!allocation.step()) return false;
                var candidate = allocation.result();
                boolean repaired = allocation.isRepair();
                allocation.close();
                allocation = null;
                if (candidate != null) return publish(candidate);
                if (!repaired) return afterFixed();
                if (entryActive && !pricedFuel) {
                    entryActive = false;
                    fuel.initialStock(owner.model.stock);
                }
            }
            return next();
        }

        boolean done = search.step();
        // A plain macro word can be lifted immediately. A fuel relaxation
        // still needs the priced winner as the input to its allocation.
        if (!done && (fuel != null || search.confirmedPlan() == null)) return false;
        var plan = search.result();
        if (plan == null || !plan.status().executable()) {
            if (search.terminalLimit() != null && budget.workRejected()) throw search.terminalLimit();
            return next();
        }
        if (fuel == null) {
            budget.inherit(plan.steps(), plan);
            return publish(plan.steps());
        }
        allocation = fuel.fixed(plan, bytes -> memory += bytes);
        return false;
    }

    // Keep the submitted count solution live across entry construction and
    // both allocation cursors. Each allocation is scoped to one opening stock.
    private boolean afterFixed() {
        if (!entryTried) return beginEntry();
        if (activateEntry()) {
            expanded = pricedFuel;
            allocation = fuel.fixed(search.result(), bytes -> memory += bytes);
        } else if (pricedFuel || entryActive) {
            allocation = fuel.repair(search.result(), bytes -> memory += bytes);
        } else return next();
        return false;
    }

    private boolean publish(PlanStep candidate) {
        production = candidate;
        if (catalog.bodies().isEmpty()) return complete(candidate);
        // Replacing a macro is pure. Equal leaves can share the same
        // expansion, including when a repeated word is used by two parents.
        lift = new PlanRewrite.Cursor(candidate, batch -> {
            var body = catalog.bodies().get(batch.recipe());
            return body == null ? batch : PlanStep.repeat(body, BigInteger.valueOf(batch.runs()));
        }, budget, true);
        return false;
    }

    private boolean advanceLift() {
        try (var costs = budget.trace(PlanningCostTrace.Stage.RESTORE)) {
            do {
                if (lift.step()) {
                    var body = lift.take(bytes -> memory += bytes);
                    lift.close();
                    lift = null;
                    return complete(body);
                }
            } while (budget.continueTurn());
            return false;
        }
    }

    private boolean complete(PlanStep body) {
        if (entryActive) {
            budget.reserve(128);
            memory += 128;
            body = new PlanStep.Sequence(List.of(entry.witness(), body));
        }
        budget.inherit(body, production);
        production = null;
        witness = body;
        budget.note("count_recovery", "lifted_witness; macros=" + catalog.bodies().size());
        closeSearch();
        return true;
    }

    private void closeSearch() {
        if (search != null) search.close();
        search = null;
        if (child != null) child.close();
        child = null;
        if (pricing != null) pricing.close();
        pricing = null;
    }

    private boolean next() {
        if (search != null && pricedFuel && fuel != null && !entryTried) return beginEntry();
        closeSearch();
        if (pricedFuel && fuel != null && !entryActive) expanded = activateEntry();
        if (fuel != null) {
            if (expanded && startFuel(false) || !pricedFuel && startFuel(true)) return false;
            if (entryStock != null && (entryActive || activateEntry()) && startFuel(true)) return false;
            fuel.close();
            fuel = null;
        }
        if (entry != null) { entry.close(); entry = null; entryStock = null; entryActive = false; }
        if (!candidates.isEmpty()) begin(candidates.removeFirst());
        else return !catalog.openInterfaces();
        return false;
    }

    PlanStep witness() {
        return witness;
    }

    @Override
    public void close() {
        candidates.clear();
        production = null;
        if (lift != null) { lift.close(); lift = null; }
        if (allocation != null) { allocation.close(); allocation = null; }
        if (entry != null) { entry.close(); entry = null; }
        closeSearch();
        if (compiling != null) { compiling.close(); compiling = null; }
        if (fuel != null) fuel.close();
        fuel = null;
        entryStock = null;
        catalog.close();
        budget.release(memory);
        memory = 0;
    }
}
