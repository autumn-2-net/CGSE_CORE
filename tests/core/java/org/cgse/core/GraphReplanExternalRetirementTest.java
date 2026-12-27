// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A replaced prefix keeps owned materials and accepted flights. External requests only cover remaining need. */
public final class GraphReplanExternalRetirementTest implements GraphJobRuntime.Adapter<String> {
    enum Mode { UNUSED, DEFERRED_SAVE, REDUCED, UNCHANGED, EXTRA, IN_FLIGHT, OWNED }
    private final Mode mode;
    private final GraphJobRuntime.Backend backend;
    private GraphJobRuntime<String> job;
    private long prefix, suffix, delivered, refunded;
    GraphReplanExternalRetirementTest(GraphJobRuntime.Backend backend, Mode mode) {
        this.backend = backend;
        this.mode = mode;
    }
    private void check(boolean ok, String cause) {
        if (!ok) throw new AssertionError(cause + " " + job.state() + " held=" + job.owned()
                + " external=" + job.externalWaitingExact() + " flights=" + job.inFlight()
                + " delivered=" + delivered + " refunded=" + refunded);
    }
    private static GraphRecipe.Slot<String> slot(String material, long amount) {
        return new GraphRecipe.Slot<>(material, amount);
    }
    private static GraphPlan<String> plan(String id, long x, boolean y, boolean byproduct) {
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        if (x > 0) inputs.add(slot("X", x));
        if (y) inputs.add(slot("Y", 1L));
        var recipe = new GraphRecipe<>(id, id, inputs, byproduct ? Map.of("P", 1L, "X", 1L) : Map.of("P", 1L));
        return new GraphPlan<>("P", 1L, false, new PlanStep.Batch(id, 1L), Map.of(id, recipe),
                recipe.inputs(), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }
    public long capacity(GraphRecipe<String> r, long requested) { return requested; }
    public GraphJobRuntime.Outcome push(GraphRecipe<String> r, long runs, Map<String, Long> inputs) {
        check(inputs.equals(r.inputs()) && runs == 1L, "unexpected debit");
        if (r.id().equals("first")) prefix++;
        else if (r.id().equals("new")) suffix++;
        else throw new AssertionError("dispatched retired suffix");
        // The test delivers only actually produced outputs later, after any reload.
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(String key, long n) { check(key.equals("P"), "delivery"); delivered += n; return n; }
    public long refund(String key, long n) { check(key.equals("X"), "byproduct"); refunded += n; return n; }

    private void run() {
        boolean byproduct = mode == Mode.UNUSED || mode == Mode.DEFERRED_SAVE;
        long external = switch (mode) {
            case DEFERRED_SAVE -> Long.MAX_VALUE;
            case REDUCED -> 8L;
            case UNCHANGED -> 2L;
            default -> 1L;
        };
        long demand = switch (mode) {
            case UNUSED, DEFERRED_SAVE -> 0L;
            case REDUCED, UNCHANGED, EXTRA -> 2L;
            default -> 1L;
        };
        boolean flight = mode == Mode.IN_FLIGHT;
        if (flight) {
            var first = new GraphRecipe<>("first", "first", List.of(slot("Y", 1L)), Map.of("X", 1L));
            var last = new GraphRecipe<>("old", "old", List.of(slot("X", 2L)), Map.of("P", 1L));
            var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("first", 1), new PlanStep.Batch("old", 1)));
            var old = new GraphPlan<>("P", 1L, false, word, Map.of("first", first, "old", last),
                    Map.of("Y", 1L, "X", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            job = new GraphJobRuntime<>(old, Map.of("Y", 1L), Map.of("X", 1L), Map.of(), backend);
            check(job.tick(this, 0, 1, () -> 0L) == 1 && prefix == 1 && job.inFlight("X") == 1, "prefix custody");
        } else {
            var old = plan("old", mode == Mode.OWNED ? 2 : external, true, false);
            var held = mode == Mode.OWNED ? Map.of("Y", 1L, "X", 1L) : Map.of("Y", 1L);
            job = new GraphJobRuntime<>(old, held, Map.of("X", external), Map.of(), backend);
        }
        var checkpoint = job.beginReplan();
        var replacement = plan("new", demand, !flight, byproduct);
        var extra = PlanningInventory.requirements(replacement.initial(), job.forecastInventory(), Map.of("X", 1L));
        check(extra.needed().isEmpty(), "real extraction unexpected");
        check(job.replaceSuffix(checkpoint.epoch(), replacement, Map.of(), extra.emitted()), "suffix installation");
        if (flight) check(job.inFlight("X") == 1 && job.inFlight().equals(Map.of("X", 1L)), "lost physical owner");
        // New supply covers only the unmet amount. IN_FLIGHT receives its old physical flight here.
        if (mode != Mode.OWNED && demand != 0) check(job.accept("X", demand, false) == demand, "receipt");
        check(job.tick(this, 1, 1, () -> 0L) == 1 && suffix == 1, "new suffix dispatch");
        if (mode == Mode.DEFERRED_SAVE) job = new GraphJobRuntime<>(job.snapshot());
        if (byproduct) check(job.accept("X", 1L, false) == 1L, "byproduct arrival");
        check(job.accept("P", 1L, false) == 1L, "target arrival");
        for (int t = 2; t < 16 && !job.finished(); t++) job.tick(this, t, 8, () -> 0L);
        check(job.state() == GraphJobRuntime.State.COMPLETED && delivered == 1 && refunded == (byproduct ? 1 : 0)
                && job.owned().isEmpty() && job.expected().isEmpty() && job.externalWaitingExact().isEmpty()
                && job.inFlight().isEmpty() && suffix == 1, "stale supply blocked completion");
    }

    public static void main(String[] args) {
        var failures = new ArrayList<String>();
        for (var backend : GraphJobRuntime.Backend.values()) for (var mode : Mode.values()) {
            String id = backend + "/" + mode;
            try {
                new GraphReplanExternalRetirementTest(backend, mode).run();
                System.out.println("PASS " + id);
            } catch (RuntimeException | AssertionError failure) {
                System.out.println("FAIL " + id + " " + failure);
                failures.add(id + " " + failure);
            }
        }
        if (!failures.isEmpty()) throw new AssertionError(failures);
    }
}
