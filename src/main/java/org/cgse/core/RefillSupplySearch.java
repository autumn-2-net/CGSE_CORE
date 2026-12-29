// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Offer executable prefixes of a fixed suffix under strictly tighter opening bounds. */
final class RefillSupplySearch<K> implements AutoCloseable {
    private enum Phase { ROOT, DISCOVER, INPUTS, OUTPUTS, CYCLES,
        OPTION_SIZE, OPTIONS, REFINE, FRONTIER, SUPPLY, SEARCH, SUMMARY, COPY,
        NEEDS, BINDINGS, MISSING, VERIFY, DONE }
    private final GraphPlan<K> original;
    private GraphPlan<K> result, base, candidate;
    private final RefillProducerOrder<K> order;
    private final Map<K, Long> stock;
    private final Set<K> external;
    private final boolean force, ignoreTargetStock;
    private final PlanningBudget budget;
    private final PlanningBudget.Meter service = new PlanningBudget.Meter();
    private final String retainedFailure;
    private Iterator<K> roots;
    private Phase phase = Phase.ROOT;
    private K root;
    private int rank;
    private long incidences;
    private BigInteger missing;
    private Map<String, GraphRecipe<K>> recipes, bindings;
    private Deque<RefillProducerOrder<K>.Node> pending;
    private Set<K> visited, domain, trialExternal;
    private Iterator<RefillProducerOrder<K>.Source> sources;
    private Iterator<K> ports;
    private GraphRecipe<K> recipe;
    private Map<K, BigInteger> supplied, goals, initial, deficits;
    private Iterator<Map.Entry<K, BigInteger>> entries;
    private Iterator<Map.Entry<String, GraphRecipe<K>>> bindingEntries;
    private BackwardCoverability<K> searching;
    private AnytimeQueue race;
    private AnytimeQueue.Ticket boundLane;
    private RecipeCountModel.Region<K> building;
    private RecipeCountModel<K> model;
    private CountSupplyBounds bounds;
    private CountTransferCycles<K> cycling;
    private List<BackwardCoverability.Action<K>> macros;
    private SummaryComputation<K> summarizing;
    private SequenceSummary<K> summary;
    private PlanVerification<K> verifying;
    private SeedStartupGuard<K> startup;
    private SeedLoops.Word<K> circulation;
    private boolean inspectReturns;
    private PlanStep prefix;
    private boolean strict, mergingBindings, shortcutsRelevant;
    private RefillRepeatSizing<K> sizing;
    private GraphCompiler<K> tradeoffCompiler;
    private Set<String> tradeoffExcluded;
    private boolean trading;
    private RefillFrontier<K> frontier;
    private MissingMaterialExpansion<K> refining;
    private Iterator<BackwardCoverability.Action<K>> optionActions;
    private BackwardCoverability.Action<K> optionAction;
    private BigInteger optionRuns, optionFundedRuns;
    private int optionTrial;
    private long memory;

    RefillSupplySearch(GraphPlan<K> original, RefillProducerOrder<K> order, Map<K, Long> stock,
                       Set<K> external, boolean force, boolean ignoreTargetStock, PlanningBudget budget) {
        this.original = result = original; this.order = order; this.stock = stock; this.external = external;
        this.force = force; this.ignoreTargetStock = ignoreTargetStock; this.budget = budget;
        roots = original.missingExact().keySet().iterator();
        retainedFailure = budget.failureDetail();
    }

    /** Main planning opts in only after its existing supply refinements. */
    RefillSupplySearch<K> tradeoffs(GraphCompiler<K> compiler, Set<String> excluded) {
        tradeoffCompiler = compiler; tradeoffExcluded = excluded;
        if (compiler.mode() == GraphMode.ACYCLIC) phase = Phase.DONE;
        return this;
    }

