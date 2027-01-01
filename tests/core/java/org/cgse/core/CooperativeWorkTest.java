// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.BooleanSupplier;

import static java.math.BigInteger.*;

/** The same model must resume on the same logical operation, even when
 * elapsed service expires before the deterministic work quantum. */
public final class CooperativeWorkTest {
    private static final int WIDTH = 2048;

    public static void main(String[] args) {
        var reference = run(100_000);
        for (int quantum : new int[]{1, 63, 128, 4096}) {
            var measured = run(quantum);
            if (!measured.equals(reference))
                throw new AssertionError("Changing grant to " + quantum + " changed " + reference + " to " + measured);
        }
        var b = new PlanningBudget(0, 100_000, () -> false);
        try (var visit = new WorkerVisit(4096, 1).begin(b)) {
            if (b.yieldRequested()) throw new AssertionError("A fresh visit cannot make progress");
            b.charge(1);
            if (!b.yieldRequested()) throw new AssertionError("Wall time ignored by inner cursor");
        }
        try (var visit = new WorkerVisit(4096, 1_000_000_000L).begin(b)) {
            if (b.yieldRequested()) throw new AssertionError("Stale deadline");
        }
    }

    private static List<Long> run(int quantum) {
        var demands = new ArrayList<ExactLinearProgram.Constraint>();
        var initial = new LinkedHashMap<Integer, BigInteger>();
        var recipes = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 0; i < WIDTH; i++) {
            initial.put(i, ONE);
            demands.add(new ExactLinearProgram.Constraint(Map.of(i, ONE.negate()), ONE.negate()));
            recipes.add(new GraphRecipe<>("p" + i, "machine", List.of(new GraphRecipe.Slot<>(i, 1)), Map.of(i + 1, 1L)));
        }
        var b = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var search = new CountDemandProjection(WIDTH, demands, b, true)) {
            drive(b, quantum, search::step);
            var counts = search.result();
            if (counts == null || counts.length != WIDTH || !Arrays.stream(counts).allMatch(ONE::equals))
                throw new AssertionError("Wrong projected counts");
        }
        long solve = b.serviceTicks();
        try (var build = new RecipeCountModel.Shell<>(recipes, Map.of(WIDTH, ONE), Map.of(0, 1L), Set.of(), b)) {
            drive(b, quantum, build::step);
            try (var model = build.take()) {
                if (model == null || model.recipes.size() != WIDTH || model.constraints.size() < WIDTH)
                    throw new AssertionError("Truncated compilation");
            }
        }
        long shell = b.serviceTicks();
        var word = new PlanStep.Batch("work", 1);
        var summary = new SequenceSummary<>(initial, Map.of(), initial);
        var choice = new RegionSelection.Choice<>(word, summary, ONE, Map.of());
        var a = new PlanPreference.Regional<>(choice, initial.keySet());
        var c = new PlanPreference.Regional<>(choice, initial.keySet());
        drive(b, quantum, () -> a.price(Map.of(), Map.of(), Set.of(), Map.of(), b));
        drive(b, quantum, () -> c.price(Map.of(), Map.of(0, 1L), Set.of(), Map.of(), b));
        drive(b, quantum, () -> c.compareTo(a, b));
        if (!c.preferred || b.reservedBytes() != 0) throw new AssertionError("Candidate lost or arena leaked");
        long preference = b.serviceTicks();
        projection(b, quantum);
        long sparse = b.serviceTicks();
        wideProjection(b, quantum);
        return List.of(solve, shell, preference, sparse, b.serviceTicks());
    }

    private static void projection(PlanningBudget b, int quantum) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var low = new BigInteger[WIDTH];
        var high = new BigInteger[WIDTH];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, TEN);
        for (int i = 2; i < WIDTH; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), ONE));
        int anchor = rows.size();
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, ONE), TEN));
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, TWO.negate(), 1, ONE.negate()), TEN.negate()));
        try (var search = new CountIntegerLpLearning()) {
            for (int attempt = 0; attempt < 2; attempt++) {
                drive(b, quantum, () -> {
                    try (var r = search.pending() ? search.resume() : search.solve(rows, low, high, anchor, b)) {
                        if (r == null && search.pending()) return false;
                        if (r == null || r.point == null || !Double.isNaN(r.point[WIDTH - 1]) ||
                                Math.abs(2 * r.point[0] + r.point[1] - 10) > 1e-8)
                            throw new AssertionError("Lost or polluted the lifted projection");
                        return true;
                    }
                });
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Projection leaked");
    }

    private static void wideProjection(PlanningBudget b, int quantum) {
        int n = 64;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, TEN);
        var terms = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) terms.put(i, TWO.negate());
        var rows = List.of(new ExactLinearProgram.Constraint(terms, TEN.negate()));
        try (var search = new CountIntegerLpLearning()) {
            drive(b, quantum, () -> {
                try (var r = search.pending() ? search.resume() : search.solve(rows, low, high, 0, b)) {
                    if (r == null && search.pending()) return false;
                    if (r == null || r.point == null || r.point.length != n ||
                            !Arrays.stream(r.point).allMatch(v -> v >= 0 && v <= 10) || Arrays.stream(r.point).sum() < 5 - 1e-8)
                        throw new AssertionError("Incomplete or infeasible wide point");
                    return true;
                }
            });
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Wide projection leaked");
    }

    private static void drive(PlanningBudget b, int quantum, BooleanSupplier step) {
        boolean done = false;
        while (!done) {
            long start = b.serviceTicks();
            try (var v = new WorkerVisit(quantum, 5_000_000_000L).begin(b)) {
                while (!done && !v.finished()) {
                    v.admitted();
                    done = step.getAsBoolean();
                }
            }
            // One sparse equation can still finish its atomic arithmetic.
            if (b.serviceSince(start) > quantum + 16)
                throw new AssertionError("Unbounded visit at " + quantum + " used " + b.serviceSince(start));
        }
    }
}
