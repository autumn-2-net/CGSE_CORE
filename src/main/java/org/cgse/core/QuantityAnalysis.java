// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** One resumable quantity proof over one immutable request and producer scope. */
final class QuantityAnalysis<K> {
    static final String ID = "graph.quantity";

    private enum Stage { LOOKUP, DOMAIN, SUPPLY, PROPAGATION, HEAVY, LINEAR, CONTINUOUS, PRICES, DONE }

    private final GraphCompiler<K> compiler;
    private final Map<K, Long> stock, goals;
    private final Set<K> external;
    private final Set<String> excluded;
    private final PlanningBudget budget;
    private final K target;
    private final long amount;
    private final boolean forceCraft;
    private final ResourceProof.Query<K> query;
    private Stage stage = Stage.LOOKUP;
    private boolean blocked, needsMultipleSources, linearAttempted;
    private QuantityReceipts<K>.Lookup lookup;
    private ResourceBalance<K> prices;
    private List<GraphRecipe<K>> recipes;
    private int source;
    private long domainBytes;
    private ConservationAnalysis<K> conservation;
    private QuantityPropagation<K> propagation;
    private AlgorithmRequests.Handle<Boolean> sparse;
    private boolean paired, conservationDone;
    private RecipeCountModel<K> model;
    private ExactLinearProgram linear;
    private ResourceProof<K> original;
    private ContinuousCoverability<K> continuous;
    private QuantityPotential<K> potential;
    private MissingStockAnalysis<K> opening;

    QuantityAnalysis(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Set<K> external,
                     Map<K, Long> required, Set<String> excluded, PlanningBudget budget) {
        this(compiler, target, amount, stock, external, required, excluded, budget, false);
    }

    QuantityAnalysis(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Set<K> external,
                     Map<K, Long> required, Set<String> excluded, PlanningBudget budget, boolean forceCraft) {
        this.compiler = compiler;
        this.stock = stock;
        this.external = external;
        this.excluded = excluded;
        this.budget = budget;
        goals = required;
        this.target = target;
        this.amount = amount;
        this.forceCraft = forceCraft;
        query = new ResourceProof.Query<>(stock, external, this::goal, excluded, compiler.quantityReceipts);
    }

    private QuantityPropagation<K> bounds(ConservationAnalysis<K> pending) {
        var work = new CountModelCompilation<>(compiler, target, amount, stock, goals, external,
                excluded, false, false, budget);
        return new QuantityPropagation<>(target, amount, forceCraft, compiler.mode(), budget, opening(), work, pending);
    }

    // After supply activation the elimination matrix is private. The normal
    // next pass can build sparse rows concurrently on the immutable order.
    // Its cursor survives a change of worker count or a return to serial work.
    AlgorithmRequests.Handle<Boolean> requestBounds() {
        if (!eliminating()) return null;
        if (sparse == null) {
            var request = budget.requests.request(new AlgorithmRequests.Provider<>(budget,
                    "quantity_sparse_overlap", () -> propagation = bounds(null)));
            if (!request.admitted()) {
                request.close();
                return null;
            }
            sparse = request;
        }
        if (sparse.answered()) return null;
        paired = true;
        return sparse;
    }

    // Only the elimination lane runs this method. The scheduler owns the
    // other cursor until join, including when either side stops on budget.
    boolean paired() { return paired; }
    boolean reduce() { return conservationDone = conservation.step(); }

    void collect() {
        if (!paired) return;
        paired = false;
        if ((conservationDone && conservation.blocked()) || (sparse.answered() && sparse.result())) {
            finish(true);
        } else if (conservationDone) {
            needsMultipleSources = conservation.needsMultipleSources(forceCraft);
            conservation = null;
            stage = Stage.PROPAGATION;
        }
    }

    private void closePropagation() {
        if (sparse != null) sparse.close();
        else if (propagation != null) propagation.close();
        sparse = null;
        propagation = null;
    }

