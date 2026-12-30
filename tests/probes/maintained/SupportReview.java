// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from SupportReview-5e73a405ae68. The original is archived in probes/java.
package org.cgse.core;
import java.math.BigInteger;
import java.util.*;

public final class SupportReview {
    private static BigInteger z(long n) { return BigInteger.valueOf(n); }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void check(boolean v, String message) {
        if (!v) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        var rng = new Random(2726926);
        int closed = 0, witness = 0, unknown = 0;
        for (int test = 0; test < 600; test++) {
            // Keep the historical random draws in each loop condition.
            int[] initial = new int[4];
            for (int i = 0; i < 3 + rng.nextInt(4); i++) initial[rng.nextInt(3)]++;
            var stock = new HashMap<String, Long>();
            for (int i = 0; i < 4; i++) stock.put("" + i, (long) initial[i]);
            int wanted = 1 + rng.nextInt(Arrays.stream(initial).sum());
            var rs = new ArrayList<GraphRecipe<String>>();
            for (int i = 0; i < 4 + rng.nextInt(5); i++) {
                var in = new HashMap<String, Long>();
                var out = new HashMap<String, Long>();
                for (int j = 0; j < 1 + rng.nextInt(3); j++) {
                    in.merge("" + rng.nextInt(4), 1L, Long::sum);
                    out.merge("" + rng.nextInt(4), 1L, Long::sum);
                }
                rs.add(recipe("r" + i, in, out));
            }
            for (int i = 0; i < 4; i++) rs.add(recipe("d" + i, Map.of("" + i, 1L), Map.of("" + i, 1L)));
            BigInteger[] counts = new BigInteger[rs.size()];
            Arrays.fill(counts, z(0));
            for (int i = 0; i < rs.size() - 4; i++) if (rng.nextBoolean()) counts[i] = z(1);
            var budget = new PlanningBudget(0, 2_000_000, 128L << 20, () -> false, System::nanoTime);
            try (var model = RecipeCountModel.forShell(rs, Map.of("3", z(wanted)), stock, Set.of(), budget);
                 var search = new CountSupportSearch<>(model, counts, budget)) {
                while (!search.step()) {}
                switch (search.result()) {
                    case CLOSED -> {
                        closed++;
                        var cut = search.cut();
                        check(cut != null, "Missing proof cut");
                        var subset = new ArrayList<GraphRecipe<String>>();
                        for (int i = 0; i < rs.size(); i++) {
                            if (!cut.terms().containsKey(i)) subset.add(rs.get(i));
                            else check(cut.terms().get(i).equals(z(-1)), "Bad boundary row");
                        }
                        check(!CountOracle.reachable(subset, initial, wanted),
                                "Boundary cut excluded a reachable goal test=" + test);
                    }
                    case WITNESS -> {
                        witness++;
                        var map = new HashMap<String, GraphRecipe<String>>();
                        rs.forEach(r -> map.put(r.id(), r));
                        var held = new HashMap<String, BigInteger>();
                        stock.forEach((k, n) -> held.put(k, z(n)));
                        ScheduleReview.replay(search.witness(), map, held);
                        check(held.getOrDefault("3", z(0)).compareTo(z(wanted)) >= 0, "Wrong witness goal");
                    }
                    case UNKNOWN -> unknown++;
                }
            }
            check(budget.reservedBytes() == 0, "Support leaked reservation");
        }
        check(witness > 0 && closed > 0, "Unexercised support evidence");
        var b = new PlanningBudget(0, 1_000_000, 128L << 20, () -> false, System::nanoTime);
        var grow = recipe("grow", Map.of("A", 1L), Map.of("A", 2L));
        var goal = z(Long.MAX_VALUE);
        try (var model = RecipeCountModel.forShell(List.of(grow), Map.of("A", goal), Map.of("A", 1L), Set.of(), b);
             var search = new CountSupportSearch<>(model, new BigInteger[]{goal}, b)) {
            while (!search.step()) {}
            check(search.result() == CountSupportSearch.Result.WITNESS && search.cut() == null,
                    "Acceleration lost a reachable goal");
            var proof = GraphFixtureRegression.summary(search.witness(), Map.of("grow", grow), new IdentityHashMap<>());
            check(proof.need().equals(Map.of("A", BigInteger.ONE))
                    && proof.delta().get("A").equals(goal.subtract(BigInteger.ONE)), "Wrong repeated growth");
        }
        check(b.reservedBytes() == 0, "Growth leak");
        System.out.println("600 independent support checks, witnesses=" + witness
                + " closed=" + closed + " unknown=" + unknown);
    }
}
