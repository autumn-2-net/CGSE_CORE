// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Incremental regional proposals. The complete witness is verified in the enclosing graph. */
public final class RegionSelection<K> implements AutoCloseable {
    public record Choice<K>(PlanStep body, SequenceSummary<K> summary, BigInteger runs, Map<K, Long> seeds) {}

    private final GraphCompiler.Region<K> region;
    private final Map<K, BigInteger> demand;
    private final Map<K, Long> stock;
    private Map<K, Long> catalystStock;
    private Map<K, Long> seedCredits = Map.of();
    private final K target;
    private final long amount;
    private final boolean preserve, forceTarget;
    private final PlanningBudget budget;
    private final Set<K> external;
    private final Map<String, GraphRecipe<K>> byId = new LinkedHashMap<>();
    private final Set<K> produced = new LinkedHashSet<>();
    private enum Stage { INDEX, ROTATE, BUILD, SUMMARY, SCALE, STARTUP, DEBIT, TAIL, ORDER, SINGLE, DONE }
    private Stage phase = Stage.INDEX;
    private int index, order;
    private int missing;
    private BigInteger runs;
    private List<PlanStep> children;
    private PlanStep body;
    private SummaryComputation<K> computation;
    private SequenceSummary<K> summary;
    private SequenceSummary<K> unitSummary;
    private Iterator<K> keys;
    private BigInteger count;
    private BigInteger unitProduced;
    private boolean consumeTargetSeed;
    private Map<K, Long> reserve;
    private boolean possible, needsWork;
    private Choice<K> best;
    private Choice<K> fundedStartup;
    private PlanPreference<K> preference;
    private CatalystPolicy catalystPolicy = CatalystPolicy.MINIMAL;
    private boolean scaled;
    private int workingCopies = 1;
    private RegionOrder<K> ordering;
    private List<GraphRecipe<K>> preferredOrder;
    private AnytimeQueue frontier;
    private AnytimeQueue.Ticket orderTicket, countTicket, periodTicket;
    private Choice<K> counted;
    private boolean complete;
    private RegionCounts<K> counts;
    private UniqueRegionPeriod<K> period;
    private RegionSelection<K> single;
    private boolean triedSingles;
    private boolean singlesFirst;
    private RegionBootstrap<K> bootstrap;
    private boolean regionScout;

    RegionSelection<K> scoutRegions(boolean enabled) {
        if (phase != Stage.INDEX || index != 0) throw new IllegalStateException("Region search already started");
        regionScout = enabled;
        return this;
    }

    /** Explicit final reserves are already included in the incoming demand. */
    RegionSelection<K> seedCredits(Map<K, Long> credits) {
        if (phase != Stage.INDEX || index != 0) throw new IllegalStateException("Region search already started");
        seedCredits = credits;
        return this;
    }

    private long extraSeed(K key, long seed) { return Math.max(0, seed - seedCredits.getOrDefault(key, 0L)); }

    public RegionSelection(GraphCompiler.Region<K> region, Map<K, BigInteger> demand, Map<K, Long> stock,
                           K target, long amount, boolean preserve, boolean forceTarget, Set<K> external, PlanningBudget budget, CatalystPolicy policy, Map<K, Long> catalystStock) {
        this(region, demand, stock, target, amount, preserve, forceTarget, external, budget);
        catalystPolicy = policy;
        this.catalystStock = catalystStock;
    }

    public RegionSelection(GraphCompiler.Region<K> region, Map<K, BigInteger> demand, Map<K, Long> stock,
                           K target, long amount, boolean preserve, boolean forceTarget, PlanningBudget budget) {
        this(region, demand, stock, target, amount, preserve, forceTarget, Set.of(), budget);
    }

    public RegionSelection(GraphCompiler.Region<K> region, Map<K, BigInteger> demand, Map<K, Long> stock,
                           K target, long amount, boolean preserve, boolean forceTarget, Set<K> external, PlanningBudget budget) {
        this.region = region;
        this.demand = demand;
        this.stock = stock;
        this.catalystStock = stock;
        this.target = target;
        this.amount = amount;
        this.preserve = preserve;
        this.forceTarget = forceTarget;
        this.budget = budget;
        this.external = external;
    }