    boolean step() {
        if (stage == Stage.DONE) return true;
        budget.checkpoint();
        switch (stage) {
            case LOOKUP -> {
                if (lookup == null) lookup = query.lookup(budget);
                switch (lookup.step()) {
                    case CONTINUE -> { return false; }
                    case COVERED -> { return finish(true); }
                    case PRICES -> {
                        // Compatible prices are a hint for a later paid pass.
                        // A complete match elsewhere takes precedence.
                        var current = lookup.takePrices();
                        if (prices == null || current.ticks() < prices.ticks()) prices = current;
                        return false;
                    }
                    case MISS -> {
                        lookup = null;
                        stage = Stage.DOMAIN;
                        if (!budget.yieldRequested()) return domain();
                    }
                }
            }
            case DOMAIN -> { return domain(); }
            case SUPPLY -> {
                // Keep a suspended elimination intact while cheaper sparse
                // propagation runs. No second copy of either model is built.
                if (!conservation.deferForCountBounds()) {
                    if (!conservation.step()) return false;
                    if (conservation.blocked()) return finish(true);
                    needsMultipleSources = conservation.needsMultipleSources(forceCraft);
                    conservation = null;
                }
                if (sparse == null) propagation = bounds(conservation);
                stage = Stage.PROPAGATION;
            }
            case PROPAGATION -> {
                if (sparse == null ? !propagation.step() : !sparse.step()) return false;
                if (propagation.blocked()) return finish(true);
                model = propagation.take();
                closePropagation();
                opening = null;
                if (model == null && conservation == null) return finish(false);
                // Hand the caller a scheduling boundary before either exact
                // algorithm. Optional shapes cannot gate physical search.
                stage = Stage.HEAVY;
            }
            case HEAVY -> {
                if (conservation != null) {
                    if (!conservation.step()) return false;
                    if (conservation.blocked()) return finish(true);
                    conservation = null;
                    if (model == null) return finish(false);
                }
                if (QuantityPotential.applicable(model, target) && QuantityPotential.prefer(model)) beginPricing();
                else beginLinear();
            }
            case LINEAR -> { return linear(); }
            case CONTINUOUS -> {
                if (!continuous.step()) return false;
                return finish(continuous.result() == ContinuousCoverability.Result.BLOCKED);
            }
            case PRICES -> {
                if (!potential.step()) return false;
                if (!potential.certificate().isEmpty()) return finish(true);
                if (linearAttempted) return finish(false);
                beginLinear();
            }
            case DONE -> { return true; }
        }
        return false;
    }

    private boolean domain() {
        // A covered receipt never needs to materialize a projected domain.
        var catalog = compiler.catalog();
        if (excluded.isEmpty()) recipes = catalog;
        else {
            if (recipes == null) {
                long bytes = 64L + 8L * catalog.size();
                budget.reserve(bytes);
                domainBytes = bytes;
                recipes = new ArrayList<>(catalog.size());
            }
            while (source < catalog.size()) {
                budget.compilationScan();
                var r = catalog.get(source++);
                if (!excluded.contains(r.id())) recipes.add(r);
                if (!budget.continueTurn()) return false;
            }
        }
        conservation = new ConservationAnalysis<>(compiler, target, amount, stock, external, goals,
                excluded, budget, recipes);
        conservation.prices(prices);
        prices = null;
        stage = Stage.SUPPLY;
        return false;
    }

    private boolean linear() {
        if (original == null) {
            if (!linear.step()) return false;
            if (linear.result() == ExactLinearProgram.Result.INFEASIBLE) {
                var ray = model.certificate(linear.certificate());
                if (!ray.isEmpty()) original = new ResourceProof<>(query, recipes, ray, budget);
            }
        }
        if (original != null) {
            if (!original.step()) return false;
            if (original.valid()) return finish(true);
            original = null;
        }
        var point = linear.result() == ExactLinearProgram.Result.OPTIMAL ? linear.point() : null;
        linear.close();
        linear = null;
        if (point == null) {
            if (potential != null || !QuantityPotential.applicable(model, target)) return finish(false);
            beginPricing();
        } else {
            continuous = new ContinuousCoverability<>(model, budget, point);
            stage = Stage.CONTINUOUS;
        }
        return false;
    }

    private void beginLinear() {
        linearAttempted = true;
        linear = new ExactLinearProgram(model.recipes.size(), model.constraints, model.objective(false), budget);
        stage = Stage.LINEAR;
    }

    private void beginPricing() {
        potential = new QuantityPotential<>(model, target, recipes, budget, query);
        stage = Stage.PRICES;
    }

    private BigInteger goal(K key) {
        var value = PlanningInventory.exactAmount(goals, key);
        return key.equals(target) ? value.add(BigInteger.valueOf(amount)) : value;
    }

    private MissingStockAnalysis<K> opening() {
        if (opening == null)
            opening = new MissingStockAnalysis<>(compiler, target, stock, external, goals.keySet(), excluded, forceCraft, budget);
        return opening;
    }

    private boolean finish(boolean value) {
        blocked = value;
        stage = Stage.DONE;
        if (original != null) original.close();
        if (linear != null) linear.close();
        if (continuous != null) continuous.close();
        if (conservation != null) conservation.close();
        closePropagation();
        if (opening != null) opening.close();
        if (potential != null) potential.close();
        if (model != null) model.close();
        budget.release(domainBytes);
        domainBytes = 0;
        recipes = null;
        original = null;
        prices = null;
        lookup = null;
        model = null;
        conservation = null;
        opening = null;
        propagation = null;
        continuous = null;
        linear = null;
        potential = null;
        return true;
    }

    boolean completed() { return stage == Stage.DONE; }

    boolean needsMultipleSources() { return needsMultipleSources; }

    boolean blocked() {
        if (stage != Stage.DONE) throw new IllegalStateException("Quantity analysis is incomplete");
        return blocked;
    }

    SupplySchedule<K> takeProposal() {
        return conservation == null ? null : conservation.takeProposal(forceCraft);
    }

    boolean readyToShare() {
        return readyForHeavyAnalysis() || stage == Stage.SUPPLY && conservation.readyForElimination();
    }

    boolean eliminating() { return stage == Stage.SUPPLY && conservation.eliminating(); }
    boolean readyForHeavyAnalysis() { return stage == Stage.HEAVY && model != null; }
    void discard() { if (stage != Stage.DONE) finish(false); }
}
