// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** A peeled suffix keeps independent count and schedule producers through restoration. */
public final class CountShellTransferTest {
    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            run(reverse, 0);
            run(reverse, 1);
            run(reverse, 2);
        }
        fullyPeeled();
        System.out.println("Residual candidate attribution, retirement and interrupted lift passed");
    }

    private static void run(boolean reverse, int cancelAfter) {
        var catalog = new LinkedHashMap<String, GraphRecipe<String>>();
        var demand = new LinkedHashMap<String, Long>();
        for (int position = 0; position < 4; position++) {
            int i = reverse ? 3 - position : position;
            String key = "item" + i;
            demand.put(key, i + 1L);
            for (long cost : List.of(1L, 2L)) {
                String id = i + "-" + cost;
                catalog.put(id, HistoricalFixtures.r(id, Map.of("raw", cost), Map.of(key, 1L)));
            }
        }
        catalog.put("finish", HistoricalFixtures.r("finish", demand, Map.of("goal", 1L)));
        var b = new PlanningBudget(0, 200_000, 8L << 20, () -> false, System::nanoTime);
        b.enableAlgorithmMetrics();
        try (var model = RecipeCountModel.forShell(List.copyOf(catalog.values()), Map.of("goal", ONE),
                Map.of("raw", 10L), Set.of(), b); var shell = CountShellProjectionTest.compile(model, "goal")) {
            long base = b.reservedBytes();
            try (var p = new CountShellSearch<>(model, shell)) {
                var queue = new AnytimeQueue(b);
                queue.add(p, "count_suffix", PlanningBudget.WORK_SCALE, 0);
                boolean done;
                do {
                    try (var turn = queue.select().begin()) { done = p.step(); }
                    if (!done && (p.counts() != null || p.witness() != null))
                        throw new AssertionError("exposed a vector before restoring the word");
                    if (cancelAfter != 0 && !done && candidates(b) == cancelAfter) {
                        if (events(b, "count_quick_") != 1 || events(b, "count_schedule_") != cancelAfter - 1)
                            throw new AssertionError("wrong producer at handoff " + cancelAfter);
                        b.cancel();
                        try { p.step(); throw new AssertionError("ignored cancellation"); }
                        catch (CancellationException expected) {}
                        if (p.counts() != null || p.witness() != null) throw new AssertionError("cancelled word escaped");
                        if (candidates(b) != cancelAfter) throw new AssertionError("cancellation published a candidate");
                        break;
                    }
                } while (!done);
                if (b.reservedBytes() != base) throw new AssertionError("retired residual retained");
                if (done) {
                    if (cancelAfter != 0 || p.witness() == null) throw new AssertionError("missing handoff");
                    var owner = b.sourceOf(p.counts());
                    var physical = b.sourceOf(p.witness());
                    if (owner == null || !owner.startsWith("count_quick_") ||
                            physical == null || !physical.startsWith("count_schedule_") ||
                            candidates(b) != 2 || !publishedOnce(b, owner) || !publishedOnce(b, physical))
                        throw new AssertionError("lost or duplicated producers " + owner + " and " + physical);
                    var checked = HistoricalFixtures.summary(p.witness(), catalog);
                    if (!BigInteger.TEN.equals(checked.need().get("raw")) || !ONE.equals(checked.delta().get("goal")) ||
                            demand.keySet().stream().anyMatch(k -> checked.need().getOrDefault(k, ZERO).signum() > 0))
                        throw new AssertionError("unfunded prefix");
                    long work = b.searchWork();
                    if (!p.step() || work != b.searchWork() || candidates(b) != 2)
                        throw new AssertionError("restarted the residual");
                }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked shell ownership");
    }

    private static long candidates(PlanningBudget b) {
        return events(b, "");
    }

    private static long events(PlanningBudget b, String prefix) {
        return b.algorithmMetrics().algorithms().entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix))
                .mapToLong(entry -> entry.getValue().events().getOrDefault(AlgorithmEvent.CANDIDATE, 0L)).sum();
    }

    private static boolean publishedOnce(PlanningBudget b, String owner) {
        var usage = b.algorithmMetrics().algorithms().get(owner);
        return usage != null && usage.events().getOrDefault(AlgorithmEvent.CANDIDATE, 0L) == 1;
    }

    static void joint(PlanningBudget b, CountShellCompilation.Proposal proposal, String prefix) {
        var counts = proposal.counts();
        var word = proposal.witness();
        var owner = b.sourceOf(counts);
        if (owner == null || !owner.startsWith(prefix) || !owner.equals(b.sourceOf(word)) ||
                candidates(b) != 1 || !publishedOnce(b, owner))
            throw new AssertionError("expected one producer for counts and program");
        long paid = b.searchWork();
        if (!proposal.step() || proposal.counts() != counts || proposal.witness() != word ||
                paid != b.searchWork() || candidates(b) != 1)
            throw new AssertionError("restarted a completed proposal");
    }

    private static void fullyPeeled() {
        var recipe = HistoricalFixtures.r("finish", Map.of("raw", 1L), Map.of("goal", 1L));
        var b = new PlanningBudget(0, 200_000, 8L << 20, () -> false, System::nanoTime);
        b.enableAlgorithmMetrics();
        try (var model = RecipeCountModel.forShell(List.of(recipe), Map.of("goal", ONE), Map.of("raw", 1L), Set.of(), b);
             var shell = CountShellProjectionTest.compile(model, "goal");
             var proposal = new CountShellSearch<>(model, shell)) {
            while (!proposal.step()) {}
            joint(b, proposal, "count_quick_");
            if (!Map.of("finish", ONE).equals(PlanCountComputation.of(proposal.witness())))
                throw new AssertionError("lost the fixed suffix");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked fixed suffix");
    }
}