    RegionSelection<K> allowTargetSeedConsumption(boolean allow) {
        if (phase != Stage.INDEX) throw new IllegalStateException("Region search already started");
        consumeTargetSeed = allow;
        return this;
    }

    public boolean step() {
        if (complete) return true;
        if (bootstrap != null) {
            if (!bootstrap.step()) return false;
            best = bootstrap.result();
            bootstrap.close();
            bootstrap = null;
            return completed();
        }
        if (frontier == null) {
            if (!advanceOrder()) return false;
            return finish();
        }
        var ticket = frontier.select();
        if (ticket == null) {
            if (counted != null && (best == null || !regionFunded(best) &&
                    (!deliberateCopies() || !missingSeed(best)))) {
                if (regionFunded(counted)) best = counted;
                else consider(counted);
            }
            return finish();
        }
        try (var turn = ticket.begin()) {
            if (ticket == periodTicket) {
                if (period == null) period = new UniqueRegionPeriod<>(region.recipes(), byId, demand, stock, external,
                        target, amount, preserve, forceTarget, budget).cyclicComponent()
                        .parallel(catalystPolicy, catalystStock).ratesOnly(deliberateCopies());
                if (!period.step()) {
                    // The first demand on each producer is a single structural
                    // pass. Share service as soon as it has to revisit one.
                    if (period.feedback()) startAlternatives();
                    return false;
                }
                var proposal = period.result();
                period.close();
                period = null;
                ticket.finish();
                if (proposal == null) {
                    startAlternatives();
                    return false;
                }
                best = proposal;
                return finish();
            }
            if (ticket == countTicket) {
                if (counts == null) counts = new RegionCounts<>(region.recipes(), byId, demand, stock, external,
                        target, amount, forceTarget && produced.contains(target), preserve, budget).seedCredits(seedCredits);
                if (!counts.step()) return false;
                counted = counts.result();
                counts.close();
                counts = null;
                ticket.finish();
                if (counted == null || deliberateCopies() || !regionFunded(counted)) return false;
                best = counted;
                return finish();
            }
            if (!advanceOrder()) return false;
            ticket.finish();
            if (best == null || !regionFunded(best)) return false;
            return finish();
        }
    }

    private boolean completed() {
        complete = true;
        return true;
    }

    private boolean missingSeed(Choice<K> choice) {
        for (var seed : choice.seeds().entrySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            if (!external.contains(seed.getKey()) &&
                    PlanningInventory.exactAmount(stock, seed.getKey()).compareTo(BigInteger.valueOf(seed.getValue())) < 0)
                return true;
        }
        return false;
    }

    private boolean deliberateCopies() {
        return preserve && catalystPolicy.parallelism() > 1;
    }

    private void startOrders() {
        phase = Stage.ROTATE;
        if (waves != null || !region.cyclic() || region.recipes().size() == 1) return;
        // The full-support order, balanced counts and unique-period replay
        // offer candidates independently. None can reject another support.
        frontier = new AnytimeQueue(budget);
        if (!regionScout && seedCredits.isEmpty())
            periodTicket = frontier.optional(UniqueRegionPeriod.class, "graph.region.period");
        if (periodTicket == null) startAlternatives();
    }

    private void startAlternatives() {
        if (orderTicket != null) return;
        orderTicket = frontier.add(this, "graph.region.order");
        countTicket = frontier.optional(RegionCounts.class, "graph.region.counts");
        // Two rotations already cover both orders of a pair.
        if (region.recipes().size() > 2) phase = Stage.ORDER;
    }

    private GraphRecipeCatalog<?> startupSources;
    void startupSources(GraphRecipeCatalog<?> sources) { startupSources = sources; }

    private CatalystWaves<K> waves;

    /** Try the paid route once, without starting another order search. */
    void regroup(CatalystWaves<K> schedule) {
        waves = schedule;
        var order = schedule.order(region);
        if (order.size() != region.recipes().size()) phase = Stage.DONE;
        else preferredOrder = order;
    }