    boolean step() {
        try (var visit = service.enter(budget)) {
            budget.checkpoint();
            if (phase == Phase.DONE) return true;
            if (phase == Phase.CYCLES) {
                if (!cycling.step()) return false;
                macros = cycling.actions();
                if (trading) { optionActions = macros.iterator(); phase = Phase.OPTIONS; }
                else {
                    reserve(1024L + 384L * (domain.size() + incidences));
                    supplied = new LinkedHashMap<>(); goals = new LinkedHashMap<>(); trialExternal = new HashSet<>();
                    ports = domain.iterator(); phase = Phase.SUPPLY;
                }
                return false;
            }
            if (phase == Phase.OPTION_SIZE) {
                if (!sizing.step()) return false;
                var runs = sizing.result(); sizing = null;
                if (runs.compareTo(BigInteger.ONE) > 0 && !runs.equals(optionRuns)) optionFundedRuns = runs;
                phase = Phase.OPTIONS; return false;
            }
            if (phase == Phase.REFINE) {
                if (!refining.step()) return false;
                if (refining.result() != candidate) memory += refining.takeResultCharge();
                candidate = refining.result(); refining.close(); refining = null;
                if (candidate.feasible()) { result = candidate; return complete(); }
                frontier.offer(candidate); phase = Phase.FRONTIER; return false;
            }
            if (phase == Phase.FRONTIER) {
                if (!frontier.step()) return false;
                result = frontier.result(); endTrial(); return false;
            }
            if (phase == Phase.SEARCH) {
                var lane = race.select();
                try (var turn = lane.begin()) {
                    budget.dispatch();
                    if (lane == boundLane) {
                        if (building != null) {
                            if (!building.step()) return false;
                            model = building.take();
                            building.close(); building = null;
                            if (model == null) lane.finish();
                            else bounds = new CountSupplyBounds(model, budget);
                        } else if (bounds.step() || bounds.blocked()) {
                            boolean blocked = bounds.blocked();
                            lane.finish();
                            closeBounds();
                            // This is only a tighter opening of this local
                            // suffix. No original-order proof can escape.
                            if (blocked) endRoot();
                        }
                        return false;
                    }
                    if (!searching.step()) return false;
                    if (searching.result() != BackwardCoverability.Result.WITNESS) { endRoot(); return false; }
                    prefix = searching.witness();
                    summarizing = SummaryComputation.borrowed(prefix, recipes, budget);
                    phase = Phase.SUMMARY;
                    return false;
                }
            }
            if (phase == Phase.SUMMARY) {
                if (!summarizing.step()) return false;
                summary = summarizing.result();
                // The suffix's production credit is unchanged only if the
                // added prefix consumes no net finished target, even externally.
                if (force && summary.delta(base.target()).signum() < 0) { rejectCandidate(); return false; }
                initial = new ReceiptAmounts<>(); deficits = new ReceiptAmounts<>(); bindings = new LinkedHashMap<>();
                inspectReturns = !summary.required().isEmpty();
                mergingBindings = false;
                entries = base.initialExact().entrySet().iterator(); phase = Phase.COPY; return false;
            }
            if (phase == Phase.VERIFY) {
                if (!verifying.step()) return false;
                if (candidate.preserveSeeds()) {
                    // A funded prefix can become the final order here, without
                    // going through the tradeoff expander's return checks.
                    if (inspectReturns && (!trading || candidate.feasible()) && !checkReturns()) return false;
                    if (startup == null) startup = new SeedStartupGuard<>(
                            tradeoffCompiler == null ? bindings.values() : tradeoffCompiler.verificationCatalog(),
                            tradeoffCompiler == null ? Set.of() : tradeoffExcluded, verifying.summary(),
                            stock, candidate.seeds(), external, candidate.target(), candidate.amount(), budget);
                    if (!startup.step()) return false;
                    boolean lost = !startup.lost().isEmpty();
                    startup.close(); startup = null;
                    // A funded prefix can consume the network remainder that
                    // kept the old suffix restartable. Its explicit seed map
                    // alone cannot protect that implicit startup material.
                    if (lost) { rejectCandidate(); return false; }
                }
                // This exact funded word and startup contract are complete.
                // Net production is ForceCraftProof's sufficient physical proof.
                if (verifying.verifiedDelta(candidate.target()).compareTo(BigInteger.valueOf(candidate.amount())) >= 0)
                    candidate.markNetProductionVerified();
            candidate.retainNetPrefix(verifying);
                if (candidate.feasible()) { result = candidate; return complete(); }
                if (trading) {
                    verifying.close(); verifying = null;
                    refining = MissingMaterialExpansion.alternative(tradeoffCompiler, candidate, stock, external,
                            tradeoffExcluded, force, ignoreTargetStock, budget, order);
                    phase = Phase.REFINE;
                } else {
                    result = candidate;
                    if (searching.improveOpening(result.missingExact().getOrDefault(root, BigInteger.ZERO))) {
                        clearCandidate();
                        supplied.put(root, available(root).add(result.missingExact().get(root)).subtract(BigInteger.ONE));
                        startBound();
                    } else endRoot();
                }
                return false;
            }
            do {
                budget.check();
                if (advance()) return true;
                if (phase == Phase.CYCLES || phase == Phase.OPTION_SIZE || phase == Phase.SEARCH || phase == Phase.SUMMARY || phase == Phase.VERIFY || phase == Phase.REFINE || phase == Phase.FRONTIER) return false;
            } while (budget.continueTurn());
            return false;
        } catch (PlanningBudget.Exhausted limit) {
            budget.failureDetail(retainedFailure); return complete();
        }
    }

