// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reentrant single-owner callbacks and reloading a runtime whose epoch restarts at one. */
public final class ReplanReentrantOwnerTest implements ReplanCoordinator.Host<String, String> {
    private enum Action { PLAN_CLEAR, PLAN_THROW, INSTALL_CLEAR, INSTALL_REPLACE, WATCH_CLEAR, WATCH_REPLACE, RESTORE_COLLISION }
    private final Action action;
    private final ReplanCoordinator<String, String> coordinator = new ReplanCoordinator<>();
    private GraphJobRuntime<String> job;
    private final PlanningRequest<String, String> first = request(), second = request();
    private int installs, watches, failures;
    private Runnable callback;

    private static PlanningRequest<String, String> request() {
        return new PlanningRequest<>(new PlanningBudget(0, 100_000, () -> false));
    }

    private ReplanReentrantOwnerTest(GraphJobRuntime.Backend backend, Action action) {
        this.action = action;
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("R", 1L, 0)), Map.of("P", 1L));
        var plan = new GraphPlan<>("P", 1L, false, new PlanStep.Batch("make", 1L), Map.of("make", recipe),
                Map.of("R", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
    }

    private void drop(boolean replace) {
        job.abortReplan(coordinator.checkpoint().epoch(), "");
        coordinator.clear(false);
        if (replace) check(coordinator.begin(job, checkpoint -> second), "new request");
    }

    public String install(String selected) {
        installs++;
        if (action == Action.INSTALL_CLEAR) drop(false);
        if (action == Action.INSTALL_REPLACE) drop(true);
        return "OLD_MISSING";
    }

    public void watch(Set<String> keys, Runnable changed) {
        watches++;
        callback = changed;
        if (action == Action.WATCH_CLEAR) drop(false);
        if (action == Action.WATCH_REPLACE) drop(true);
    }

    public void failed(String diagnostic, ReplanCoordinator.Failure failure) { failures++; }

    private void run() {
        if (action == Action.PLAN_CLEAR || action == Action.PLAN_THROW) {
            RuntimeException original = new IllegalStateException("capture failed after host disposal");
            try {
                boolean started = coordinator.begin(job, checkpoint -> {
                    drop(false);
                    if (action == Action.PLAN_THROW) throw original;
                    return first;
                });
                check(action == Action.PLAN_CLEAR && !started && first.isCancelled(), "orphan future after disposal");
            } catch (RuntimeException failure) {
                check(action == Action.PLAN_THROW && failure == original, "lost original exception " + failure);
            }
            check(!coordinator.hasRequest() && coordinator.checkpoint() == null, "orphan request");
            return;
        }
        check(coordinator.begin(job, checkpoint -> first), "start");
        if (action == Action.RESTORE_COLLISION) {
            long oldEpoch = coordinator.checkpoint().epoch();
            job = new GraphJobRuntime<>(job.snapshot());
            check(job.beginReplan().epoch() == oldEpoch, "fixture requires local epoch collision");
        }
        first.complete("OLD");
        var result = coordinator.update(job, 5100, this);
        check(failures == 0, "retired diagnostic advanced failure backoff");
        check(result == ReplanCoordinator.Update.STALE || result == ReplanCoordinator.Update.IDLE
                || result == ReplanCoordinator.Update.WAITING, "stale result " + result);
        if (action == Action.RESTORE_COLLISION) {
            check(installs == 0 && watches == 0, "old future offered to new runtime");
        } else if (action == Action.WATCH_REPLACE || action == Action.INSTALL_REPLACE) {
            if (callback != null) callback.run();
            check(coordinator.hasRequest() && coordinator.checkpoint() != null
                    && job.replanCurrent(coordinator.checkpoint().epoch()) && !second.isCancelled(), "replacement clobbered");
            check(job.reason().equals("REPLANNING"), "old diagnostic reused");
            check(watches == (action == Action.WATCH_REPLACE ? 1 : 0), "stale watch installed");
        } else {
            check(!coordinator.hasRequest() && coordinator.checkpoint() == null, "disposed request reinstated");
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        var failed = new ArrayList<String>();
        for (var backend : GraphJobRuntime.Backend.values()) for (var action : Action.values()) {
            String id = backend + "/" + action;
            try {
                new ReplanReentrantOwnerTest(backend, action).run();
                System.out.println("PASS " + id);
            } catch (RuntimeException | AssertionError failure) {
                System.out.println("FAIL " + id + " " + failure);
                failed.add(id + " " + failure);
            }
        }
        if (!failed.isEmpty()) throw new AssertionError(failed);
    }
}