    private boolean advanceOrder() {
        budget.check();
        budget.phase(PlanningBudget.Phase.SOLVE);
        List<GraphRecipe<K>> recipes = region.recipes();
        switch (phase) {
            case INDEX -> {
                if (index < recipes.size()) {
                    GraphRecipe<K> recipe = recipes.get(index++);
                    byId.put(recipe.id(), recipe);
                    produced.addAll(recipe.outputs().keySet());
                } else startOrders();
            }
            case ROTATE -> {
                children = new ArrayList<>();
                unitProduced = BigInteger.ZERO;
                scaled = false;
                workingCopies = 1;
                index = 0;
                phase = Stage.BUILD;
            }
            case BUILD -> {
                if (index < recipes.size()) {
                    int trial = order - (preferredOrder == null ? 0 : 1);
                    GraphRecipe<K> recipe = trial < 0 ? preferredOrder.get(index) :
                            recipes.get((index - trial + recipes.size()) % recipes.size());
                    children.add(new PlanStep.Batch(recipe.id(), 1));
                    unitProduced = unitProduced.add(BigInteger.valueOf(recipe.executionOutputs().getOrDefault(target, 0L)));
                    index++;
                } else {
                    body = children.size() == 1 ? children.get(0) : new PlanStep.Sequence(children);
                    computation = SummaryComputation.borrowed(body, byId, budget);
                    phase = Stage.SUMMARY;
                }
            }
            case SUMMARY -> {
                if (computation.step()) {
                    summary = computation.result();
                    if (!scaled) unitSummary = summary;
                    if (!scaled && region.cyclic()) {
                        scaled = true;
                        workingCopies = (int) Math.min(catalystPolicy.parallelism(), amount);
                        for (K key : produced) if (summary.required(key).signum() > 0) {
                            int allowance = waves == null ? catalystPolicy.maxExtraCopies() : waves.allowance(key);
                            // A closed carrier cannot pay for an extra lane. A
                            // bootstrap excludes these same rows. This limits
                            // the optional grouping, never a growth trial.
                            if (allowance != 0 && startupSources != null && !external.contains(key) &&
                                    summary.delta(key).signum() == 0 && startupSources.onlySourceIn(key, byId)) allowance = 0;
                            workingCopies = (int) Math.min(workingCopies, PlanningInventory.exactAmount(catalystStock, key)
                                    .divide(summary.required(key)).add(BigInteger.valueOf(allowance))
                                    .min(BigInteger.valueOf(Integer.MAX_VALUE)).longValue());
                        }
                        // A productive singleton may spend unreserved copies
                        // during a retry. Its net attempt already priced all
                        // parallel working copies against actual stock.
                        workingCopies = consumeTargetSeed && forceTarget && produced.contains(target) &&
                                recipes.size() == 1 ? 1 : Math.max(1, workingCopies);
                        if (recipes.size() > 1 && workingCopies > 1) {
                            body = parallelBody(workingCopies);
                            computation = SummaryComputation.borrowed(body, byId, budget);
                            return false;
                        }
                    }
                    keys = produced.iterator();
                    count = BigInteger.ZERO;
                    possible = true;
                    needsWork = false;
                    phase = Stage.SCALE;
                }
            }
            case SCALE -> {
                if (keys.hasNext()) {
                    K key = keys.next();
                    // Supply covers working inventory and any retained seed.
                    // Forced output is a separate manufacturing obligation.
                    BigInteger gap = external.contains(key) ? BigInteger.ZERO :
                            demand.getOrDefault(key, BigInteger.ZERO).subtract(PlanningInventory.exactAmount(stock, key));
                    needsWork |= gap.signum() > 0;
                    BigInteger gain = unitSummary.delta(key);
                    if (gain.signum() > 0) count = count.max(CheckedAmounts.ceilDiv(gap, gain));
                    else if (gap.signum() > 0 && summary.required(key).signum() == 0) possible = false;
                } else {
                    // Zero iterations cannot supply a remaining regional
                    // demand. Otherwise a lossy conversion cycle wins as an
                    // apparently free plan before its useful direction is tried.
                    if (count.signum() == 0 && needsWork) possible = false;
                    if (forceTarget && produced.contains(target)) {
                        if (unitSummary.delta(target).signum() <= 0 || unitProduced.signum() == 0) possible = false;
                        // Delivery and seeds are covered by the net-balance
                        // bounds above/below. Forced production counts physical
                        // outputs, allowing a productive bootstrap to consume an
                        // initial target seed. The final rewritten witness must
                        // separately pass ForceCraftProof; gross turnover alone
                        // never certifies an executable forced order.
                        // Explicit and automatic seed reserves remain net
                        // constraints even on an opening-stock retry.
                        else count = count.max(CheckedAmounts.ceilDiv(BigInteger.valueOf(amount),
                                external.contains(target) || consumeTargetSeed && (!preserve || recipes.size() == 1)
                                        ? unitProduced : unitSummary.delta(target)));
                    }
                if (!possible) {
                    // Rotation changes the opening prefix but never the net
                    // vector or gross production of this multiset.
                    if (count.signum() == 0 && needsWork || forceTarget && produced.contains(target) &&
                            (unitSummary.delta(target).signum() <= 0 || unitProduced.signum() == 0)) phase = Stage.DONE;
                    else nextTrial();
                    return orderDone();
                }
                    if (recipes.size() > 1 && count.signum() > 0 && count.compareTo(BigInteger.valueOf(workingCopies)) < 0) {
                        workingCopies = count.intValueExact();
                        body = parallelBody(workingCopies);
                        computation = SummaryComputation.borrowed(body, byId, budget);
                        phase = Stage.SUMMARY;
                        return false;
                    }
                    reserve = new LinkedHashMap<>();
                    keys = produced.iterator();
                    phase = Stage.STARTUP;
                }
            }
            case STARTUP -> {
                if (count.signum() > 0 && region.cyclic() && preserve && keys.hasNext()) {
                    K key = keys.next();
                    if (summary.delta(key).signum() >= 0 && summary.required(key).signum() > 0) {
                        BigInteger requiredSeed = summary.required(key);
                        if (recipes.size() == 1 && workingCopies > 1)
                            requiredSeed = requiredSeed.multiply(BigInteger.valueOf(workingCopies));
                        if (requiredSeed.compareTo(ExactAmounts.LONG_MAX) > 0) {
                            // Extra parallel working stock is optional. Retry
                            // this order with one copy before trying a different
                            // ratio/order; an oversized proposal is not a limit
                            // on the entire request's exact material ledger.
                            if (workingCopies > 1) {
                                workingCopies = 1;
                                body = children.size() == 1 ? children.get(0) : new PlanStep.Sequence(children);
                                computation.close();
                                computation = SummaryComputation.borrowed(body, byId, budget);
                                phase = Stage.SUMMARY;
                            } else nextTrial();
                            return orderDone();
                        }
                        long seed = requiredSeed.longValueExact();
                        reserve.put(key, seed);
                        if (!external.contains(key) && summary.delta(key).signum() > 0) {
                            BigInteger gap = demand.getOrDefault(key, BigInteger.ZERO).add(BigInteger.valueOf(extraSeed(key, seed)))
                                    .subtract(PlanningInventory.exactAmount(stock, key));
                            count = count.max(CheckedAmounts.ceilDiv(gap, unitSummary.delta(key)));
                        }
                    }
                } else {
                    runs = count;
                    if (recipes.size() > 1 && workingCopies > 1) {
                        BigInteger full = runs.divide(BigInteger.valueOf(workingCopies));
                        long tail = runs.remainder(BigInteger.valueOf(workingCopies)).longValueExact();
                        if (tail != 0) {
                            // Parallelism changes grouping, never the required number
                            // of cycles. A partial last wave must not charge a full
                            // wave's raw materials or force an allocation search.
                            List<PlanStep> waves = new ArrayList<>();
                            if (full.signum() > 0) waves.add(PlanStep.repeat(body, full));
                            waves.add(parallelBody(tail));
                            body = new PlanStep.Sequence(waves);
                            computation = SummaryComputation.borrowed(body, byId, budget);
                            runs = BigInteger.ONE;
                            phase = Stage.TAIL;
                            return false;
                        }
                        runs = full;
                    }
                    beginValidation();
                }
            }
            case DEBIT -> {
                if (keys.hasNext()) {
                    K key = keys.next();
                    BigInteger required = runs.signum() == 0 ? BigInteger.ZERO : summary.required(key)
                            .add(summary.delta(key).negate().max(BigInteger.ZERO).multiply(runs.subtract(BigInteger.ONE)));
                    BigInteger deficit = required.subtract(PlanningInventory.exactAmount(stock, key));
                    if (!external.contains(key) && deficit.signum() > 0) {
                        missing++;
                    }
                } else {
                    var choice = new Choice<>(body, summary, runs, PlanningInventory.orderedCopy(reserve));
                    if (waves != null) { best = choice; phase = Stage.DONE; return true; }
                    consider(choice);
                    if (missing == 0 || fundedStartup != null) phase = Stage.DONE;
                    else nextTrial();
                }
            }
            case TAIL -> {
                if (computation.step()) {
                    summary = computation.result();
                    beginValidation();
                }
            }
            case ORDER -> {
                if (ordering == null) ordering = new RegionOrder<>(recipes, produced, stock, external, budget);
                if (ordering.step()) {
                    preferredOrder = ordering.result();
                    // An unstartable full support makes individual directions
                    // promising. Neither it nor a failed direction prunes the other.
                    singlesFirst = preferredOrder == null && ordering.blockedSupport();
                    ordering.close();
                    ordering = null;
                    phase = singlesFirst ? Stage.SINGLE : Stage.ROTATE;
                    triedSingles = singlesFirst;
                    index = 0;
                }
            }
            case SINGLE -> {
                if (index >= recipes.size()) {
                    phase = singlesFirst ? Stage.ROTATE : Stage.DONE;
                    return orderDone();
                }
                if (single == null) {
                    GraphRecipe<K> recipe = recipes.get(index);
                    if (forceTarget && produced.contains(target) && RecipeCountModel.change(recipe, target) <= 0) {
                        index++;
                        return false;
                    }
                    single = new RegionSelection<>(new GraphCompiler.Region<>(List.of(recipe),
                            !Collections.disjoint(recipe.inputs().keySet(), recipe.outputs().keySet())), demand, stock,
                            target, amount, preserve, forceTarget, external, budget, catalystPolicy, catalystStock)
                            .seedCredits(seedCredits).scoutRegions(regionScout);
                }
                if (!single.step()) return false;
                Choice<K> choice = single.result();
                single.close();
                single = null;
                index++;
                if (choice != null && choice.runs().signum() > 0 &&
                        (!forceTarget || !produced.contains(target) || choice.summary().delta(target).signum() > 0) &&
                        produced.stream().allMatch(key -> demand.getOrDefault(key, BigInteger.ZERO).compareTo(PlanningInventory.exactAmount(stock, key)) <= 0 ||
                                choice.summary().delta(key).signum() > 0 || choice.summary().required(key).signum() > 0)) {
                    // A conversion cycle need not run every recipe. A single
                    // direction can be a valid funded preview even when a full
                    // traversal has zero net gain. The caller proves missing
                    // stock independently and verifies the complete program.
                    consider(choice);
                    if (fundedStartup != null) phase = Stage.DONE;
                }
            }
            case DONE -> {
                return true;
            }
        }
        return orderDone();
    }

