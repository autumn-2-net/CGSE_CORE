// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Resumable final witness verification, including every prefix with exact totals. */
public final class PlanVerification<K> implements AutoCloseable {

    /** Reuse arithmetic only for the same immutable word and the same
     * per-id bindings. The consumer still checks the inventory and goals. */
    record Fold<K>(PlanStep word, Map<String, GraphRecipe<K>> bindings, SequenceSummary<K> summary, long bytes) {
        static long bytesOf(SequenceSummary<?> summary) {
            return 128L * (1L + summary.required().size() + summary.delta().size() + summary.peak().size());
        }

        PlanVerification<K> verify(GraphPlan<K> funded, PlanningBudget budget) {
            if (word != funded.steps() || bindings != funded.recipes()) return PlanVerification.delivery(funded, budget, true);
            if (summary.delta(funded.target()).compareTo(BigInteger.valueOf(funded.amount())) >= 0)
                return PlanVerification.refillFolded(funded, budget, word, summary);
            return PlanVerification.folded(funded, budget, word, summary);
        }
    }

    private final GraphPlan<K> plan;
    private final PlanningBudget budget;
    private final SummaryComputation<K> computation;
    private PlanCountComputation counts;
    private Map<String, BigInteger> multiplicities;
    private SequenceSummary<K> summary;
    private Iterator<K> keys;
    private Iterator<Map.Entry<String, BigInteger>> patterns;
    private Iterator<Map.Entry<K, Long>> outputs;
    private BigInteger runs, targetDelta;
    private enum Output { NONE, FORCED, ALL }
    private final Output output;
    private Map<K, BigInteger> totals;
    private enum Check { SUMMARY, PREFIX, COUNT, PRODUCTION, DONE, RETIRED }
    private Check check = Check.SUMMARY;
    private boolean checkingSeeds, exactTarget, loansListed = true;

    public PlanVerification(GraphPlan<K> plan, PlanningBudget budget) {
        this(plan, budget, null);
    }

    // A prefix can discharge the requested quantity from existing stock.
    // Only positive but insufficient net gain needs a separate gross-output
    // proof for a forced delivery. Public callers still receive all totals.
    static <K> PlanVerification<K> delivery(GraphPlan<K> plan, PlanningBudget budget, boolean force) {
        return new PlanVerification<>(plan, budget, null, force ? Output.FORCED : Output.NONE, Map.of());
    }

    /** Lower bound for delivery() with a fresh fold. The root needs a
     * transition, and verifyKeys visits the target, seeds and final sentinel.
     * Look up only the leading batch of an existing word. Its debit and credit
     * ports are read once or more, and every touched key survives in delta,
     * including returned tools. Stop at empty or dormant prefixes. */
    static final class DeliveryMinimum {
        private final GraphPlan<?> plan;
        private PlanStep first;
        private long work;

        DeliveryMinimum(GraphPlan<?> plan) {
            this.plan = plan;
            first = plan.steps();
            work = 1L + plan.seeds().size() + 2;
        }

        long work() { return work; }

        boolean step(PlanningBudget budget) {
            budget.cacheScan();
            if (first instanceof PlanStep.Sequence sequence && !sequence.children().isEmpty())
                first = sequence.children().get(0);
            else if (first instanceof PlanStep.Repeat repeat && repeat.times() > 0) first = repeat.body();
            else {
                if (first instanceof PlanStep.Batch batch && batch.runs() > 0) {
                    var recipe = plan.recipes().get(batch.recipe());
                    int inputs = recipe.inputs().size(), outputs = recipe.outputs().size();
                    work += (long) inputs + outputs + Math.max(inputs, outputs);
                }
                return true;
            }
            return false;
        }
    }

    /** Supplemental refill witnesses need exact prefix, delivery and final-seed
     * checks, but their callers do not consume gross production/count metadata.
     * Their existing force-credit guards remain separate. This is not a general
     * forced-crafting proof; ordinary/public verification keeps its metadata. */
    static <K> PlanVerification<K> refill(GraphPlan<K> funded, PlanningBudget budget) {
        return delivery(funded, budget, false);
    }

    /** The pruning pass retains the exact unit fold under these same bindings
     * until this verifier closes. Only arithmetic is shared; all funded prefix,
     * target and final-seed checks still run against the shortened word. */
    static <K> PlanVerification<K> refillFolded(GraphPlan<K> funded, PlanningBudget budget,
                                               PlanStep unit, SequenceSummary<K> summary) {
        var known = new IdentityHashMap<PlanStep, SequenceSummary<K>>(1);
        known.put(unit, summary);
        return new PlanVerification<>(funded, budget, null, Output.NONE, known);
    }

