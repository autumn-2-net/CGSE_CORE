// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A selected recipe can disappear from the snapshot and reappear before the failed solve is polled. */
public final class ReplanWindowTest implements ReplanCoordinator.Host<String, String>, GraphJobRuntime.Adapter<String> {
    private static final List<String> errors = new ArrayList<>();
    private final ReplanCoordinator<String, String> replan = new ReplanCoordinator<>();
    private GraphJobRuntime<String> job;
    private PlanningRequest<String, String> request;
    private Set<String> keys = Set.of();
    private Runnable notify;
    private int attempts;
    private int deliveries;
    private final Map<String, Long> dispatched = new LinkedHashMap<>();

    public static void main(String[] args) {
        for (var backend : GraphJobRuntime.Backend.values()) {
            for (boolean restore : List.of(false, true)) {
                new ReplanWindowTest(backend, restore).earlySignal();
                new ReplanWindowTest(backend, restore).silent();
                new ReplanWindowTest(backend, restore).storm();
                new ReplanWindowTest(backend, restore).failedStart();
            }
        }
        if (!errors.isEmpty()) throw new AssertionError(errors);
        System.out.println("ReplanWindowTest PASS");
    }

    private ReplanWindowTest(GraphJobRuntime.Backend backend, boolean restore) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.put("raw", recipe("raw", "ore", "reagent"));
        recipes.put("heat", recipe("heat", "reagent", "hot"));
        recipes.put("finish", recipe("finish", "hot", "target"));
        var steps = new PlanStep.Sequence(List.of(new PlanStep.Batch("raw", 1),
                new PlanStep.Batch("heat", 1), new PlanStep.Batch("finish", 1)));
        var plan = new GraphPlan<>("target", 1, false, steps, recipes, Map.of("ore", 1L), Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        check(job.tick(this, 0, 4) == 1 && job.expected().equals(Map.of("reagent", 1L)), "prefix");
        if (restore) job = new GraphJobRuntime<>(job.snapshot());
    }

    private static GraphRecipe<String> recipe(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    private void start() {
        request = new PlanningRequest<>(new PlanningBudget(0, 100_000, () -> false));
        // The generation at capture has no heat recipe, so it omits the intermediate.
        request.dependencies(Set.of("target"));
        check(replan.begin(job, checkpoint -> request), "begin");
    }

    private void fail(long tick) {
        request.complete("missing");
        check(replan.update(job, tick, this) == ReplanCoordinator.Update.FAILED, "failed plan");
        check(keys.contains("hot") && !keys.contains("ore"), "pending output coverage");
    }

    private void earlySignal() {
        start();
        replan.dependencyChanged();
        fail(5);
        check(job.accept("reagent", 1, false) == 1, "prefix return");
        check(job.tick(this, 44, 4) == 0, "frozen pending suffix");
        check(replan.update(job, 44, this) == ReplanCoordinator.Update.WAITING, "early retry");
        if (replan.update(job, 45, this) != ReplanCoordinator.Update.RETRY) {
            check(false, "lost signal during planning");
            return;
        }
        Runnable retired = notify;
        start();
        fail(46);
        retired.run();
        check(replan.update(job, 126, this) == ReplanCoordinator.Update.WAITING, "retired listener");
        notify.run();
        check(replan.update(job, 126, this) == ReplanCoordinator.Update.RETRY, "active listener");
        finish();
    }

    private void silent() {
        start();
        fail(10);
        for (int tick = 11; tick < 610; tick++)
            check(replan.update(job, tick, this) == ReplanCoordinator.Update.WAITING, "spinning without events");
        job.suspend(true);
        check(replan.update(job, 610, this) == ReplanCoordinator.Update.WAITING, "suspended watchdog");
        job.suspend(false);
        if (replan.update(job, 611, this) != ReplanCoordinator.Update.RETRY) {
            check(false, "no notification permanently suppressed retry");
            return;
        }
        check(job.accept("reagent", 1, false) == 1, "still accepts returns");
        finish();
    }

    private void storm() {
        start();
        fail(1);
        for (int tick = 2; tick <= 1201; tick++) {
            notify.run();
            if (replan.update(job, tick, this) == ReplanCoordinator.Update.RETRY) {
                start();
                fail(tick);
            }
        }
        check(attempts == 6, "40/80/160/320/600 backoff");
        job.cancel();
        replan.clear(true);
        notify.run();
        check(replan.update(job, 1600, this) == ReplanCoordinator.Update.STALE, "cancellation");
        check(job.tick(this, 1601, 4) == 0, "cancelled dispatch");
    }

    private void failedStart() {
        try {
            replan.begin(job, checkpoint -> { throw new IllegalStateException("capture unavailable"); });
            throw new AssertionError("start failure not propagated");
        } catch (IllegalStateException expected) {
            check(replan.checkpoint() == null, "unstarted request retained checkpoint");
            check(job.accept("reagent", 1, false) == 1 && job.tick(this, 6, 1) == 1, "start failure froze dispatch");
        }
    }

    private void finish() {
        start();
        request.complete("ready");
        check(replan.update(job, 700, this) == ReplanCoordinator.Update.INSTALLED, "replacement");
        replan.clear(true);
        job = new GraphJobRuntime<>(job.snapshot());
        for (int t = 701; t < 715 && !job.finished(); t++) {
            job.tick(this, t, 4);
            job.expected().forEach((key, amount) -> {
                check(job.accept(key, amount, false) == amount, "return");
                check(job.accept(key, amount, false) == 0, "duplicate return");
            });
        }
        check(job.finished() && deliveries == 1 && job.expected().isEmpty() && job.owned().isEmpty(), "stock");
        check(dispatched.equals(Map.of("raw", 1L, "fresh", 1L, "finish", 1L)), "committed prefix redispatched");
    }

    public String install(String outcome) {
        if (!outcome.equals("ready")) return "REPLAN_MISSING_INPUT";
        var steps = new PlanStep.Sequence(List.of(new PlanStep.Batch("fresh", 1), new PlanStep.Batch("finish", 1)));
        var replacement = new GraphPlan<>("target", 1, false, steps,
                Map.of("fresh", recipe("fresh", "reagent", "hot"), "finish", recipe("finish", "hot", "target")),
                Map.of("reagent", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        return job.replaceSuffix(replan.checkpoint().epoch(), replacement, Map.of(), Map.of()) ? null : "stale";
    }

    public void watch(Set<String> dependencies, Runnable changed) {
        keys = Set.copyOf(dependencies);
        notify = changed;
    }

    public void failed(String diagnostic, ReplanCoordinator.Failure failure) { attempts = failure.attempts(); }
    public long capacity(GraphRecipe<String> recipe, long requested) { return requested; }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        dispatched.merge(recipe.id(), runs, Math::addExact);
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long amount) {
        check(key.equals("target"), "unexpected delivery");
        deliveries += Math.toIntExact(amount);
        return amount;
    }

    public long refund(String key, long amount) { throw new AssertionError("unexpected refund " + key); }

    private static void check(boolean value, String message) {
        if (!value && !errors.contains(message)) errors.add(message);
    }
}
