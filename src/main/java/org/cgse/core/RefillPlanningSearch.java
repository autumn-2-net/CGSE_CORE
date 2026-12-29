// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Searches execution with a restricted purchase boundary, then restores finite physical deficits. */
final class RefillPlanningSearch<K> implements AutoCloseable {
    private RefillPublication<K> comparing;
    private boolean preferCandidate;
    private boolean increasesSeedDeficit;
    private boolean retainTrades;
    private MissingMaterialExpansion<K> canonical;
    private RefillDeficitNormalization<K> canonicalDeficits;
    private final List<GraphPlan<K>> checkedOptions = new ArrayList<>();
    private RefillWitnessCheck<K> importPrior;
    private int priorAt = -1;
    private int priorStart;
    private GraphPlan<K> prior, shown, approved;
    private boolean rejectedPrior;
    private RefillPreviewSelection<K> canonicalSelection;
    private RefillRescheduling<K> rescheduling;
    private RefillPublication<K> replacement;
    private CountFunding<K> opening;
    private boolean tightened, compareOpening;

    RefillPlanningSearch<K> retainTrades(boolean enabled) { retainTrades = enabled; return this; }
    private final GraphCompiler<K> compiler;
    private final GraphPlan<K> original;
    private final RefillProducerOrder<K> order;
    private final Map<K, Long> stock, trialStock;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean force, ignoreTargetStock;
    private final PlanningBudget budget;
    private final String failure;
    private final Set<K> terminal = new LinkedHashSet<>();
    private final Set<K> produced = new HashSet<>();
    private final Map<Integer, List<K>> components = new LinkedHashMap<>();
    private final List<K> boundaryKeys = new ArrayList<>();
    private Iterator<GraphRecipe<K>> recipes;
    private Iterator<Map.Entry<K, Long>> outputs;
    private GraphRecipe<K> producing;
    private Iterator<K> inputs, missing;
    private Iterator<List<K>> groups;
    private Set<K> supplied;
    private CountFunding<K> work;
    private GraphPlan<K> result, proposal;
    private Iterator<Map.Entry<K, BigInteger>> funding;
    private int phase, trial, originalProduced, proposedProduced;
    private long memory, trialMemory;
    private boolean done;
    private int coordinateTrials;
    private boolean coordinateTrial;
    private int anchors;
    private Map<K, Long> requestedSeeds;

    RefillPlanningSearch<K> requestedSeeds(Map<K, Long> seeds) { requestedSeeds = seeds; return this; }

    RefillPlanningSearch(GraphCompiler<K> compiler, GraphPlan<K> original, RefillProducerOrder<K> order,
            Map<K, Long> stock, Set<K> external, Set<String> excluded, boolean force, boolean ignoreTargetStock,
            PlanningBudget budget) {
        this.compiler = compiler; this.original = result = original; this.order = order; this.stock = stock;
        requestedSeeds = original.seeds();
        this.external = external; this.excluded = excluded; this.force = force; this.ignoreTargetStock = ignoreTargetStock;
        this.budget = budget; failure = budget.failureDetail();
        trialStock = ignoreTargetStock && stock.containsKey(original.target()) ?
                PlanningInventory.withAmount(stock, original.target(), BigInteger.ZERO) : stock;
        recipes = compiler.catalog().iterator(); missing = original.missingExact().keySet().iterator();
    }

