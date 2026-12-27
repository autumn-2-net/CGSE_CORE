// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.cgse.core.CountPeriodPipelineTest.recipe;

/** Two shared fixtures, a minimum charge at the join, and a tool returned after use. */
public final class CountPeriodContinuationTest {
    private static int checked;

    public static void main(String[] args) {
        competingSuffix();
        handoff(false);
        handoff(true);
        for (int k : new int[]{2, 3, 5, 9, 17}) {
            for (boolean reverse : new boolean[]{false, true}) {
                var recipes = line(k, reverse);
                for (int shift = 0; shift < recipes.size(); shift++) {
                    Collections.rotate(recipes, 1);
                    check(recipes, k, reverse, true);
                    check(recipes, k, reverse, false);
                }
            }
        }
        System.out.println("CountPeriodContinuationTest passed " + checked + " continuation checks");
    }

    // Both the original order and its replacement must pay for their
    // encoded steps until the assembly owner is done with them.
    private static void handoff(boolean cancel) {
        var stop = new AtomicBoolean();
        var pool = new PlanningMemory(65536);
        var budget = new PlanningBudget(0, 500000, 500000, 8192, 1L << 20, stop::get, System::nanoTime, true)
                .memory(pool);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var counts = new BigInteger[9];
        var expected = new LinkedHashMap<String, BigInteger>();
        var stock = Map.of("w0", 1L, "g", 1L);
        for (int i = 0; i < counts.length; i++) {
            var out = i + 1 == counts.length ? Map.of("w0", 1L, "T", 1L, "g", 1L) : Map.of("w" + (i + 1), 1L, "g", 1L);
            recipes.add(recipe("r" + i, Map.of("w" + i, 1L, "g", 1L), out));
            expected.put("r" + i, counts[i] = BigInteger.valueOf(7));
        }
        try (var model = CountScheduleInput.fixed(recipes, Map.of("T", counts[0]), stock, Set.of(), budget);
             var work = CountSchedule.forFlow(model, counts, budget, false).retainWitnessForAssembly()) {
            while (!work.step()) {
                if (cancel && work.checkingOrder()) stop.set(true);
            }
            if (cancel) throw new AssertionError("Did not cancel during order validation");
            CountPeriodBoundaryTest.replay(work.witness(), recipes, stock, expected);
            // This whole period fits before the component index. A
            // second incidence traversal here used to take >450 work.
            if (budget.searchWork() > 400)
                throw new AssertionError("Repeated topology scan " + budget.searchWork());
            var fold = work.takeFold();
            if (fold == null || fold.word() != work.witness() || fold.counts() != null || work.takeFold() != null)
                throw new AssertionError("Expected a single arithmetic handoff without inferred counts");
            for (var held : List.of(stock, Map.of("g", 1L))) {
                try (var trial = new AllocationSearch.Candidate<>(work.witness(), fold.bindings(),
                        "T", 7, held, Map.of(), Set.of(), false, true, false, budget, System.nanoTime()).fromSchedule(fold)) {
                    while (!trial.step()) {}
                    if (trial.summary != fold.summary() || (trial.plan != null) != held.containsKey("w0"))
                        throw new AssertionError("Wrong arithmetic or startup stock");
                    if (trial.plan != null) {
                        if (trial.plan.knownPatternTimes() != null || !trial.plan.patternTimesExact().equals(expected))
                            throw new AssertionError("Unverified period counts");
                        PlanVerifier.verify(trial.plan);
                        PlanVerifier.verifyRuntimeInventory(trial.plan);
                    }
                }
            }
            long retained = budget.reservedBytes();
            if (!work.retryAfterRejectedWitness() || budget.reservedBytes() >= retained)
                throw new AssertionError("Rejected window still owns its program");
            if (work.takeFold() != null) throw new AssertionError("Stale arithmetic");
            while (!work.step()) {}
            CountPeriodBoundaryTest.replay(work.witness(), recipes, stock, expected);
        } catch (CancellationException ex) {
            if (!stop.get()) throw ex;
        } finally {
            if (budget.reservedBytes() != 0 || pool.used() != 0) throw new AssertionError("Window reservation leaked");
            budget.closeMemory();
        }
    }

