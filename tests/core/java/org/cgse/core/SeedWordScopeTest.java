// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;

/** Physical output, logical read, and transient startup credit are distinct. */
public final class SeedWordScopeTest {
    private static GraphRecipe<String> row(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.forEach((key, qty) -> slots.add(new GraphRecipe.Slot<>(key, qty)));
        return new GraphRecipe<>(id, id, slots, outputs);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 32L << 20, () -> false, System::nanoTime);
    }

    private static void verify(GraphPlan<String> plan, Map<String, Long> stock) {
        PlanVerifier.verify(plan.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
        var gap = new TreeMap<String, BigInteger>();
        plan.initialExact().forEach((k, n) -> {
            var v = n.subtract(BigInteger.valueOf(stock.getOrDefault(k, 0L)));
            if (v.signum() > 0) gap.put(k, v);
        });
        if (!plan.missingExact().equals(gap)) throw new AssertionError("Invoice " + plan.missingExact() + " vs " + gap);
    }

    private static void check(GraphRecipe<String> old, List<GraphRecipe<String>> alternatives, Map<String, Long> stock,
            Map<String, Long> before, Map<String, Long> mandatory, boolean force, boolean reverse) {
        var all = new ArrayList<>(alternatives);
        all.add(reverse ? all.size() : 0, old);
        var compiler = new GraphCompiler<>(all);
        var gap = new HashMap<String, Long>();
        old.inputs().forEach((k, n) -> {
            long missing = n - stock.getOrDefault(k, 0L);
            if (missing > 0) gap.put(k, missing);
        });
        var initial = new GraphPlan<>("T", 1, true, new PlanStep.Batch(old.id(), 1), Map.of(old.id(), old),
                old.inputs(), before, gap,
                gap.isEmpty() ? GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL : GraphPlan.Result.MISSING_INPUT, 0, 0);
        verify(initial, stock);
        var b = budget();
        try (var trial = new SeedOptimization<>(compiler, initial, stock, mandatory, Set.of(), Set.of(), force, b)) {
            trial.publishTo(p -> {
                verify(p, stock);
                var claim = p.seedOptimality();
                if (claim != null
                        && (claim.lowerTypeBound() > mandatory.size()
                                || claim.quantitiesParetoProven() && !p.seeds().equals(mandatory)))
                    throw new AssertionError("Premature proof " + claim + " " + p.seeds());
            });
            while (!trial.step()) {
            }
            var plan = trial.result();
            var claim = plan.seedOptimality();
            if (plan.patternTimesExact().containsKey(old.id()) || !plan.seeds().equals(mandatory) || claim == null
                    || !claim.cardinalityProven() || !claim.quantitiesParetoProven())
                throw new AssertionError(old.id() + " missed alternate " + plan.seeds() + " " + claim);
            verify(plan, stock);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Leak");
        }
    }

    private static void read(boolean force, boolean reverse) {
        for (long a : new long[] {1, 3}) {
            var real = row("real", Map.of("A", a), Map.of("A", a, "T", 1L));
            var read = new GraphRecipe<>(
                    "read", "read", List.of(new GraphRecipe.Slot<>(new String("A"), a, 0, true, true)), real.outputs());
            var minimum = a == 1 ? Map.<String, Long>of() : Map.of("A", 1L);
            for (long n : new long[] {0, 1, a}) {
                var stock = n == 0 ? Map.<String, Long>of() : Map.of("A", n);
                check(real, List.of(read), stock, real.inputs(), minimum, force, reverse);
                var rows = reverse ? List.of(read, real) : List.of(real, read);
                var b = budget();
                var solve = new GraphPlanningWork<>(
                        new GraphCompiler<>(rows), "T", 1, stock, Set.of(), minimum, true, force, b)
                                    .catalysts(CatalystPolicy.MINIMAL)
                                    .missingPreview(true);
                try {
                    while (!solve.step()) {
                    }
                    var p = solve.result();
                    verify(p, stock);
                    if (!p.initial().equals(real.inputs()) || !p.seeds().equals(minimum))
                        throw new AssertionError("Same read, different loan " + p.seeds() + " " + p.seedOptimality());
                } finally {
                    solve.close();
                    if (b.reservedBytes() != 0) throw new AssertionError("Work leak");
                }
            }
        }
    }

    private static void crossing(boolean reverse) {
        // B must be read before it is consumed. A is returned by an
        // independent recipe, so the opening A is needed, not cyclic.
        var old = row("old", Map.of("A", 1L, "B", 1L), Map.of("A", 1L, "T", 1L));
        var first = new GraphRecipe<>("first", "first",
                List.of(new GraphRecipe.Slot<>("A", 1L), new GraphRecipe.Slot<>("B", 1L, 1, true, true)),
                Map.of("B", 1L, "W", 1L));
        var back = row("back", Map.of("B", 1L), Map.of("A", 1L, "J", 1L));
        var end = row("end", Map.of("W", 1L, "J", 1L), Map.of("T", 1L));
        for (var stock : List.of(old.inputs(), Map.of("B", 1L)))
            check(old, List.of(first, back, end), stock, Map.of("A", 1L), Map.of(), true, reverse);

        // In contrast, a real return of B gives a return path A -> B -> A.
        var loops = new SeedLoops<String>();
        loops.include(row("physical", first.inputs(), first.outputs()));
        loops.include(back);
        loops.begin("A");
        var b = budget();
        while (loops.pending() != null)
            if (loops.advance(b)) return;
        throw new AssertionError("Missing physical cycle");
    }

    private static void target(boolean reverse) {
        var old = row("two", Map.of("T", 2L, "B", 1L), Map.of("T", 3L, "W", 1L));
        var first = new GraphRecipe<>("spend", "spend",
                List.of(new GraphRecipe.Slot<>("T", 2L), new GraphRecipe.Slot<>("B", 1L, 1, true, true)),
                Map.of("B", 1L, "W", 1L));
        var back = row("back", Map.of("B", 1L), Map.of("T", 3L));
        // Same gross and net output. Only one T is reserved at the end.
        check(old, List.of(first, back), old.inputs(), Map.of("T", 2L, "W", 1L), Map.of("T", 1L, "W", 1L), true,
                reverse);
    }

    private static void dormant(boolean live) {
        var physical = row("physical", Map.of("A", 1L), Map.of("A", 1L, "T", 1L));
        var read = new GraphRecipe<>(
                "read", "read", List.of(new GraphRecipe.Slot<>("A", 1L, 0, true, true)), physical.outputs());
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("physical", 0), new PlanStep.Batch("read", 1),
                new PlanStep.Batch("physical", live ? 1 : 0)));
        var stock = Map.of("A", 1L);
        var b = budget();
        try (var probe = new AllocationSearch.Candidate<>(word, Map.of("physical", physical, "read", read), "T",
                     live ? 2 : 1, stock, Map.of(), Set.of(), true, true, false, b, System.nanoTime())) {
            while (!probe.step()) {
            }
            if (probe.plan == null || !probe.plan.seeds().equals(live ? stock : Map.of()))
                throw new AssertionError("Zero run " + live);
            verify(probe.plan, stock);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Allocation leak");
        }
    }

    private static void repeated() {
        var a = row("a", Map.of("A", 1L), Map.of("T", 1L));
        var b = budget();
        try (var search = new BackwardCoverability<>(List.of(a), Map.of("A", BigInteger.TWO),
                     Map.of("T", BigInteger.TWO), Set.of(), List.of(), b, 20000)) {
            search.retainFrontier();
            while (!search.step()) {
            }
            if (!search.resumeAfterRejection()) throw new AssertionError("No repeat to reject");
            while (!search.step()) {
            }
            var alt = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 1), new PlanStep.Batch("a", 1)));
            if (!alt.equals(search.witness())) throw new AssertionError("Skipped unit edge " + search.witness());
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Repeat leak");
        }
    }

    private static void continuation(boolean cancel) throws Exception {
        var b = budget();
        var p = row("first", Map.of("A", 1L), Map.of("T", 1L));
        var q = row("second", Map.of("B", 1L), Map.of("T", 1L));
        var pool = Executors.newSingleThreadExecutor();
        try (var search = new BackwardCoverability<>(List.of(p, q), Map.of("A", BigInteger.ONE, "B", BigInteger.ONE),
                     Map.of("T", BigInteger.ONE), Set.of(), List.of(), b, 20000)) {
            search.retainFrontier();
            for (var r : List.of(p, q)) {
                while (!search.step()) {
                }
                var path = (PlanStep.Sequence) search.witness();
                if (!path.children().equals(List.of(new PlanStep.Batch(r.id(), 1))) || !search.resumeAfterRejection())
                    throw new AssertionError("Missing alternate " + path);
                if (cancel) {
                    b.cancel();
                    try {
                        search.step();
                        throw new AssertionError("Ignored cancellation");
                    } catch (CancellationException expected) {
                        return;
                    }
                }
            }
            while (!pool.submit(search::step).get()) {
            }
            if (search.result() != BackwardCoverability.Result.UNKNOWN || search.witness() != null)
                throw new AssertionError("Rejected physical plan became a proof");
        } finally {
            pool.shutdownNow();
            if (b.reservedBytes() != 0) throw new AssertionError("Frontier leak");
        }
    }

    public static void main(String[] args) throws Exception {
        repeated();
        for (boolean flag : List.of(false, true)) {
            dormant(flag);
            read(true, flag);
            read(false, flag);
            crossing(flag);
            target(flag);
            continuation(flag);
        }
    }
}