    boolean step() {
        if (done) return true;
        try {
            budget.checkpoint();
            if (replacement != null) {
                if (!replacement.rankPaid()) return false;
                result = replacement.result();
                closeReplacement();
                if (tightened) {
                    // A single production lot can also be unlocked by one
                    // cheaper upstream loan. Keep the whole paid archive
                    // while comparing that alternative once.
                    if (compareOpening && result.missingExact().size() > 1 &&
                            (!force || result.netProductionVerified()) && checkedOptions(result)) {
                        compareOpening = false;
                        startCanonical();
                    }
                    return false;
                }
                rescheduling = new RefillRescheduling<>(result, stock, external, force, ignoreTargetStock,
                        compiler.mode() == GraphMode.FULL ? compiler.verificationCatalog() : compiler.catalog(), excluded, budget)
                        .graphMode(compiler.mode());
                return false;
            }
            if (opening != null) {
                if (!opening.step()) return false;
                var next = opening.result();
                if (next != null) {
                    memory += opening.takeCharge();
                    result = approved = next;
                    closeOpening();
                    checkedOptions.add(next);
                    if (next.feasible()) return finish();
                    tightened = true;
                    prior = original;
                    proposal = next;
                    priorStart = checkedOptions.size();
                    importPrior = new RefillWitnessCheck<>(compiler, trialStock, external, requestedSeeds, excluded, force, budget);
                    return false;
                }
                closeOpening();
                startCanonical();
                return false;
            }
            // Finishing a fixed word includes restoring the original input
            // bindings and pricing every debit. No new trial is admitted.
            if (rescheduling != null) {
                if (!rescheduling.step()) return false;
                result = rescheduling.result();
                rescheduling.close(); rescheduling = null;
                // Rebuilding a cyclic bill is only another verified candidate.
                // The original terminal-boundary solver must still get its turn.
                return false;
            }
            if (canonical != null || importPrior != null || canonicalSelection != null) return rebuild();
            if (work != null) {
                if (!work.step()) return false;
                proposal = work.result();
                if (proposal == null) { endTrial(); return false; }
                memory += work.takeCharge();
                work.close(); work = null;
                funding = proposal.missingExact().entrySet().iterator();
                proposedProduced = 0;
                increasesSeedDeficit = false;
                phase = 4;
            }
            do {
                budget.check();
                switch (phase) {
                    case 0 -> {
                        if (missing.hasNext()) {
                            K key = missing.next();
                            var node = order == null ? null : order.get(key);
                            // Returning a reusable item is not a producer of
                            // new stock and cannot justify another supply solve.
                            if (node != null && !node.sources.isEmpty()) {
                                originalProduced++;
                                if (node.cycle) {
                                    reserve(96);
                                    components.computeIfAbsent(node.componentId, ignored -> new ArrayList<>()).add(key);
                                    boundaryKeys.add(key);
                                }
                            }
                        } else if (originalProduced == 0) return finish();
                        else {
                            phase = 1;
                        }
                    }
                    case 1 -> {
                        // Returning a tool does not manufacture another tool.
                        // Index positive net outputs once, with bounded steps,
                        // including excluded sources so they are not mislabelled
                        // as true terminal materials.
                        if (outputs != null && outputs.hasNext()) {
                            var entry = outputs.next();
                            if (!excluded.contains(producing.id()) &&
                                    entry.getValue() > producing.inputs().getOrDefault(entry.getKey(), 0L)) {
                        if (produced.add(entry.getKey())) reserve(64);
                            }
                        } else if (recipes.hasNext()) {
                            producing = recipes.next(); outputs = producing.outputs().entrySet().iterator();
                        } else {
                            producing = null; outputs = null; recipes = compiler.catalog().iterator(); phase = 5;
                            // The boundary traversal may not have visited keys
                            // of an alternative bill. Use the complete positive
                            // producer index for a comparison independent of
                            // traversal order and the remaining work slice.
                            if (startOpening() || startCanonical()) return false;
                        }
                    }
                    case 5 -> {
                        if (inputs != null && inputs.hasNext()) {
                            K key = inputs.next();
                            if (!external.contains(key) && !terminal.contains(key) && !produced.contains(key)) {
                                reserve(96); terminal.add(key);
                            }
                        } else if (recipes.hasNext()) inputs = recipes.next().inputs().keySet().iterator();
                        else {
                            recipes = null; inputs = null; phase = 2;
                            if (tightened) return finish();
                            refreshBoundaries();
                            coordinateTrials = result.missingExact().size() > 1 ? boundaryKeys.size() : 0;
                            for (var choices : components.values()) {
                                budget.check();
                                anchors = Math.max(anchors, choices.size());
                            }
                        }
                    }
                    case 2 -> {
                        if (trial > coordinateTrials + anchors) return finish();
                        coordinateTrial = trial < coordinateTrials;
                        if (coordinateTrial && !result.missingExact().containsKey(boundaryKeys.get(trial))) {
                            trial++; break;
                        }
                        trialMemory = memory;
                        reserve(128L + 96L * terminal.size());
                        supplied = new LinkedHashSet<>();
                        inputs = terminal.iterator();
                        missing = coordinateTrial ? result.missingExact().keySet().iterator() : null;
                        groups = components.values().iterator();
                        phase = 3;
                    }
                    case 3 -> {
                        int boundaryTrial = trial - coordinateTrials;
                        if (inputs.hasNext()) {
                            supplied.add(inputs.next());
                        } else if (coordinateTrial && missing.hasNext()) {
                            K key = missing.next();
                            if (!key.equals(boundaryKeys.get(trial)) && !key.equals(original.target())) {
                                reserve(96);
                                supplied.add(key);
                            }
                        } else if (boundaryTrial > 0 && groups.hasNext()) {
                            var choices = groups.next();
                            reserve(96);
                            supplied.add(choices.get((boundaryTrial - 1) % choices.size()));
                        } else {
                            if (supplied.isEmpty()) { endTrial(); break; }
                            work = coordinateTrial ?
                                    CountFunding.prefix(compiler, result, boundaryKeys.get(trial), trialStock,
                                            requestedSeeds, external, supplied, excluded, force, budget) :
                                    CountFunding.terminals(compiler, result, trialStock, requestedSeeds,
                                            external, supplied, excluded, force, budget);
                            return false;
                        }
                    }
                    case 4 -> {
                        if (funding.hasNext()) {
                            var entry = funding.next(); K key = entry.getKey();
                            if (produced.contains(key)) proposedProduced++;
                            if ((requestedSeeds.containsKey(key) || result.seeds().containsKey(key)) &&
                                    entry.getValue().compareTo(result.missingExact().getOrDefault(key, BigInteger.ZERO)) > 0)
                                increasesSeedDeficit = true;
                        } else {
                            // Different keys have no common price. Prefer a
                            // terminal boundary on an incomparable trade, and
                            // compare possible improvements even when full.
                            int currentProduced = 0;
                            for (var key : result.missingExact().keySet()) {
                                budget.check();
                                if (produced.contains(key)) currentProduced++;
                            }
                            // Collapsing several final reserves onto one seed through a
                            // lossy chain can multiply its loan at every step. Keep the
                            // trade available without promoting it on key count alone.
                            var deficits = proposal.missingExact();
                            boolean concentrated = !increasesSeedDeficit && proposedProduced < currentProduced &&
                                    deficits.size() <= result.missingExact().size();
                            preferCandidate = deficits.isEmpty() || concentrated || proposedProduced == 0 && currentProduced > 0;
                            if (!preferCandidate && !retainTrades && deficits.size() > result.missingExact().size()) {
                                endTrial(); break;
                            }
                            beginComparison();
                            phase = 6;
                            return false;
                        }
                    }
                    case 6 -> {
                        boolean published = comparing.step();
                        var selected = comparing.result();
                        // While still ranking, keep the full old archive until a
                        // new primary has actually been verified and selected.
                        if (published || selected.steps() != result.steps()) result = selected;
                        if (!published) return false;
                        comparing.close();
                        comparing = null;
                        if (result.steps() == proposal.steps()) {
                            budget.note("refill_boundary_search", "verified; missing_keys=" + proposal.missingExact().size() +
                                    "; produced_boundaries=" + proposedProduced + "; original_missing=" + original.missingExact().size());
                            if (coordinateTrial && !result.feasible()) { trialMemory = memory; endTrial(); return false; }
                            return finish();
                        }
                        for (var option : result.alternatives()) {
                            if (option.steps() == proposal.steps()) trialMemory = memory;
                        }
                        endTrial();
                    }
                    default -> throw new IllegalStateException("Refill search phase " + phase);
                }
            } while (budget.continueTurn());
            return false;
        } catch (PlanningBudget.Exhausted exhausted) { budget.failureDetail(failure); return finish(); }
    }