    private boolean orderDone() {
        if (phase != Stage.DONE) return false;
        if (frontier == null || triedSingles || best != null && regionFunded(best)) return true;
        triedSingles = true;
        phase = Stage.SINGLE;
        index = 0;
        return false;
    }

    private boolean finish() {
        closeTrials();
        if (waves != null) return completed();
        // Keep the ordinary material preference and exact ratio repair first.
        // If their chosen parallel seed loan cannot start, an already funded
        // ordering must survive incomparable upstream-feed costs. That feed is
        // expanded by the enclosing graph; the original seed policy is retained.
        if (fundedStartup != null && best != null && !regionFunded(best) && missingSeed(best)) {
            best = fundedStartup;
            preference = null;
        }
        // Parallel working copies are a separate, deliberate recovery contract.
        // Only the minimum-startup strategy may shrink its seed set here.
        if (preserve && catalystPolicy.parallelism() == 1 && best != null && best.runs().signum() > 0 &&
                region.cyclic() && missingSeed(best) && RegionBootstrap.enabled(budget)) {
            bootstrap = new RegionBootstrap<>(byId, produced, best, stock, external, budget);
            return false;
        }
        return completed();
    }

    private boolean regionFunded(Choice<K> choice) {
        if (choice == fundedStartup) return true;
        BigInteger runs = choice.runs(), preceding = runs.subtract(BigInteger.ONE).max(BigInteger.ZERO);
        for (K key : produced) {
            budget.check();
            if (external.contains(key)) continue;
            BigInteger delta = choice.summary().delta(key);
            BigInteger prefix = runs.signum() == 0 ? BigInteger.ZERO : choice.summary().required(key)
                    .add(delta.negate().max(BigInteger.ZERO).multiply(preceding));
            BigInteger goal = demand.getOrDefault(key, BigInteger.ZERO).add(BigInteger.valueOf(extraSeed(key, choice.seeds().getOrDefault(key, 0L))));
            if (prefix.max(goal.subtract(delta.multiply(runs))).compareTo(PlanningInventory.exactAmount(stock, key)) > 0) return false;
        }
        return true;
    }