    private boolean advance() {
        switch (phase) {
            case OPTIONS -> {
                if (optionAction == null) {
                    if (!optionActions.hasNext()) {
                        endRoot(); break;
                    }
                    optionAction = optionActions.next();
                    var summary = optionAction.summary(); BigInteger gain = summary.delta(root);
                    BigInteger gap = base.initialExact().getOrDefault(root, BigInteger.ZERO)
                            .subtract(summary.required(root).max(available(root)));
                    if (gain.signum() <= 0 || gap.signum() <= 0 || force && summary.delta(base.target()).signum() < 0) {
                        optionAction = null; break;
                    }
                    optionRuns = CheckedAmounts.ceilDiv(gap, gain); optionTrial = 0; optionFundedRuns = null;
                    sizing = new RefillRepeatSizing<>(summary, base, stock, external, force, ignoreTargetStock, budget);
                    phase = Phase.OPTION_SIZE;
                    return false;
                }
                // Keep two fixed-word endpoints. No price is assigned to
                // extra feedstocks in exchange for fewer cyclic startup units.
                // New completion words may add their funded interior point.
                BigInteger runs = switch (optionTrial++) {
                    case 0 -> BigInteger.ONE;
                    case 1 -> optionRuns;
                    default -> optionFundedRuns;
                };
                prefix = PlanStep.repeat(optionAction.program(), runs);
                if (optionTrial == 1 && optionRuns.equals(BigInteger.ONE)) optionTrial = 2;
                if (optionTrial == 3 || optionTrial == 2 && optionFundedRuns == null) optionAction = null;
                summarizing = SummaryComputation.borrowed(prefix, recipes, budget); phase = Phase.SUMMARY;
            }
            case ROOT -> {
                if (!roots.hasNext()) return finish();
                root = roots.next(); var node = order.get(root);
                missing = result.missingExact().getOrDefault(root, BigInteger.ZERO);
                if (missing.signum() == 0 || node == null || !node.cycle || external.contains(root)) break;
                reserve(768); base = trading ? frontier.primary() : result; rank = node.rank; incidences = 0;
                recipes = new LinkedHashMap<>(); pending = new ArrayDeque<>(); visited = new HashSet<>();
                domain = new LinkedHashSet<>(); sources = null;
                pending.add(node); visited.add(root); phase = Phase.DISCOVER;
            }
            case DISCOVER -> {
                if (sources != null && sources.hasNext()) {
                    recipe = sources.next().recipe;
                    if (recipes.containsKey(recipe.id())) break;
                    var bound = base.recipes().get(recipe.id());
                    if (bound != null && !bound.equals(recipe)) break;
                    // Read arcs with a per-push debit are outside the fixed
                    // transition semantics of the backward projection.
                    if (recipe.batchSensitiveInputs()) break;
                    reserve(192L + 128L * (recipe.inputs().size() + recipe.outputs().size()));
                    incidences += recipe.inputs().size() + recipe.outputs().size(); recipes.put(recipe.id(), recipe);
                    ports = recipe.inputs().keySet().iterator(); phase = Phase.INPUTS;
                } else if (!pending.isEmpty()) sources = pending.removeFirst().sources.iterator();
                else {
                    sources = null; recipe = null;
                    if (recipes.isEmpty() || visited.size() < 2) endRoot();
                    else {
                        shortcutsRelevant = true;
                        cycling = new CountTransferCycles<>(recipes, visited, root, budget);
                        phase = Phase.CYCLES;
                    }
                }
            }
            case INPUTS, OUTPUTS -> {
                if (ports.hasNext()) {
                    K key = ports.next();
                    domain.add(key);
                    if (phase == Phase.INPUTS) {
                        var node = order.get(key);
                        if (node != null && node.cycle && node.rank == rank && visited.add(key)) pending.addLast(node);
                    }
                } else if (phase == Phase.INPUTS) { ports = recipe.outputs().keySet().iterator(); phase = Phase.OUTPUTS; }
                else { ports = null; phase = Phase.DISCOVER; }
            }
            case SUPPLY -> {
                if (ports.hasNext()) {
                    K key = ports.next();
                    BigInteger have = available(key).add(key.equals(root)
                            ? missing.subtract(BigInteger.ONE) : base.missingExact().getOrDefault(key, BigInteger.ZERO));
                    BigInteger need = base.initialExact().getOrDefault(key, BigInteger.ZERO);
                    if (force && key.equals(base.target())) need = need.max(have);
                    supplied.put(key, have); goals.put(key, need);
                    if (external.contains(key) && !(force && key.equals(base.target()))) trialExternal.add(key);
                } else {
                    ports = null;
                    searching = new BackwardCoverability<>(List.copyOf(recipes.values()), supplied, goals, trialExternal,
                            macros, budget, true);
                    searching.priceOpening(root, available(root));
                    race = new AnytimeQueue(budget);
                    race.add(searching);
                    startBound();
                }
            }
            case COPY -> {
                if (entries.hasNext()) { var e = entries.next(); reserve(128); initial.put(e.getKey(), e.getValue()); }
                else { entries = summary.delta().entrySet().iterator(); phase = Phase.NEEDS; }
            }
            case NEEDS -> {
                if (entries.hasNext()) {
                    var e = entries.next(); K key = e.getKey();
                    BigInteger need = summary.required(key).max(base.initialExact().getOrDefault(key, BigInteger.ZERO).subtract(e.getValue()));
                    if (need.signum() == 0) initial.remove(key);
                    else { if (!initial.containsKey(key)) reserve(128); initial.put(key, need); }
                } else { entries = null; bindingEntries = base.recipes().entrySet().iterator(); phase = Phase.BINDINGS; }
            }
            case BINDINGS -> {
                if (bindingEntries.hasNext()) { var e = bindingEntries.next(); reserve(96); bindings.put(e.getKey(), e.getValue()); }
                else {
                    // Merge it through the same cursor, without copying a
                    // possibly large original suffix's physical bindings twice.
                    if (!mergingBindings && recipes != base.recipes()) {
                        mergingBindings = true; bindingEntries = recipes.entrySet().iterator();
                    } else {
                        bindingEntries = null; entries = initial.entrySet().iterator(); strict = false; phase = Phase.MISSING;
                    }
                }
            }
            case MISSING -> {
                if (entries.hasNext()) {
                    var e = entries.next();
                    BigInteger gap = external.contains(e.getKey()) ? BigInteger.ZERO : e.getValue().subtract(available(e.getKey())).max(BigInteger.ZERO);
                    int comparison = gap.compareTo(base.missingExact().getOrDefault(e.getKey(), BigInteger.ZERO));
                    if (comparison > 0 && !trading) { rejectCandidate(); break; }
                    strict |= comparison < 0;
                    if (gap.signum() > 0) { reserve(128); deficits.put(e.getKey(), gap); }
                } else {
                    entries = null; strict |= deficits.size() < base.missingExact().size();
                    if (trading) strict |= deficits.getOrDefault(root, BigInteger.ZERO)
                            .compareTo(base.missingExact().getOrDefault(root, BigInteger.ZERO)) < 0;
                    if (!strict) { rejectCandidate(); break; }
                    candidate = GraphPlan.ownedRefill(base, new PlanStep.Sequence(List.of(prefix, base.steps())), bindings, initial, deficits,
                            deficits.isEmpty() ? GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL : base.result(), budget.nodes());
                    verifying = PlanVerification.refill(GraphPlan.ownedRefill(candidate, candidate.steps(), candidate.recipes(), candidate.initialExact(), Map.of(),
                            GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, budget.nodes()), budget);
                    phase = Phase.VERIFY;
                }
            }
            default -> throw new IllegalStateException("Unexpected refill supply phase " + phase);
        }
        return false;
    }

