// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The same settled returns must admit exactly the same bindings after a save. */
public final class IncrementalStateResumeTest implements GraphJobRuntime.Adapter<String> {
    private static final String TARGET = "out";
    private static final Set<String> STATES = Set.of("w0", "w1", "w2", "w3", "w4");

    public static void main(String[] args) {
        var fixture = new IncrementalStateResumeTest();
        fixture.continuations();
        fixture.changedProgram();
        originalFirst();
        System.out.println("IncrementalStateResumeTest PASS");
    }

    private static GraphPlan<String> plan(String binding, List<String> ids, int selected) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < ids.size(); i++) {
            var id = ids.get(i);
            var recipe = new GraphRecipe<>(id, binding, List.of(new GraphRecipe.Slot<>("part", 1, 0),
                    new GraphRecipe.Slot<>("w" + i, 1, 1)), Map.of(TARGET, 1L, "w" + (i + 1), 1L));
            recipes.put(id, recipe);
            if (i < selected) steps.add(new PlanStep.Batch(id, 1));
        }
        var opening = new HashMap<>(Map.of("w0", 1L, "part", (long) selected));
        if (selected < 4) opening.put(TARGET, 4L - selected);
        return new GraphPlan<>(TARGET, 4, true, new PlanStep.Sequence(steps), recipes, opening,
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static GraphJobRuntime<String> start(GraphPlan<String> plan) {
        return new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
    }

    private void accept(GraphJobRuntime<String> job, int tick, String returned) {
        job.tick(this, tick, 4, () -> 0);
        check(job.accept(returned, 1, false) == 1 && job.accept(TARGET, 1, false) == 1 &&
                job.stateReplanReady(), "missing settled return at tick " + tick);
    }

    private static GraphJobRuntime<String> legacy(GraphJobRuntime.Snapshot<String> s) {
        return new GraphJobRuntime<>(new GraphJobRuntime.Snapshot<>(s.plan(), s.owned(), s.expected(),
                s.uncertainInputs(), s.acceptedRuns(), s.cursor(), s.pipeline(), s.remainingDelivery(), s.state(),
                s.suspended(), s.reason(), s.obligations(), s.recovery(), s.committedHistory(), s.deferredExternal(),
                s.pendingSteps(), s.needsStateReplan(), s.backend()));
    }

    private void continuations() {
        var ids = List.of("r0", "r1", "r2", "r3");
        var job = start(plan("tools", ids, 4));
        accept(job, 0, "w0");
        var before = job.snapshot();
        check(!job.resumeStateChain(r -> !r.id().equals("r2")) && job.snapshot().equals(before),
                "a stale later binding changed the order");
        check(job.resumeStateChain(r -> true), "first repair");
        accept(job, 1, "w0");
        check(job.resumeStateChain(r -> true), "second repair");
        accept(job, 2, "w3");
        var saved = job.snapshot();
        check(saved.stateBindings().equals(ids) && saved.plan().patternTimes().size() == 2, "lost selected path");
        var old = legacy(saved);
        check(!old.resumeStateChain(r -> true) && old.stateReplanReady(), "legacy history became a binding");
        var tampered = new GraphJobRuntime<>(new GraphJobRuntime.Snapshot<>(saved.plan(), saved.owned(),
                saved.expected(), saved.uncertainInputs(), saved.acceptedRuns(), saved.cursor(), saved.pipeline(),
                saved.remainingDelivery(), saved.state(), saved.suspended(), saved.reason(), saved.obligations(),
                saved.recovery(), saved.committedHistory(), saved.deferredExternal(), saved.pendingSteps(),
                saved.needsStateReplan(), saved.backend(), List.of("r0", "r1", "r3", "r3")));
        check(tampered.snapshot().stateBindings().isEmpty() && !tampered.resumeStateChain(r -> true) &&
                tampered.stateReplanReady(), "invalid domain expanded the current program");
        for (var copy : List.of(job, new GraphJobRuntime<>(saved))) {
            check(copy.resumeStateChain(r -> true) && copy.pendingRuns().equals(Map.of("r3", 1L)), "missing r3");
            check(copy.committedRuns().equals(Map.of("r0", 3L)), "prefix charged twice");
            PlanVerifier.verifyRuntimeInventory(copy.plan());
            copy.tick(this, 3, 4, () -> 0);
            check(copy.accept("w4", 1, false) == 1 && copy.accept(TARGET, 1, false) == 1, "last return");
            for (int tick = 4; tick < 10 && !copy.finished(); tick++) copy.tick(this, tick, 4, () -> 0);
            check(copy.state() == GraphJobRuntime.State.COMPLETED &&
                    copy.committedRuns().equals(Map.of("r0", 3L, "r3", 1L)), "owner or payment changed");
        }
    }

    private void changedProgram() {
        // r3 was paid in another program under a different concrete binding.
        var job = start(plan("old", List.of("r3", "r1", "r2", "r0"), 4));
        accept(job, 0, "w0");
        check(job.resumeStateChain(r -> true), "prepare old domain");
        var checkpoint = job.beginReplan();
        var replacement = plan("new", List.of("r0", "r1", "r2", "r3"), 3);
        check(job.replaceSuffix(checkpoint.epoch(), replacement, Map.of(), Map.of()), "install new plan");
        check(job.snapshot().stateBindings().isEmpty() && job.committedRuns().equals(Map.of("r3", 1L)),
                "old domain crossed replacement");
        accept(job, 1, "w0");
        check(job.resumeStateChain(r -> true), "first new return");
        accept(job, 2, "w3");
        var saved = job.snapshot();
        check(!saved.stateBindings().contains("r3") && !saved.plan().recipes().containsKey("r3"),
                "dormant binding activated");
        for (var copy : List.of(job, new GraphJobRuntime<>(saved), legacy(saved))) {
            var before = copy.snapshot();
            check(!copy.resumeStateChain(r -> true) && copy.snapshot().equals(before) && copy.stateReplanReady(),
                    "used a dormant binding or dropped the normal replan");
        }
    }

    private static void originalFirst() {
        var p = plan("tools", List.of("r0", "r1", "r2", "r3"), 4);
        var pending = Map.of("r1", BigInteger.ONE, "r2", BigInteger.ONE, "r3", BigInteger.ONE);
        var due = BigInteger.valueOf(3);
        var stock = Map.of(TARGET, 1L, "part", 3L, "w0", 3L, "w1", 1L);
        var replay = IncrementalPlanning.repairStates(p, List.of(), pending, stock, due);
        check(replay != null && replay.patternTimesExact().equals(pending), "replaced a valid pending allocation");
        var local = IncrementalPlanning.repairStates(p, List.of(), pending,
                Map.of(TARGET, 1L, "part", 3L, "w0", 3L, "w3", 1L), due);
        check(local != null && local.patternTimes().get("r3") == 1L, "discarded an unaffected stage");
        check(IncrementalPlanning.repairStates(p, List.of(), pending,
                Map.of(TARGET, 1L, "part", 2L, "w1", 1L), due) == null, "used an unpaid fixed input");
        check(IncrementalPlanning.repairStates(p, List.of(), pending, stock, BigInteger.TWO) == null,
                "changed remaining production");
    }

    public long capacity(GraphRecipe<String> r, long n) { return Math.min(1, n); }

    public List<OutputObligations.ReturnChoice<String>> returnChoices(GraphRecipe<String> r, long n) {
        String next = r.outputs().keySet().stream().filter(STATES::contains).findFirst().orElseThrow();
        return List.of(new OutputObligations.ReturnChoice<>(1, next, STATES, 1));
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> r, long n, Map<String, Long> inputs) {
        check(n == 1 && r.inputs().equals(inputs), "wrong physical debit");
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long n) { check(key.equals(TARGET) && n == 4, "wrong delivery"); return n; }
    public long refund(String key, long n) { check(key.equals("w4") && n == 1, "wrong refund"); return n; }

    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
}
