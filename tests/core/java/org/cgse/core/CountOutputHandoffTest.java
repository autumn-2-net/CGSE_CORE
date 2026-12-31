// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.Executors;

import static java.math.BigInteger.*;
import static org.cgse.core.AlgorithmEvent.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** One reported output per producer across lifts, peer handoffs and publication. */
public final class CountOutputHandoffTest {
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static long events(PlanningBudget budget, AlgorithmEvent event) {
        return budget.algorithmMetrics().instances().stream()
                .mapToLong(r -> r.usage().events().getOrDefault(event, 0L)).sum();
    }

    private static void identity() throws Exception {
        var b = new PlanningBudget(0, 10_000, () -> false);
        b.enableAlgorithmMetrics();
        var queue = new AnytimeQueue(b);
        var left = queue.add("left", "producer");
        var right = queue.add("right", "producer");
        BigInteger[] point = {ONE, ZERO};
        var workers = Executors.newFixedThreadPool(2);
        try {
            var a = workers.submit(() -> CountCursor.produced(point, b, left));
            var c = workers.submit(() -> CountCursor.produced(point, b, right));
            a.get();
            c.get();
            CountCursor.produced(CountCursor.copy(point, b), b, left);
            check(events(b, CANDIDATE) == 1, "concurrent transfer counted more than once");
            CountCursor.produced(point.clone(), b, right);
            check(events(b, CANDIDATE) == 2, "independent equal proposal suppressed");
        } finally {
            workers.shutdownNow();
            queue.finish();
        }
    }

    private static void packing() {
        int n = 64;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var load = new TreeMap<Integer, BigInteger>();
        var gain = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) {
            load.put(i, valueOf(3));
            gain.put(i, valueOf(-5));
        }
        var rows = List.of(new Constraint(load, valueOf(8)), new Constraint(gain, valueOf(-10)));
        var off = new HashSet<String>();
        for (var e : CountViewCursor.Engine.values()) {
            if (e != CountViewCursor.Engine.PACKING_CORE && e != CountViewCursor.Engine.POPULATION) off.add(e.id);
        }
        var b = new PlanningBudget(0, 500_000, 1L << 20, () -> false, System::nanoTime).disableAlgorithms(off);
        b.enableAlgorithmMetrics();
        try (var views = CountModelViews.create(rows, lo, hi, b); var search = new CountViewSearch(views, b)) {
            views.compileLight();
            CountFrontierChecks.finish(search, b, 1);
            var point = search.counts();
            check(point != null && Arrays.stream(point).allMatch(x -> ZERO.equals(x) || ONE.equals(x)) &&
                    Arrays.stream(point).reduce(ZERO, BigInteger::add).equals(TWO), "bad lifted point");
            check(search.advance() == TaskState.WAITING, "candidate not awaiting acknowledgement");
            var stats = b.algorithmMetrics().algorithms().get(b.sourceOf(point));
            check(stats != null && stats.events().getOrDefault(CANDIDATE, 0L) == 1 &&
                    events(b, CANDIDATE) == 1, "a lift was charged as a second discovery");
        }
        check(b.reservedBytes() == 0, "packing handoff leaked");
    }

    // Odd cycle plus a universal hub needs four colors. Every vertex and
    // every (edge, color) can be spent at most once. No branching or physical
    // search is needed for these small contradictions.
    private static void wheel(int ring, CountBranchRole role) {
        int n = ring + 1;
        List<GraphRecipe<Integer>> recipes = new ArrayList<>();
        Map<Integer, Long> stock = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) for (int color = 0; color < 3; color++) {
            var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
            inputs.add(new GraphRecipe.Slot<>(i, 1));
            for (int j = 0; j < n; j++) {
                if (j == i || j != ring && i != ring && (j + 1) % ring != i && (i + 1) % ring != j) continue;
                int key = 2 * n + 3 * (Math.max(i, j) * n + Math.min(i, j)) + color;
                inputs.add(new GraphRecipe.Slot<>(key, 1));
            }
            for (var input : inputs) stock.put(input.key(), 1L);
            String id = "r" + i + "c" + color;
            recipes.add(new GraphRecipe<>(id, id, inputs, Map.of(n, 1L)));
        }
        var compiler = new GraphCompiler<>(recipes);
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        b.enableAlgorithmMetrics();
        try (var m = RecipeCountModel.create(compiler, n, n, stock, Map.of(), Set.of(), Set.of(), true, b);
             var e = new CountExecution<>(m, b);
             var branch = new IntegerCountBranch<>(m, e, n, n, stock, Map.of(), Set.of(),
                     false, true, b, System.nanoTime(), List.of())) {
            if (!role.primary()) branch.prepareCompanion(role);
            while (branch.state == IntegerCountBranch.State.OPEN) BranchTurns.drive(branch);
            check(branch.proofContradiction && branch.plan == null, "odd wheel requires four colors");
            check(events(b, PROOF) == 1, "one root proof forwarded twice: " + role);
        }
        check(b.reservedBytes() == 0, "proof handoff leaked");
    }

    public static void main(String[] args) throws Exception {
        identity();
        packing();
        for (int ring : new int[]{3, 5}) {
            wheel(ring, CountBranchRole.PRIMARY);
            wheel(ring, CountBranchRole.LCG);
            wheel(ring, CountBranchRole.LEARNING_RATE);
        }
    }
}
