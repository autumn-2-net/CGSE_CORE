// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Two bounded sources split between complementary weighted demands. */
public final class WidePairAllocationTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
    }

    public static void main(String[] args) {
        for (boolean reversed : new boolean[] {false, true}) allocation(reversed);
        resumeEquation();
        System.out.println("WidePairAllocationTest PASS");
    }

    private static void allocation(boolean reversed) {
        long a = 1_000_003, b = 1_000_033, wa = 91_259, wb = 60_631;
        long left = 123_457 * wa + 81_219 * wb;
        long right = a * wa + b * wb - left;
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (String source : List.of("a", "b")) for (String side : List.of("left", "right")) {
            String id = source + side;
            var outputs = new LinkedHashMap<String, Long>();
            outputs.put("used" + source, 1L);
            outputs.put(side, source.equals("a") ? wa : wb);
            recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(source, 1)), outputs));
        }
        recipes.add(new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("useda", a),
                new GraphRecipe.Slot<>("left", left), new GraphRecipe.Slot<>("right", right),
                new GraphRecipe.Slot<>("usedb", b)), Map.of("goal", 1L)));
        if (reversed) Collections.reverse(recipes);
        var budget = budget();
        var stock = new LinkedHashMap<String, Long>();
        stock.put("a", a);
        stock.put("b", b);
        var plan = new GraphPlanner<>(new GraphCompiler<>(recipes)).plan("goal", 1, stock, false, true, budget);
        if (!plan.status().executable() || !plan.missingExact().isEmpty())
            throw new AssertionError(plan.status() + " " + budget.diagnostics());
        var runs = plan.patternTimes();
        long x = runs.getOrDefault("aleft", 0L), y = runs.getOrDefault("bleft", 0L);
        if (x < 0 || x > a || y < 0 || y > b || x * wa + y * wb != left ||
                runs.getOrDefault("aright", 0L) != a - x || runs.getOrDefault("bright", 0L) != b - y ||
                runs.getOrDefault("finish", 0L) != 1L)
            throw new AssertionError("Invalid original allocation " + runs);
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked allocation");
        if (budget.nodes() > 400_000) throw new AssertionError("Wide allocation work " + budget.nodes());
        System.out.println("reversed=" + reversed + " work=" + budget.nodes() + " runs=" + runs);
    }

    private static void resumeEquation() {
        // Keep the reduced coordinates across a handoff before the first feasible residue.
        var low = new BigInteger[] {BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO};
        var high = new BigInteger[] {BigInteger.valueOf(50_000), BigInteger.valueOf(50_000), BigInteger.valueOf(10_000)};
        var weights = Map.of(0, BigInteger.valueOf(100_003), 1, BigInteger.valueOf(100_019), 2, BigInteger.ONE);
        var opposite = new HashMap<Integer, BigInteger>();
        weights.forEach((i, v) -> opposite.put(i, v.negate()));
        var target = BigInteger.valueOf(100L * 100_003 + 9000);
        var rows = List.of(new ExactLinearProgram.Constraint(weights, target),
                new ExactLinearProgram.Constraint(opposite, target.negate()));
        var budget = budget();
        try (var reduction = new CountReduction(rows, low, high, budget)) {
            while (!reduction.step()) {}
            long owner = budget.reservedBytes();
            try (var full = new CountDiophantine(reduction.rows(), reduction.lower(), reduction.upper(), budget)) {
                if (CountFrontierChecks.visit(budget, 1, full::step) || full.counts() != null)
                    throw new AssertionError("Expected an unfinished interval");
                CountFrontierChecks.finish(budget, 4096, full::step);
                var point = reduction.expand(full.counts());
                if (!Arrays.equals(point, new BigInteger[] {
                        BigInteger.ZERO, BigInteger.valueOf(100), BigInteger.valueOf(7400)}))
                    throw new AssertionError("Lost later candidate " + Arrays.toString(point));
            }
            if (budget.reservedBytes() != owner) throw new AssertionError("Equation changed parent reservation");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked interval");
    }
}