    private void consider(Choice<K> choice) {
        if (fundedStartup == null && regionFunded(choice)) fundedStartup = choice;
        if (best != null && preference == null) preference = PlanPreference.of(best, produced, demand, stock, external, seedCredits, budget);
        if (preference != null && cannotPreferStartup(choice)) return;
        PlanPreference<K> next = PlanPreference.of(choice, produced, demand, stock, external, seedCredits, budget);
        // When resource vectors are incomparable, retain the existing startup
        // policy: prefer topping up a known catalyst to introducing an absent
        // catalyst type. This is a choice heuristic, never a dominance proof.
        if (best == null || next.preferredTo(preference) || !preference.preferredTo(next) &&
                next.absentRequirements(produced, stock) < preference.absentRequirements(produced, stock)) {
            best = choice;
            preference = next;
        }
    }

    private boolean cannotPreferStartup(Choice<K> choice) {
        int absent = 0;
        boolean largerDeficit = false;
        BigInteger runs = choice.runs(), preceding = runs.subtract(BigInteger.ONE).max(BigInteger.ZERO);
        for (K key : produced) {
            budget.check();
            if (external.contains(key)) continue;
            BigInteger delta = choice.summary().delta(key);
            BigInteger prefix = runs.signum() == 0 ? BigInteger.ZERO : choice.summary().required(key)
                    .add(delta.negate().max(BigInteger.ZERO).multiply(preceding));
            BigInteger goal = demand.getOrDefault(key, BigInteger.ZERO).add(BigInteger.valueOf(extraSeed(key, choice.seeds().getOrDefault(key, 0L))));
            BigInteger deficit = prefix.max(goal.subtract(delta.multiply(runs)))
                    .subtract(PlanningInventory.exactAmount(stock, key)).max(BigInteger.ZERO);
            largerDeficit |= deficit.compareTo(preference.missing(key)) > 0;
            if (deficit.signum() > 0 && stock.getOrDefault(key, 0L) == 0) absent++;
        }
        // One worse deficit already rules out vector improvement. Only the
        // explicit catalyst-startup tie-break can still select this ordering.
        return largerDeficit && absent >= preference.absentRequirements(produced, stock);
    }