    /** Internal assembly owns this exact immutable word and its bindings. The
     * completed fold replaces arithmetic only; goals/seeds and production
     * bookkeeping still use the new plan. Public verification never trusts a
     * caller-supplied fold. Identity lookup cannot alias a different word. */
    static <K> PlanVerification<K> folded(GraphPlan<K> plan, PlanningBudget budget,
                                          PlanStep word, SequenceSummary<K> summary) {
        var known = new IdentityHashMap<PlanStep, SequenceSummary<K>>();
        known.put(word, summary);
        return new PlanVerification<>(plan, budget, null, Output.ALL, known);
    }

    /** Only the exact immutable plan produced by this assembly can reuse its
     * completed fold. Other plans, including copies with changed inventory or
     * recipes, take the ordinary verification path. No cross-request cache.
     * Ordinary state orders only need prefix feasibility. Forced orders whose
     * verified net target gain covers the order also need no gross totals;
     * zero or negative net gain already rules out a forced order. */
    PlanVerification(GraphPlan<K> plan, PlanningBudget budget, AllocationSearch.Candidate<K> assembled) {
        this(plan, budget, assembled, Output.ALL, Map.of());
    }

    private PlanVerification(GraphPlan<K> plan, PlanningBudget budget, AllocationSearch.Candidate<K> assembled,
                             Output requested, Map<PlanStep, SequenceSummary<K>> completed) {
        try (var costs = budget.trace(PlanningCostTrace.Stage.VERIFY)) {
            if (!plan.status().executable() || !plan.missingExact().isEmpty()) throw new IllegalArgumentException("Unverified plan");
            this.plan = plan;
            this.budget = budget;
            boolean sameAssembly = assembled != null && assembled.proposed == plan && assembled.summary != null &&
                    assembled.witness == plan.steps();
            var known = sameAssembly ? Map.of(plan.steps(), assembled.summary) : completed;
            computation = new SummaryComputation<>(plan.steps(), plan.recipes(), budget, known);
            output = sameAssembly ? (assembled.force ? Output.FORCED : Output.NONE) : requested;
        }
    }

    public boolean step() {
        budget.checkCancellation();
        if (check == Check.DONE) return true;
        if (check == Check.RETIRED) throw new IllegalStateException("Verification retired");
        try (var costs = budget.trace(PlanningCostTrace.Stage.VERIFY)) {
            // A cached fold or exhausted iterator can change phase without
            // any billable work. Carry that transition to the next verifier
            // while this turn owns service. Never spin on an unchanged phase.
            Check before;
            do {
                before = check;
                if (stepMeasured()) return true;
            } while (before != check && budget.continueTurn());
            return false;
        } catch (RuntimeException | Error failure) {
            // Iterators can already have advanced past the failing key.
            // Only a normal yield permits resuming this verification.
            close();
            throw failure;
        }
    }

    boolean expanded() { return check == Check.SUMMARY && computation.expanded(); }

    private boolean stepMeasured() {
        // Summary, key and count iterators own their charges. Only the
        // per-output reconstruction below runs directly in this frame.
        budget.phase(PlanningBudget.Phase.VERIFY);
        switch (check) {
            case SUMMARY -> {
                if (!computation.step()) return false;
                summary = computation.result();
                keys = summary.delta().keySet().iterator();
                check = Check.PREFIX;
            }
            case PREFIX -> verifyKeys();
            case COUNT -> {
                if (counts.step(budget)) {
                    plan.retainCounts(counts);
                    beginProduction(counts.result());
                    counts = null;
                }
            }
            case PRODUCTION -> {
                if (outputs != null && outputs.hasNext()) {
                    budget.charge(1);
                    var output = outputs.next();
                    totals.merge(output.getKey(), runs.multiply(BigInteger.valueOf(output.getValue())), BigInteger::add);
                } else if (patterns.hasNext()) {
                    budget.charge(1);
                    var pattern = patterns.next();
                    runs = pattern.getValue();
                    outputs = plan.recipes().get(pattern.getKey()).executionOutputs().entrySet().iterator();
                } else check = Check.DONE;
            }
            case DONE -> { return true; }
            case RETIRED -> throw new IllegalStateException("Verification retired");
        }
        return check == Check.DONE;
    }

    private void beginProduction(Map<String, BigInteger> exact) {
        totals = new LinkedHashMap<>();
        multiplicities = exact;
        patterns = exact.entrySet().iterator();
        check = Check.PRODUCTION;
    }