    private boolean checkReturns() {
        var fold = verifying.summary();
        if (circulation == null) circulation = new SeedLoops.Word<>(candidate, budget);
        if (!circulation.step(fold, external)) return false;
        inspectReturns = false;
        var returned = circulation.additional();
        if (!returned.isEmpty()) {
            Map<K, Long> seeds = null;
            for (var entry : returned.entrySet()) {
                budget.check();
                var key = entry.getKey();
                if (base.seeds().containsKey(key) && !summary.delta().containsKey(key)) continue;
                var reserve = entry.getValue();
                var end = initial.getOrDefault(key, BigInteger.ZERO).add(fold.delta(key));
                if (key.equals(base.target())) end = end.subtract(BigInteger.valueOf(base.amount()));
                // A strict improvement cannot raise its bill for a new
                // loan. Decline only the optional candidate in this case.
                if (reserve.bitLength() > 63 || end.compareTo(reserve) < 0) {
                    rejectCandidate();
                    return false;
                }
                if (seeds == null) {
                    reserve(320L + 160L * (candidate.seeds().size() + (long) returned.size()) +
                            96L * (initial.size() + (long) bindings.size() + deficits.size()));
                    seeds = new LinkedHashMap<>(candidate.seeds());
                }
                seeds.put(key, reserve.longValueExact());
            }
            if (seeds != null) {
                candidate = new GraphPlan<>(candidate.target(), candidate.amount(), true, candidate.steps(),
                        bindings, initial, seeds, deficits, candidate.result(), budget.nodes(), candidate.planningNanos());
                circulation.close();
                circulation = null;
                verifying.close();
                verifying = PlanVerification.refillFolded(candidate.fundedForVerification(), budget, candidate.steps(), fold);
                return false;
            }
        }
        circulation.close();
        circulation = null;
        return true;
    }