    private boolean startOpening() {
        // Never project an assumed startup quantity into a proof or a cache.
        if (!retainTrades || components.isEmpty() ||
                boundaryKeys.size() != original.missingExact().size() || compiler.mode() != GraphMode.FULL ||
                stock.containsKey(original.target()) || external.contains(original.target())) return false;
        var options = compiler.producers(original.target());
        if (options.size() != 1) return false;
        var entry = options.get(0);
        if (boundaryKeys.size() > entry.inputs().size() || excluded.contains(entry.id())) return false;
        compareOpening = entry.executionOutputs().getOrDefault(original.target(), 0L) >= original.amount();
        opening = CountFunding.entry(compiler, original, entry, trialStock, external, requestedSeeds, excluded, force, budget);
        return true;
    }

    private void closeOpening() {
        if (opening != null) { opening.close(); opening = null; }
    }

    private boolean startCanonical() {
        if (!retainTrades || components.isEmpty()) return false;
        // This is a fresh production word. Only explicit final reserves
        // apply across words. FULL computes its own startup requirements.
        canonical = MissingMaterialExpansion.fromRequest(compiler, original.target(), original.amount(),
                stock, external, requestedSeeds, excluded, original.preserveSeeds(), force, budget)
                .refineSources(false).refineCycles(true).deferDiagnostics();
        return true;
    }

