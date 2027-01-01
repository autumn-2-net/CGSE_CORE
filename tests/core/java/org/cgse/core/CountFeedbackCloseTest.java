// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/**
 * A real portfolio candidate in improvement mode. Only the advisory
 * observation of improvement fails; pricing and owner ranking still work.
 * Cleanup must neither reprice this observation nor erase its receipt.
 */
public final class CountFeedbackCloseTest {
    static final BigInteger O=BigInteger.ONE,Z=BigInteger.ZERO;
    static final class Fault extends RuntimeException {}
    static final class Fatal extends Error {}
    static final class Probe {
        final String mode;
        int samples, failures;
        boolean closing, repriced;
        IntegerCountBranch<Key> observed;
        Probe(String mode) { this.mode = mode; }
        void price() {
            // Arm only after primitive verification and cost construction.
            // The next key comparisons belong to optional improvement scoring.
            if (observed == null || observed.preference == null) return;
            samples++;
            repriced |= closing;
            if (mode.startsWith("plain") || mode.startsWith("once") && samples>1) return;
            failures++;
            if (mode.startsWith("fatal")) throw new CompletionException(new Fatal());
            if (mode.startsWith("cancel")) throw new CompletionException(new CancellationException("feedback"));
            throw new Fault();
        }
    }
    record Key(String name,Probe probe) {
        @Override public int hashCode() { probe.price(); return name.hashCode(); }
    }
    private static CountExecution<Key> execution(IntegerCountSearch<Key> owner, OrderProofs<Key> exchange,
                                                  PlanningBudget budget) {
        if (!owner.prepare() || !owner.admitted()) throw new AssertionError("Missing feedback model");
        return new CountExecution<>(exchange.model, budget);
    }

    static void run(String mode) throws Exception {
        var probe = new Probe(mode);
        var b = new PlanningBudget(0,1_000_000,1_000_000,0,64L << 20,() -> false,System::nanoTime);
        var ore=new Key("ore",probe);
        var flux=new Key("flux",probe);
        var t=new Key("T",probe);
        var dear=new GraphRecipe<>("dear","dear",List.of(new GraphRecipe.Slot<>(ore,1),
                new GraphRecipe.Slot<>(flux,1)),Map.of(t,1L));
        var cheap=new GraphRecipe<>("cheap","cheap",List.of(new GraphRecipe.Slot<>(ore,1)),Map.of(t,1L));
        var compiler=new GraphCompiler<>(List.of(dear,cheap));
        var stock=Map.of(ore,1L,flux,1L);
        Throwable stopped = null;
        GraphPlan<Key> answer;
        try (var exchange = new OrderProofs<Key>(null, b);
             var owner = new IntegerCountSearch<>(compiler, t, 1, stock, Map.of(), Set.of(), Set.of(),
                     false, true, b, System.nanoTime(), exchange, false);
             var execution = execution(owner, exchange, b)) {
            var model = exchange.model;
            int i = model.recipes.get(0).id().equals("dear") ? 0 : 1;
            var dearPlan = new GraphPlan<>(t, 1, false, new PlanStep.Batch("dear", 1), Map.of("dear", dear),
                    stock, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verify(dearPlan);
            var incumbent = PlanPreference.of(dearPlan, SequenceSummary.recipe(dear), O);
            // This disjoint branch can only choose cheap. Its physical receipt
            // must reach the owner even if advisory improvement scoring fails.
            var bound = new ExactLinearProgram.Constraint(Map.of(i, O), Z);
            try (var branch = new IntegerCountBranch<>(model, execution, t, 1, stock, Map.of(), Set.of(),
                    false, true, b, System.nanoTime(), List.of(bound))) {
                branch.publisher = owner;
                branch.initialized = branch.partitioned = true;
                branch.linearConstraints = new ArrayList<>(model.constraints);
                branch.linearConstraints.add(bound);
                branch.lower = new BigInteger[]{Z, Z};
                branch.upper = i == 0 ? new BigInteger[]{Z, O} : new BigInteger[]{O, Z};
                branch.reduction = new CountReduction(branch.linearConstraints, branch.lower, branch.upper, b);
                branch.modelViews = CountModelViews.create(branch.linearConstraints, branch.lower, branch.upper, b);
                branch.viewSearch = new CountViewSearch(branch.modelViews, b);
                branch.viewSearch.mode(CountPortfolioPolicy.Mode.IMPROVEMENT);
                branch.viewSearch.resume();
                branch.viewStage = IntegerCountBranch.AfterView.REDUCE;
                var queue = new AnytimeQueue(b);
                // Use paid setup to estimate the first visit, then measured turns.
                queue.add(branch, b.serviceTicks(), 0);
                probe.observed = branch;
                try {
                    while (branch.state == IntegerCountBranch.State.OPEN) {
                        try (var turn = queue.select().begin()) {
                            branch.run(List.of(), List.of(), List.of(), incumbent, () -> false);
                        }
                    }
                } catch (RuntimeException | Fatal ex) { stopped = PlanRetention.cause(ex); }
                if (branch.state != IntegerCountBranch.State.FOUND || branch.plan == null || !branch.plan.status().executable() ||
                        !branch.plan.patternTimesExact().equals(Map.of("cheap", O)))
                    throw new AssertionError("no view winner " + branch.state, stopped);
                probe.closing = true;
            }
            probe.observed = null;
            answer = owner.result();
            if (answer != null) PlanVerifier.verify(answer);
        }
        // One preferredTo call may evaluate several key hashes.
        if (probe.samples == 0 || probe.failures != (mode.startsWith("plain") ? 0 : 1))
            throw new AssertionError(mode + " price calls " + probe.samples + " failures " + probe.failures);
        if (probe.repriced || b.reservedBytes()!=0)
            throw new AssertionError("score reentry or leak while closing");
        if (probe.samples>0 && (mode.startsWith("cancel") || mode.startsWith("fatal"))) {
            if (!(mode.startsWith("fatal") ? stopped instanceof Fatal : stopped instanceof CancellationException))
                throw new AssertionError("lost stop",stopped);
            return;
        }
        if (stopped!=null || answer==null || !answer.status().executable() || !answer.patternTimesExact().equals(Map.of("cheap",O)))
            throw new AssertionError("failed optional comparison dropped verified winner",stopped);
    }
    public static void main(String[] args) throws Exception {
        if (args.length==0) args="plain once repeat cancel fatal".split(" ");
        for (var mode:args) run(mode);
    }
}