    private PlanStep parallelBody(long copies) {
        List<PlanStep> parallel = new ArrayList<>();
        for (PlanStep child : children) {
            PlanStep.Batch batch = (PlanStep.Batch) child;
            parallel.add(new PlanStep.Batch(batch.recipe(), CheckedAmounts.multiply(batch.runs(), copies)));
        }
        return new PlanStep.Sequence(parallel);
    }

    private void beginValidation() {
        keys = produced.iterator();
        missing = 0;
        phase = Stage.DEBIT;
    }

    private void nextTrial() {
        if (waves != null) { phase = Stage.DONE; return; }
        int rotations = region.recipes().size() + (preferredOrder == null ? 0 : 1);
        phase = ++order < rotations ? Stage.ROTATE : Stage.DONE;
    }

    public Choice<K> result() {
        if (!complete) throw new IllegalStateException("Region search is incomplete");
        return best;
    }

    private void closeTrials() {
        if (frontier != null) frontier.finish();
        if (computation != null) computation.close();
        computation = null;
        if (ordering != null) ordering.close();
        ordering = null;
        if (period != null) period.close();
        period = null;
        if (counts != null) counts.close();
        counts = null;
        if (single != null) single.close();
        single = null;
    }

    @Override
    public void close() {
        closeTrials();
        if (bootstrap != null) bootstrap.close();
        bootstrap = null;
    }
}