    private BigInteger available(K key) { return ignoreTargetStock && original.target().equals(key) ? BigInteger.ZERO : PlanningInventory.exactAmount(stock, key); }
    private void rejectCandidate() {
        if (trading) { endTrial(); return; }
        if (!searching.resumeAfterRejection()) { endRoot(); return; }
        clearCandidate();
        phase = Phase.SEARCH;
    }

    private void clearCandidate() {
        if (summarizing != null) { summarizing.close(); summarizing = null; }
        if (verifying != null) { verifying.close(); verifying = null; }
        if (startup != null) { startup.close(); startup = null; }
        if (circulation != null) { circulation.close(); circulation = null; }
        inspectReturns = false;
        if (refining != null) { refining.close(); refining = null; }
        summary = null; prefix = null; candidate = null; entries = null; bindingEntries = null; ports = null;
        sizing = null;
    }

    private void startBound() {
        if (boundLane != null) boundLane.finish();
        closeBounds();
        building = new RecipeCountModel.Region<>(List.copyOf(recipes.values()), goals,
                PlanningInventory.exactSnapshot(supplied), trialExternal, budget).retainInputBounds();
        boundLane = race.add(building);
        phase = Phase.SEARCH;
    }

    private void closeBounds() {
        if (building != null) { building.close(); building = null; }
        if (bounds != null) { bounds.close(); bounds = null; }
        if (model != null) { model.close(); model = null; }
    }

    private void endTrial() {
        clearCandidate();
        closeBounds();
        race = null; boundLane = null;
        if (searching != null) { searching.close(); searching = null; }
        phase = Phase.OPTIONS;
    }
    private void endRoot() {
        endTrial(); sources = null; recipe = null; pending = null; visited = null; domain = null;
        if (cycling != null) { cycling.close(); cycling = null; }
        macros = null;
        optionActions = null; optionAction = null; optionRuns = optionFundedRuns = null;
        recipes = null; bindings = null; initial = null; deficits = null; supplied = null; goals = null; trialExternal = null;
        phase = Phase.ROOT;
    }
    private boolean finish() {
        if (!trading && tradeoffCompiler != null && shortcutsRelevant && !result.missingExact().isEmpty() &&
                result.alternatives().isEmpty()) {
            endRoot(); trading = true;
            reserve(512); frontier = new RefillFrontier<>(result, budget);
            roots = result.missingExact().keySet().iterator();
            phase = Phase.ROOT; return false;
        }
        return complete();
    }
    private boolean complete() {
        phase = Phase.DONE;
        budget.note("refill_supply", (result == original ? "retained_original" : "improved") + "; work=" + service.work());
        return true;
    }
    GraphPlan<K> result() { return result; }
    boolean productionVerifiedResult(GraphPlan<K> plan) { return plan != null && plan.netProductionVerified(); }
    private void reserve(long bytes) { budget.reserve(bytes); memory += bytes; }
    @Override public void close() {
        endRoot(); phase = Phase.DONE;
        budget.release(memory); memory = 0;
    }
}