    private boolean rebuild() {
        if (canonicalSelection == null && importPrior == null) {
            if (canonicalDeficits == null) {
                if (!canonical.step()) return false;
                if (canonical.result() == null) return finish();
                canonicalDeficits = new RefillDeficitNormalization<>(canonical.result(), stock, external,
                        ignoreTargetStock, budget).recheckOptions(new RefillWitnessCheck<>(
                                compiler, trialStock, external, requestedSeeds, excluded, force, budget));
            }
            boolean archived;
            try {
                archived = canonicalDeficits.step();
            } finally {
                // A reservation for the next member or the finished
                // list can fail after a new verified prefix exists.
                publishCanonicalPrefix();
            }
            if (result.feasible()) return finish();
            if (!archived) return false;
            canonicalDeficits.close(); canonicalDeficits = null;
            if (proposal == null) return finish();
            if (tightened) {
                // Both opening and previous archive have already completed
                // reprice() against this very inventory, catalog and order.
                canonicalSelection = new RefillPreviewSelection<>(prior, proposal, budget, produced, stock);
            } else {
                priorStart = checkedOptions.size();
                importPrior = new RefillWitnessCheck<>(compiler, trialStock, external, requestedSeeds, excluded, force, budget);
            }
        }
        if (importPrior != null) {
            // Promotion can demote the primary into the alternative
            // list. It needs the very same receipt as an incoming option.
            var subject = priorAt < 0 ? prior : prior.alternatives().get(priorAt);
            if (!importPrior.reprice(subject)) return false;
            if (importPrior.accepted() && original.target().equals(subject.target()) &&
                    original.amount() == subject.amount() && original.preserveSeeds() == subject.preserveSeeds()) {
                checkedOptions.add(subject);
                // The original archive can still contain unexamined
                // rows. Only transfer the one word just approved.
                if (approved != null)
                    approved = RefillPublication.interrupted(approved, subject.alternatives().isEmpty() ?
                            subject : subject.withAlternatives(List.of()), budget);
            } else rejectedPrior = true;
            importPrior.reset();
            var admitted = checkedOptions.subList(priorStart, checkedOptions.size());
            if (rejectedPrior) result = admitted.isEmpty() ? proposal :
                    RefillPublication.interrupted(proposal, admitted.get(0)
                            .withAlternatives(admitted.subList(1, admitted.size())), budget);
            if (++priorAt < prior.alternatives().size()) return false;
            importPrior = null;
            if (admitted.isEmpty()) return finish();
            if (rejectedPrior) prior = admitted.get(0).withAlternatives(admitted.subList(1, admitted.size()));
            canonicalSelection = new RefillPreviewSelection<>(prior, proposal, budget,
                    produced, stock);
        }
        if (!canonicalSelection.step()) return false;
        // Preference orders the leaders only. A losing leader can
        // carry cheaper, independent trades under another supply.
        merge(prior, proposal, canonicalSelection.result());
        shown = prior = null;
        if (canonical != null) canonical.close();
        canonical = null; canonicalSelection = null; proposal = null;
        return false;
    }

