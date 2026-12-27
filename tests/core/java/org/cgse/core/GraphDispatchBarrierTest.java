// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Single-thread callbacks only. No worker scheduling, sleep or clock jitter. */
public final class GraphDispatchBarrierTest implements GraphJobRuntime.Adapter<String> {
    private enum Point { CAPACITY, CONTRACT, PUSH }
    private enum Action { SUSPEND, REPLAN, REPLACE, CANCEL, CANCEL_THROW, REENTER }
    private final Point point;
    private final Action action;
    private final GraphJobRuntime<String> job;
    private boolean fired;
    private long epoch, probesAfterPause, oldRuns, newRuns, delivered, refunded;

    private GraphDispatchBarrierTest(GraphJobRuntime.Backend backend, Point point, Action action) {
        this.point = point;
        this.action = action;
        var plan = plan("before");
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
    }

    private static GraphPlan<String> plan(String id) {
        var recipe = new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("R", 1L, 0)), Map.of("P", 1L));
        return new GraphPlan<>("P", 2L, false, new PlanStep.Batch(id, 2L), Map.of(id, recipe),
                Map.of("R", 2L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message + " state=" + job.state() + " reason=" + job.reason()
                + " before=" + oldRuns + " after=" + newRuns + " held=" + job.owned() + " expected=" + job.expected());
    }

    private void trigger(Point here) {
        if (point != here || fired) return;
        fired = true;
        switch (action) {
            case SUSPEND -> job.suspend(true);
            case REPLAN -> epoch = job.beginReplan().epoch();
            case REPLACE -> {
                epoch = job.beginReplan().epoch();
                check(job.replaceSuffix(epoch, plan("after"), Map.of(), Map.of()), "suffix install");
            }
            case CANCEL -> job.cancel();
            case CANCEL_THROW -> {
                job.cancel();
                throw new IllegalStateException("provider disappeared during cancellation");
            }
            case REENTER -> check(job.tick(this, 0, 8, () -> 0L) == 0, "reentrant tick");
        }
    }

    public long capacity(GraphRecipe<String> recipe, long requested) {
        if (job.suspended()) probesAfterPause++;
        trigger(Point.CAPACITY);
        return Math.min(1, requested);
    }

    public List<OutputObligations.ReturnChoice<String>> returnChoices(GraphRecipe<String> recipe, long runs) {
        trigger(Point.CONTRACT);
        return List.of();
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        check(runs == 1 && inputs.equals(Map.of("R", 1L)), "debit");
        if (recipe.id().equals("before")) oldRuns += runs;
        else newRuns += runs;
        trigger(Point.PUSH);
        check(job.accept("P", runs, false) == runs, "receipt");
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long amount) {
        check(key.equals("P"), "wrong delivery");
        delivered += amount;
        return amount;
    }

    public long refund(String key, long amount) {
        check(key.equals("R"), "wrong refund");
        refunded += amount;
        return amount;
    }

    private void run() {
        job.tick(this, 0, 8, () -> 0L);
        check(fired, "callback never reached");
        if (action == Action.SUSPEND || action == Action.REPLAN) {
            int allowed = point == Point.PUSH ? 1 : 0;
            check(oldRuns == allowed && job.held("R") == 2 - allowed, "post-barrier debit");
            check(probesAfterPause == 0, "provider polled after suspension");
            job.tick(this, 1, 8, () -> 0L);
            check(oldRuns == allowed, "dispatch while frozen");
            if (action == Action.SUSPEND) job.suspend(false);
            else job.abortReplan(epoch, "retry original");
        }
        if (action == Action.REPLACE) check(oldRuns == 0, "superseded recipe dispatched");
        if (action == Action.CANCEL || action == Action.CANCEL_THROW) check(oldRuns == 0, "cancelled recipe dispatched");
        for (int i = 2; i < 32 && !job.finished(); i++) job.tick(this, i, 8, () -> 0L);
        if (action == Action.CANCEL || action == Action.CANCEL_THROW) {
            check(job.state() == GraphJobRuntime.State.CANCELLED && refunded == 2 && delivered == 0, "refund");
        } else {
            check(job.state() == GraphJobRuntime.State.COMPLETED && delivered == 2 && refunded == 0, "completion");
            check(oldRuns + newRuns == 2 && newRuns == (action == Action.REPLACE ? 2 : 0), "run counts");
        }
        check(job.owned().isEmpty() && job.expected().isEmpty(), "outstanding custody");
    }

    public static void main(String[] args) {
        var failures = new ArrayList<String>();
        int tested = 0;
        for (var backend : GraphJobRuntime.Backend.values()) for (var point : Point.values()) for (var action : Action.values()) {
            if (point == Point.PUSH && action != Action.SUSPEND && action != Action.REENTER) continue;
            String id = backend + "/" + point + "/" + action;
            if (args.length != 0 && !id.contains(args[0])) continue;
            tested++;
            try {
                new GraphDispatchBarrierTest(backend, point, action).run();
                System.out.println("PASS " + id);
            } catch (RuntimeException | AssertionError ex) {
                failures.add(id + " " + ex);
                System.out.println("FAIL " + id + " " + ex);
            }
        }
        if (tested == 0 || !failures.isEmpty()) throw new AssertionError("tested=" + tested + " failures=" + failures);
    }
}
