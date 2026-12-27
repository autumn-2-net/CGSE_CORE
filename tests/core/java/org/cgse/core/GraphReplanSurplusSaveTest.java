// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** An explicit external commitment may outlive a replaced suffix that does not need it. */
public final class GraphReplanSurplusSaveTest implements GraphJobRuntime.Adapter<String> {
    private enum Source { DECLARED, EXTRA, INHERITED }
    private int pushes;
    private long delivered;
    private BigInteger returned = BigInteger.ZERO;
    private static final long MAX = Long.MAX_VALUE;

    private static GraphPlan<String> plan(String id, boolean extra, boolean byproduct) {
        var recipe = new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("Y", 1L)),
                byproduct ? Map.of("P", 1L, "X", 1L) : Map.of("P", 1L));
        return new GraphPlan<>("P", 1L, false, new PlanStep.Batch(id, 1L), Map.of(id, recipe),
                extra ? Map.of("Y", 1L, "X", MAX) : Map.of("Y", 1L),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
    }

    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    public long capacity(GraphRecipe<String> recipe, long requested) { return requested; }
    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long n, Map<String, Long> inputs) {
        check("new".equals(recipe.id()) && inputs.equals(Map.of("Y", 1L)) && n == 1, "wrong grant");
        pushes++;
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(String key, long n) { check("P".equals(key), "delivery"); delivered += n; return n; }
    public long refund(String key, long n) {
        check("X".equals(key), "refund");
        returned = returned.add(BigInteger.valueOf(n));
        return n;
    }

    private void run(GraphJobRuntime.Backend backend, Source source) {
        var incoming = Map.of("X", MAX);
        var old = plan("old", source == Source.INHERITED, false);
        var next = plan("new", source == Source.DECLARED, true);
        var job = new GraphJobRuntime<>(old, Map.of("Y", 1L), source == Source.INHERITED ? incoming : Map.of(), Map.of(), backend);
        var checkpoint = job.beginReplan();
        check(job.replaceSuffix(checkpoint.epoch(), next, Map.of(), source == Source.INHERITED ? Map.of() : incoming), "replacement");
        check(job.externalWaiting().equals(incoming), "dropped explicit incoming supply");
        check(job.tick(this, 0, 1, () -> 0L) == 1 && pushes == 1, "dispatch");
        var saved = job.snapshot();
        check(saved.deferredExternal().equals(Map.of("X", BigInteger.ONE)), "fixture did not spill one external unit");
        job = new GraphJobRuntime<>(saved);
        check(job.plan().result() == next.result(), "changed proof class");
        check(job.inFlight().equals(Map.of("P", 1L, "X", 1L)), "physical tickets");
        check(job.accept("P", 1, false) == 1 && job.accept("X", MAX, false) == MAX, "first window");
        job.tick(this, 1, 8, () -> 0L);
        check(job.accept("X", 1L, false) == 1, "last external unit");
        for (int t = 2; t < 16 && !job.finished(); t++) job.tick(this, t, 8, () -> 0L);
        check(job.state() == GraphJobRuntime.State.COMPLETED && pushes == 1 && delivered == 1
                && returned.equals(BigInteger.valueOf(MAX).add(BigInteger.ONE)), "lost or duplicated receipt");
    }

    public static void main(String[] args) {
        var failed = new ArrayList<String>();
        for (var backend : GraphJobRuntime.Backend.values()) for (var source : Source.values()) {
            String id = backend + "/" + source;
            try {
                new GraphReplanSurplusSaveTest().run(backend, source);
                System.out.println("PASS " + id);
            } catch (RuntimeException | AssertionError failure) {
                System.out.println("FAIL " + id + " " + failure);
                failed.add(id + " " + failure);
            }
        }
        if (!failed.isEmpty()) throw new AssertionError(failed);
    }
}
