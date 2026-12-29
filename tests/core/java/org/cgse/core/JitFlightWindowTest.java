// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.GraphJobRuntime.Outcome;

/** A full in-flight window must not put the next machine on a provider retry timer. */
public final class JitFlightWindowTest implements GraphJobRuntime.Adapter<String> {
    private static final int WINDOW = 4096;
    private int probes, pushes;
    private long delivered, refunded;

    public static void main(String[] args) {
        for (var backend : Backend.values()) for (boolean reload : List.of(false, true))
            new JitFlightWindowTest().run(backend, reload);
    }

    private void run(Backend backend, boolean reload) {
        var recipe = new GraphRecipe<>("p", "p", List.of(new GraphRecipe.Slot<>("raw", 1)),
                Map.of("primary", 1L, "bonus", 1L));
        long total = WINDOW + 1;
        var plan = new GraphPlan<>("primary", total, false, new PlanStep.Batch("p", total),
                Map.of("p", recipe), Map.of("raw", total), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        if (job.tick(this, 0, WINDOW, () -> 0L) != WINDOW) throw new AssertionError("Window not filled");
        var saved = job.snapshot();
        if (reload) job = new GraphJobRuntime<>(saved);
        int fullProbes = probes;
        if (job.tick(this, 1, 16, () -> 0L) != 0 || !job.reason().equals("WAIT_IN_FLIGHT_LIMIT") ||
                job.accept("primary", 1, false) != 1 || job.accept("bonus", 1, true) != 1 ||
                job.tick(this, 2, 16, () -> 0L) != 0 || probes != fullProbes || pushes != WINDOW)
            throw new AssertionError("A partial or simulated receipt left the window early");
        if (job.accept("bonus", 1, false) != 1 || job.tick(this, 3, 16, () -> 0L) != 1 ||
                pushes != total || job.inFlight("primary") != WINDOW || job.inFlight("bonus") != WINDOW)
            throw new AssertionError("Freed slot left idle on " + backend + " reload=" + reload);
        if (job.accept("bonus", WINDOW, false) != WINDOW || job.accept("primary", WINDOW, false) != WINDOW)
            throw new AssertionError("Late receipts lost");
        job.tick(this, 4, 16, () -> 0L);
        if (job.state() != GraphJobRuntime.State.COMPLETED || job.backend() != backend ||
                delivered != total || refunded != total || !job.owned().isEmpty() || !job.expected().isEmpty() ||
                saved.obligations().flights().size() != WINDOW ||
                !saved.obligations().flights().get(0).remaining().equals(recipe.executionOutputs()))
            throw new AssertionError("Receipt or snapshot corruption");
    }

    public long capacity(GraphRecipe<String> recipe, long requested) {
        probes++;
        return 1;
    }

    public Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        if (runs != 1 || !inputs.equals(Map.of("raw", 1L))) throw new AssertionError("Invalid debit");
        pushes++;
        return Outcome.ACCEPTED;
    }

    public long deliver(String key, long amount) {
        if (!key.equals("primary")) throw new AssertionError(key);
        delivered += amount;
        return amount;
    }

    public long refund(String key, long amount) {
        if (!key.equals("bonus")) throw new AssertionError(key);
        refunded += amount;
        return amount;
    }
}