    // A single turn opens with 27 A and 5 B. It cannot pay the 8 B
    // transition. Grouping three turns works. Pay prime/relay/start/feed
    // followed by three returns, three times. Ship three, then run the
    // remaining converters nine and twelve times. A and B both end at zero.
    private static void competingSuffix() {
        var recipes = List.of(
                recipe("feed", Map.of("ticket", 1L, "A", 1L, "B", 1L), Map.of("C", 6L)),
                recipe("relay", Map.of("D", 1L), Map.of("permit", 1L)),
                recipe("prime", Map.of("A", 6L), Map.of("D", 1L)),
                recipe("ship", Map.of("B", 2L), Map.of("T", 1L, "A", 2L)),
                recipe("return", Map.of("C", 1L), Map.of("D", 1L, "B", 2L)),
                recipe("start", Map.of("permit", 1L, "B", 8L), Map.of("ticket", 1L)),
                recipe("coarse", Map.of("A", 6L), Map.of("D", 1L)),
                recipe("fine", Map.of("A", 1L), Map.of("D", 1L)));
        var counts = new long[]{3, 3, 3, 3, 9, 3, 9, 12};
        verify(recipes, counts, 3, Map.of("A", 81L, "B", 15L), true);
        verify(recipes, counts, 3, Map.of("A", 81L, "B", 14L), false);
    }

    // One pass uses the fixture C in two branches. The join needs k tokens P
    // at once and returns all of them. The second fixture D serves two steps.
    // Reverse the entire material path, renaming the external source and sink.
    private static List<GraphRecipe<String>> line(int k, boolean reverse) {
        var result = new ArrayList<GraphRecipe<String>>();
        class Line {
            void add(String id, Map<String, Long> in, Map<String, Long> out) {
                result.add(reverse ? recipe(id, out, in) : recipe(id, in, out));
            }
        }
        var line = new Line();
        line.add("prepare", Map.of(reverse ? "T" : "R", 1L), Map.of("A", 1L, "B", 1L));
        line.add("first", Map.of("A", 1L, "C", 1L, "G", 4L), Map.of("U", 1L, "G", 3L));
        line.add("make", Map.of("U", 1L), Map.of("L", 1L, "C", 1L, "P", 1L));
        line.add("second", Map.of("B", 1L, "C", 1L), Map.of("V", 1L));
        line.add("release", Map.of("V", 1L), Map.of("M", 1L, "C", 1L));
        line.add("gate", Map.of("L", 1L, "M", 1L, "P", (long) k), Map.of("W", 1L, "P", (long) k));
        line.add("process", Map.of("W", 1L, "D", 1L, "P", 1L), Map.of("Y", 1L));
        line.add("handoff", Map.of("Y", 1L), Map.of("Z", 1L, "D", 1L));
        line.add("pack", Map.of("Z", 1L, "D", 1L), Map.of("X", 1L));
        line.add("ship", Map.of("X", 1L), Map.of(reverse ? "R" : "T", 1L, "D", 1L, "G", 1L));
        return result;
    }

    private static void check(List<GraphRecipe<String>> recipes, int k, boolean reverse, boolean funded) {
        // k preparations followed by k joins and k shipments can repeat.
        // The last preparation still needs four G before its refund of three.
        // Reversing a complete trace exchanges the same two markings.
        long n = k * 3L;
        var stock = Map.of("R", n, "C", 1L, "D", 1L, "G", k + (funded ? 3L : 2L));
        var counts = new long[recipes.size()];
        Arrays.fill(counts, n);
        verify(recipes, counts, n, stock, funded);
    }

    private static void verify(List<GraphRecipe<String>> recipes, long[] runs, long target,
                               Map<String, Long> stock, boolean funded) {
        var budget = new PlanningBudget(0, 500_000, 500_000, 8192, 8L << 20, () -> false, System::nanoTime, true);
        var counts = Arrays.stream(runs).mapToObj(BigInteger::valueOf).toArray(BigInteger[]::new);
        long incidences = 0;
        var expected = new LinkedHashMap<String, BigInteger>();
        for (int i = 0; i < recipes.size(); i++) {
            var r = recipes.get(i);
            incidences += r.inputs().size() + r.outputs().size();
            expected.put(r.id(), counts[i]);
        }
        try (var model = CountScheduleInput.fixed(recipes, Map.of("T", BigInteger.valueOf(target)), stock, Set.of(), budget);
             var window = CountPeriodWindow.create(model, counts, incidences, 8192, BigInteger.ONE, budget)) {
            while (!window.step()) budget.check();
            if ((window.result() != null) != funded)
                throw new AssertionError("stock=" + stock + " funded=" + funded + " first=" +
                        recipes.get(0).id() + " " + budget.diagnostics());
            if (funded) CountPeriodBoundaryTest.replay(window.result(), recipes, stock, expected);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("retained window memory");
        checked++;
    }
}
