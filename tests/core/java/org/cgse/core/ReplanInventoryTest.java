// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Real suffix planning, transfers, machine receipts and restores on both backends. */
public final class ReplanInventoryTest implements GraphJobRuntime.Adapter<String> {
    private int pushed, delivered;
    private GraphJobRuntime<String> job;
    private final GraphJobRuntime.Backend backend;

    public static void main(String[] args) {
        for (var backend : GraphJobRuntime.Backend.values()) {
            for (boolean save : new boolean[]{false, true}) {
                for (boolean capture : new boolean[]{false, true}) {
                    for (String state : List.of("held", "flight", "arrival", "missing", "pending"))
                        new ReplanInventoryTest(backend).transfer(state, save, capture);
                }
            }
            new ReplanInventoryTest(backend).scope();
            new ReplanInventoryTest(backend).wide();
            new ReplanInventoryTest(backend).turnover();
        }
    }

    private ReplanInventoryTest(GraphJobRuntime.Backend backend) { this.backend = backend; }
    private static void check(boolean value, Object message) { if (!value) throw new AssertionError(message); }

    public long capacity(GraphRecipe<String> recipe, long runs) { return runs; }
    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> debit) {
        check(debit.equals(recipe.inputs()) && runs == 1 && !recipe.binding().equals("old"), "dispatch " + recipe.id());
        pushed++;
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(String key, long n) { check(key.equals("T"), key); delivered += (int) n; return n; }
    public long refund(String key, long n) { throw new AssertionError("unexpected surplus " + key); }

    private static GraphRecipe<String> make(String id, String in, long count, String out) {
        return new GraphRecipe<>(id + "#0", id, List.of(new GraphRecipe.Slot<>(in, count, 0)), Map.of(out, 1L));
    }

    private static CapturedCatalog<String> catalog(String in, long count) {
        var c = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(in, count), null, false);
        var source = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, List.of(c))),
                List.of(new CapturedRecipe.Amount<>("T", 1)), false, false);
        return new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("fresh", "fresh", source)));
    }

    private GraphPlan<String> plan(GraphJobRuntime.ReplanCheckpoint<String> cp, String input, long count,
                                   Map<String, Long> network, boolean capture, boolean reuse) {
        var b = new PlanningBudget(0, 1_500_000, 64L << 20, () -> false, System::nanoTime);
        var request = new RequestPlanningWork<>(capture ? null : new GraphCompiler<>(List.of(make("fresh", input, count, "T"))),
                capture ? catalog(input, count) : null, "T", 1, network, Set.of(), cp, false, false, "REPLAN",
                new CatalystPolicy(4, 0), false, false, b, () -> false, ignored -> {});
        if (cp.inventory().external().containsKey("X"))
            check(request.availability().getOrDefault("X", 0L) == 1L, request.availability());
        var result = PlanRetention.solve(request, b);
        if (reuse) check(b.diagnostics().contains("accepted;") && b.diagnostics().contains("plan_reuse"), b.diagnostics());
        check(b.reservedBytes() == 0, b.reservedBytes());
        return result;
    }

    private static GraphPlan<String> old(boolean prefix) {
        var old = make("old", "X", 1, "T");
        var before = make("before", "Y", 1, "X");
        PlanStep steps = new PlanStep.Batch(old.id(), 1);
        if (prefix) steps = new PlanStep.Sequence(List.of(new PlanStep.Batch(before.id(), 1), steps));
        return new GraphPlan<>("T", 1, false, steps, Map.of(old.id(), old, before.id(), before),
                Map.of(prefix ? "Y" : "X", 1L), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
    }

    private void transfer(String state, boolean save, boolean capture) {
        var unit = Map.of("X", 1L);
        boolean flight = state.equals("flight"), held = state.equals("held");
        job = new GraphJobRuntime<>(old(flight), flight ? Map.of("Y", 1L) : held ? unit : Map.of(),
                !flight && !held ? unit : Map.of(), Map.of(), backend);
        if (flight) check(job.tick(this, 0, 1, () -> 0L) == 1 && job.inFlight("X") == 1, "prefix");
        if (save) job = new GraphJobRuntime<>(job.snapshot());
        var cp = job.beginReplan();
        var replacement = plan(cp, "X", 1, unit, capture, true);
        check(replacement.status().executable() && replacement.patternTimes().equals(Map.of("fresh#0", 1L)), replacement.status());
        var offer = job.quoteSuffix(cp.epoch(), replacement, Map.of());
        check(offer.minimumExact().isEmpty() && offer.wanted().equals(flight || held ? Map.of() : unit), offer.wanted());
        if (state.equals("arrival")) {
            check(job.accept("X", 1, false) == 1, "receipt");
            check(!job.replaceSuffix(offer, unit), "stale quote");
            offer = job.quoteSuffix(cp.epoch(), replacement, Map.of());
            check(offer.wanted().isEmpty(), "charged twice");
        }
        boolean wait = state.equals("pending");
        check(job.replaceSuffix(offer, wait ? Map.of() : offer.wanted()), "handoff");
        if (save) job = new GraphJobRuntime<>(job.snapshot());
        if (wait || flight) {
            check(job.tick(this, 1, 8, () -> 0L) == 0 && job.externalWaiting("X") == (wait ? 1 : 0), "phantom");
            check(job.accept("X", 1, false) == 1, "fund");
        }
        check(job.tick(this, 2, 8, () -> 0L) == 1, "not resumed");
        check(job.accept("T", 1, false) == 1, "output");
        job.tick(this, 3, 8, () -> 0L);
        check(pushed == (flight ? 2 : 1) && delivered == 1 && job.finished() && job.externalWaitingExact().isEmpty(),
                job.reason());
    }

    private void scope() {
        var one = Map.of("X", 1L);
        job = new GraphJobRuntime<>(old(false), Map.of(), one, Map.of(), backend);
        var cp = job.beginReplan();
        check(!plan(cp, "X", 2, one, false, false).status().executable(), "double funding");
        check(!plan(cp, "C", 1, Map.of("T", 1L), true, false).status().executable(), "bought forced target");
        var other = new GraphJobRuntime<>(old(false), Map.of(), one, Map.of(), backend, Map.of());
        other = new GraphJobRuntime<>(other.snapshot());
        var epoch = other.beginReplan().epoch();
        check(!other.replaceSuffix(job.quoteSuffix(cp.epoch(), old(false), Map.of()), Map.of()), "foreign quote");
        var unpaid = other.quoteSuffix(epoch, old(false), Map.of());
        check(unpaid.minimumExact().equals(ExactAmounts.copy(one)) && !other.replaceSuffix(unpaid, Map.of()), "lost emitter");
        var live = other.quoteSuffix(epoch, old(false), Map.of("X", BigInteger.ONE));
        check(live.wanted().isEmpty() && other.replaceSuffix(live, Map.of()), "live emitter");
        check(other.beginReplan().inventory().consent().isEmpty(), "emitter became player debt");
    }

    private void wide() {
        var max = BigInteger.valueOf(Long.MAX_VALUE);
        var huge = Map.of("W", max.shiftLeft(1));
        var recipe = make("wide", "W", Long.MAX_VALUE, "T");
        var batch = new PlanStep.Batch(recipe.id(), 1);
        var plan = new GraphPlan<>("T", 2, false, new PlanStep.Sequence(List.of(batch, batch)),
                Map.of(recipe.id(), recipe), huge, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        var strict = new GraphJobRuntime<>(plan, Map.of(), Map.of("W", Long.MAX_VALUE), Map.of("W", max), backend, Map.of());
        var quote = strict.quoteSuffix(strict.beginReplan().epoch(), plan, Map.of());
        check(quote.minimumExact().equals(huge) && quote.wanted().equals(Map.of("W", Long.MAX_VALUE)), "saturated quote");
        job = new GraphJobRuntime<>(plan, Map.of(), Map.of("W", Long.MAX_VALUE), Map.of("W", max), backend);
        var cp = job.beginReplan();
        check(cp.inventory().external().equals(huge) && job.replaceSuffix(cp.epoch(), plan, Map.of(), Map.of()), "old API");
        job = new GraphJobRuntime<>(job.snapshot());
        cp = job.beginReplan();
        check(job.replaceSuffix(job.quoteSuffix(cp.epoch(), plan, Map.of()), Map.of()), "wide");
        job = new GraphJobRuntime<>(job.snapshot());
        check(job.externalWaitingExact().equals(huge), "deferred owner");
        for (int i = 0; i < 2; i++) {
            check(job.accept("W", Long.MAX_VALUE, false) == Long.MAX_VALUE, "wide receipt " + i);
            check(job.tick(this, i, 1, () -> 0L) == 1 && job.accept("T", 1, false) == 1, "wide push " + i);
        }
        job.tick(this, 3, 8, () -> 0L);
        check(job.finished() && delivered == 2 && pushed == 2, "wide settlement");
    }

    private void turnover() {
        var r = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("M", 1),
                new GraphRecipe.Slot<>("ore", 1)), Map.of("M", 1L, "T", 1L));
        var plan = new GraphPlan<>("T", 4, true, new PlanStep.Batch("r", 4), Map.of("r", r),
                Map.of("M", 4L, "ore", 4L), Map.of("M", 1L), Map.of(), PlanningStatus.funded(), 0, 0);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        var b = new PlanningBudget(0, 200_000, () -> false);
        var request = new RequestPlanningWork<>(new GraphCompiler<>(List.of(r)), "T", 4, Map.of(), Set.of(),
                job.beginReplan(), true, false, "REPLAN", new CatalystPolicy(4, 0), false, false, b, () -> false, ignored -> {});
        var selected = PlanRetention.solve(request, b);
        check(selected.initial().equals(plan.initial()) && selected.seeds().equals(plan.seeds()), selected.initial());
    }
}