    private void publishCanonicalPrefix() {
        var next = canonicalDeficits.result();
        if (next == null || next == shown) return;
        if (prior == null) {
            prior = result;
            memory += canonical.takeResultCharge();
        }
        memory += canonicalDeficits.takeResultCharge();
        shown = next;
        proposal = next.feasible() ? next : GraphPlan.ownedRefill(next, next.steps(), next.recipes(),
                next.initialExact(), next.missingExact(), original.result(), budget.nodes())
                .withMissingSourcesFrom(next).withAlternatives(next.alternatives());
        checkedOptions.clear();
        if (tightened) {
            checkedOptions.add(prior);
            checkedOptions.addAll(prior.alternatives());
        }
        if (!force || proposal.netProductionVerified()) {
            checkedOptions.add(proposal);
            approved = proposal;
        }
        checkedOptions.addAll(next.alternatives());
        // Keep previously published options on their own primary until
        // each has its own receipt. Do not use that provisional union to
        // approve a new binding, a price change or a manufacturing proof.
        if (next.feasible() && approved == proposal) result = proposal;
        else if (!next.feasible() && approved == proposal) {
            result = RefillPublication.interrupted(prior, proposal, budget);
            if (tightened) approved = result;
        }
    }

    private void merge(GraphPlan<K> previous, GraphPlan<K> offer, GraphPlan<K> winner) {
        replacement = RefillPublication.merge(previous, offer, winner, budget);
        result = replacement.result();
        approved = null;
        reserve(128L + 32L * (1L + previous.alternatives().size() + offer.alternatives().size()));
    }

    private void closeReplacement() {
        if (importPrior != null) { importPrior.reset(); importPrior = null; }
        if (replacement != null) { replacement.close(); replacement = null; }
    }

    private void beginComparison() {
        comparing = new RefillPublication<>(result, proposal, budget);
        comparing.recheck(new RefillWitnessCheck<>(compiler, trialStock, external, requestedSeeds, excluded, force, budget));
        if (preferCandidate) comparing.preferProposal();
        comparing.restorePrior();
    }

    private void refreshBoundaries() {
        // Canonical reconstruction or rescheduling may replace the bill. Old
        // keys must neither dilute live coordinate quotas nor become anchors.
        long bytes = 96L * boundaryKeys.size();
        boundaryKeys.clear(); components.clear();
        budget.release(bytes); memory -= bytes;
        for (K key : result.missingExact().keySet()) {
            budget.check();
            var node = order == null ? null : order.get(key);
            if (node != null && node.cycle && !node.sources.isEmpty()) {
                reserve(96); boundaryKeys.add(key);
                components.computeIfAbsent(node.componentId, ignored -> new ArrayList<>()).add(key);
            }
        }
    }

    private void endTrial() {
        if (work != null) { work.close(); work = null; }
        if (comparing != null) { comparing.close(); comparing = null; }
        proposal = null; funding = null; supplied = null; inputs = null; missing = null; groups = null;
        budget.release(memory - trialMemory); memory = trialMemory;
        trial++; phase = 2;
    }
    private boolean finish() {
        closeOpening();
        if (work != null) { work.close(); work = null; }
        if (rescheduling != null) { result = rescheduling.result(); rescheduling.close(); rescheduling = null; }
        if (canonical != null) { canonical.close(); canonical = null; }
        if (canonicalDeficits != null) { canonicalDeficits.close(); canonicalDeficits = null; }
        canonicalSelection = null; closeReplacement();
        budget.failureDetail(failure);
        done = true;
        return true;
    }
    // The caller can be interrupted without a further verification slice.
    // Export the admitted subset when an earlier view is still being priced.
    GraphPlan<K> publication() {
        var current = result();
        if (approved == null || current.feasible()) return current;
        // The primary supplied by this expansion is already in its own
        // request domain. It can carry a verified prefix before re-import.
        if (PlanRetention.sameWitness(original, current) &&
                (!force || current.netProductionVerified()) && checkedOptions(current)) return current;
        return approved;
    }

    boolean checkedOptions(GraphPlan<K> plan) {
        return PlanRetention.coversOptions(checkedOptions, plan);
    }

    GraphPlan<K> result() { return rescheduling == null ? result : rescheduling.result(); }
    private void reserve(long bytes) { budget.reserve(bytes); memory += bytes; }
    public void close() {
        closeOpening();
        if (comparing != null) { comparing.close(); comparing = null; }
        if (work != null) work.close(); work = null;
        if (canonical != null) canonical.close(); canonical = null; canonicalSelection = null;
        if (canonicalDeficits != null) { canonicalDeficits.close(); canonicalDeficits = null; }
        if (rescheduling != null) { rescheduling.close(); rescheduling = null; }
        closeReplacement();
        budget.release(memory); memory = 0;
    }
}
