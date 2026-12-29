// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Changed physical returns may reuse an exact, already paid tool path. */
public final class JitStateChainTest implements GraphJobRuntime.Adapter<String> {
    private GraphJobRuntime<String> job;
    private final Map<String, Long> paid = new HashMap<>();
    private final Map<String, Long> refunds = new HashMap<>();
    private long delivered;
    private int continuations;
    private boolean reject;
    private final List<String> rejectedBindings = new ArrayList<>();

    public static void main(String[] args) {
        for (int n : new int[]{2, 7, 33}) {
            for (int tools : new int[]{1, 2, 4}) {
                for (int variant : new int[]{0, 1, 2})
                    new JitStateChainTest().complete(n, tools, variant);
            }
        }
        new JitStateChainTest().barriers();
        new JitStateChainTest().unexpected();
        shape();
        funding();
        System.out.println("JitStateChainTest PASS");
    }

    private static GraphRecipe<String> operation(int i, String next, String binding, int amount) {
        return new GraphRecipe<>("r" + i, binding,
                List.of(new GraphRecipe.Slot<>("part", amount, 0), new GraphRecipe.Slot<>("w" + i, 1, 1)),
                Map.of("target", 1L, next, 1L));
    }

    private static GraphPlan<String> plan(int stages, int tools) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < stages; i++) {
            var recipe = operation(i, "w" + (i + 1), "binding", 2);
            recipes.put(recipe.id(), recipe);
            steps.add(new PlanStep.Batch(recipe.id(), tools));
        }
        long n = (long) stages * tools;
        return new GraphPlan<>("target", n, true, new PlanStep.Sequence(steps), recipes,
                Map.of("w0", (long) tools, "part", n * 2), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static GraphJobRuntime<String> start(GraphPlan<String> p) {
        return new GraphJobRuntime<>(p, p.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
    }

    private void launch(int width) {
        for (int i = 0; i < 4 && job.dispatches() < width; i++) job.tick(this, i, width, () -> 0);
        check(job.dispatches() == width && job.pendingStateReturns(), "initial owners");
    }

    private void complete(int stages, int tools, int variant) {
        job = start(plan(stages, tools));
        String owner = job.recovery().owner();
        launch(tools);
        job = new GraphJobRuntime<>(job.snapshot());
        int returns = 0;
        for (int tick = 4; tick < stages * tools * 20 + 50 && !job.finished(); tick++) {
            if (job.stateReplanReady()) {
                if (!job.resumeStateChain(r -> true)) throw new AssertionError("chain not resumed "
                        + stages + "/" + tools + "/" + variant + " tick=" + tick + " plans="
                        + job.plan().patternTimes() + " pending=" + job.pendingRuns() + " forecast=" + job.forecastInventory());
                continuations++;
                PlanVerifier.verifyRuntimeInventory(job.plan());
                check(job.recovery().owner().equals(owner), "owner lost");
                check(job.committedRuns().equals(paid), "committed prefix changed");
                var restored = new GraphJobRuntime<>(job.snapshot());
                check(job.pendingRuns().equals(restored.pendingRuns()), "incremental recipe counts");
                check(job.pendingKeys().equals(restored.pendingKeys()), "incremental output keys");
                for (String key : job.pendingKeys())
                    check(job.pendingOutput(key) == restored.pendingOutput(key), "incremental output " + key);
                if (tick % 3 == 0) job = restored;
            }
            job.tick(this, tick, tools, () -> 0);
            var saved = job.snapshot();
            for (var flight : saved.obligations().flights()) {
                if (!flight.choices().isEmpty()) {
                    var choice = flight.choices().get(0);
                    String actual = variant == 0 || variant == 1 && returns % 3 != 2 || variant == 2 && returns == 0
                            ? "w" + flight.recipe().substring(1) : choice.predicted();
                    check(job.accept(actual, 1, false) == 1, "legal tool receipt");
                    returns++;
                }
                if (flight.remaining().containsKey("target") && (tick % 2 == 0 || flight.choices().isEmpty()))
                    check(job.accept("target", 1, false) == 1, "owned delayed output");
            }
        }
        check(continuations > 0 && job.state() == GraphJobRuntime.State.COMPLETED, "completion");
        check(delivered == stages * tools && returns == delivered &&
                paid.values().stream().mapToLong(Long::longValue).sum() == delivered, "delivery");
        check(job.committedRuns().equals(paid), "physical runs");
        check(refunds.values().stream().mapToLong(Long::longValue).sum() == tools &&
                refunds.keySet().stream().allMatch(k -> k.startsWith("w")), "return balance");
        if (variant == 0) check(refunds.equals(Map.of("w0", (long) tools)), "fabricated wear");
    }

    private void barriers() {
        job = start(plan(4, 2));
        launch(2);
        check(job.accept("w0", 1, false) == 1, "first return");
        check(!job.resumeStateChain(r -> true), "second owner unresolved");
        check(job.accept("w1", 1, false) == 1, "second return");
        var saved = job.snapshot();
        check(!job.resumeStateChain(r -> false) && job.snapshot().equals(saved), "stale provider");
        check(!job.resumeStateChain(r -> { job.suspend(true); return true; }), "stale grant");
        job.suspend(false);
        check(job.resumeStateChain(r -> true), "partial returns");
        check(job.pendingRuns().equals(Map.of("r0", 1L, "r1", 2L, "r2", 2L, "r3", 1L)), "wrong tail");
        check(job.accept("target", 2, false) == 2, "old owners lost");
        var held = job.owned();
        reject = true;
        job.tick(this, 8, 1, () -> 0);
        // Both physical tool states are available after resumption. A rejected
        // offer on one must not block the other or debit either tool.
        check(job.rejections() == 2 && rejectedBindings.size() == 2 &&
                rejectedBindings.containsAll(List.of("r0", "r1")) && job.owned().equals(held), "rejected grants " + rejectedBindings);
        job.cancel();
        for (int tick = 9; tick < 14 && !job.finished(); tick++) job.tick(this, tick, 16, () -> 0);
        check(job.state() == GraphJobRuntime.State.CANCELLED && refunds.equals(held), "cancel refund");
    }

    private void unexpected() {
        job = start(plan(4, 1));
        launch(1);
        check(job.accept("different", 1, false) == 1 && job.stateReplanReady(), "legal unrelated return");
        check(!job.resumeStateChain(r -> true) && job.stateReplanReady(), "unrecognized state");
        var p = plan(4, 1);
        job = new GraphJobRuntime<>(p, p.initial(), Map.of());
        launch(1);
        check(job.accept("w0", 1, false) == 1 && !job.resumeStateChain(r -> true), "old graph changed");
        job = new GraphJobRuntime<>(p, Map.of("part", 2L, "w0", 1L), Map.of("part", 6L), Map.of(),
                GraphJobRuntime.Backend.JIT_GRAPH);
        launch(1);
        check(job.accept("w0", 1, false) == 1 && !job.resumeStateChain(r -> true), "external supply");
    }

    private static void shape() {
        var p = plan(3, 1);
        for (var wrong : List.of(operation(2, "w0", "binding", 2), operation(2, "w3", "other", 2),
                operation(2, "w3", "binding", 1), operation(2, "part", "binding", 2),
                operation(2, "w1", "binding", 2))) {
            var recipes = new HashMap<>(p.recipes());
            recipes.put("r2", wrong);
            var q = new GraphPlan<>(p.target(), p.amount(), true, p.steps(), recipes, p.initial(), Map.of(), Map.of(),
                    GraphPlan.Result.FEASIBLE, 0, 0);
            check(!IncrementalPlanning.validStateBindings(q, IncrementalPlanning.selectedStates(q)), "unsafe chain " + wrong);
        }
        var seeded = new GraphPlan<>(p.target(), p.amount(), true, p.steps(), p.recipes(), p.initial(), Map.of("w3", 1L),
                Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        check(!IncrementalPlanning.validStateBindings(seeded, IncrementalPlanning.selectedStates(seeded)), "seed obligation");
    }

    private static void funding() {
        var p = plan(2, 2);
        check(PlanVerifier.fundedBatches(p), "fully paid");
        var backwards = new PlanStep.Sequence(List.of(new PlanStep.Batch("r1", 2), new PlanStep.Batch("r0", 2)));
        check(!PlanVerifier.fundedBatches(new GraphPlan<>(p.target(), 4, true, backwards, p.recipes(),
                p.initial(), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0)), "future tool borrowed");
        check(!PlanVerifier.fundedBatches(new GraphPlan<>(p.target(), 4, true, p.steps(), p.recipes(),
                Map.of("part", 7L, "w0", 2L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0)), "short one part");
        check(!PlanVerifier.fundedBatches(new GraphPlan<>(p.target(), 4, true, p.steps(), p.recipes(),
                p.initial(), Map.of("target", 1L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0)), "target spent twice");
        check(!PlanVerifier.fundedBatches(new GraphPlan<>(p.target(), 5, true, p.steps(), p.recipes(),
                p.initial(), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0)), "target shortfall");
        var tooWide = new PlanStep.Sequence(List.of(new PlanStep.Batch("r0", Long.MAX_VALUE)));
        check(!PlanVerifier.fundedBatches(new GraphPlan<>(p.target(), Long.MAX_VALUE, true, tooWide, p.recipes(),
                Map.of("part", Long.MAX_VALUE, "w0", Long.MAX_VALUE), Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0)), "overflow in batch cost");
    }

    public long capacity(GraphRecipe<String> recipe, long n) { return Math.min(1, n); }

    public List<OutputObligations.ReturnChoice<String>> returnChoices(GraphRecipe<String> r, long n) {
        String next = "w" + (Integer.parseInt(r.id().substring(1)) + 1);
        return List.of(new OutputObligations.ReturnChoice<>(1, next, Set.of(next, r.slots().get(1).key(), "different"), 1));
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long n, Map<String, Long> inputs) {
        if (reject) {
            rejectedBindings.add(recipe.id());
            return GraphJobRuntime.Outcome.REJECTED;
        }
        check(n == 1 && inputs.equals(Map.of("part", 2L, "w" + recipe.id().substring(1), 1L)), "inexact payment");
        paid.merge(recipe.id(), n, Math::addExact);
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long n) {
        check(key.equals("target"), "wrong item");
        delivered += n;
        return n;
    }
    public long refund(String key, long n) { refunds.merge(key, n, Math::addExact); return n; }
    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
}