    private void verifyKeys() {
        // Visit delta, target and seeds in their original order without copying
        // a union. Every prefix requirement from the trusted fold has a delta
        // entry (including zero changes for returned tools). Remaining initial
        // keys have zero need/change/goal and are already nonnegative in GraphPlan,
        // so checking unused inventory again cannot reject another plan.
        do {
            K key;
            if (keys.hasNext()) {
                budget.charge(1);
                key = keys.next();
                if (checkingSeeds && (summary.delta().containsKey(key) || key.equals(plan.target()))) continue;
            } else if (!checkingSeeds) {
                budget.charge(1);
                checkingSeeds = true; keys = plan.seeds().keySet().iterator(); key = plan.target();
                if (summary.delta().containsKey(key)) continue;
            } else {
                keys = null;
                if (output == Output.NONE || output == Output.FORCED &&
                        (targetDelta.signum() <= 0 || targetDelta.compareTo(BigInteger.valueOf(plan.amount())) >= 0)) {
                    check = Check.DONE;
                    return;
                }
                // The paid index contains only firing multiplicities of this
                // exact immutable word. Gross outputs use the current bindings.
                var known = plan.knownPatternTimes();
                if (known != null) beginProduction(known);
                else { counts = new PlanCountComputation(plan.steps()); check = Check.COUNT; }
                return;
            }
            BigInteger goal = BigInteger.valueOf(plan.seeds().getOrDefault(key, 0L));
            BigInteger delta = summary.delta(key);
            if (delta.signum() >= 0 && summary.required(key).compareTo(goal) > 0) loansListed = false;
            boolean target = key.equals(plan.target());
            if (target) {
                goal = goal.add(BigInteger.valueOf(plan.amount()));
                targetDelta = delta;
            }
            BigInteger required = summary.required(key).max(goal.subtract(delta));
            BigInteger initial = plan.initialExact().getOrDefault(key, BigInteger.ZERO);
            if (target) exactTarget = initial.equals(required);
            if (initial.compareTo(required) < 0) throw new IllegalArgumentException("Unfunded prefix: " + key);
        } while (budget.continueTurn());
    }

    SequenceSummary<K> summary() {
        if (check != Check.DONE) throw new IllegalStateException("Verification incomplete");
        return summary;
    }

    /** A seed search under this verifier may borrow only its completed
     * arithmetic. A new candidate still needs its own full physical check. */
    SequenceSummary<K> checkedFold(GraphPlan<K> candidate) {
        return check == Check.DONE && candidate.steps() == plan.steps() && candidate.recipes() == plan.recipes()
                ? summary : null;
    }

    // Prefix verification visits the target even when its net change is
    // zero. Keep that receipt through publication without another material
    // lookup. A different key still needs its own lookup in this exact fold.
    BigInteger verifiedDelta(K key) {
        var checked = summary();
        return java.util.Objects.equals(key, plan.target()) ? targetDelta : checked.delta(key);
    }

    // A private funded copy clears the invoice while retaining its exact
    // opening. This covers physical replay only. Bill publication still
    // checks the missing vector against the actual request inventory.
    boolean sameFunding(GraphPlan<K> subject) {
        return checkedFold(subject) != null && java.util.Objects.equals(plan.target(), subject.target()) &&
                plan.amount() == subject.amount() && plan.preserveSeeds() == subject.preserveSeeds() &&
                plan.seeds() == subject.seeds() && plan.initialExact() == subject.initialExact();
    }

    boolean provesNetPrefix(GraphPlan<K> subject) {
        return sameFunding(subject) && targetDelta.compareTo(BigInteger.valueOf(plan.amount())) >= 0;
    }

    boolean loansListed() { return check == Check.DONE && loansListed; }

    boolean exactTarget() { return check == Check.DONE && exactTarget; }

    boolean verified(GraphPlan<K> subject) { return check == Check.DONE && plan == subject; }

    BigInteger physicalProduced(K key) {
        if (check != Check.DONE) throw new IllegalStateException("Verification incomplete");
        if (multiplicities == null) throw new IllegalStateException("Production totals were not requested");
        return totals.getOrDefault(key, BigInteger.ZERO);
    }

    Map<String, BigInteger> patternCounts() {
        if (check != Check.DONE) throw new IllegalStateException("Verification incomplete");
        if (multiplicities == null) throw new IllegalStateException("Production totals were not requested");
        return multiplicities;
    }

    @Override
    public void close() {
        if (check != Check.DONE) check = Check.RETIRED;
        keys = null;
        computation.close();
    }
}
