// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.valueOf;

/** Replay ordinary recipe steps by direct subtraction and addition.
 * Equal firing counts imply equal inventory, regardless of execution order. */
public final class HistoricalExecutionGuardsTest {
    private record State(List<Integer> counts, Map<String, Long> held) {}
    private static long pools, enabled, guards, excluded;

    private static Set<List<Integer>> reachable(List<GraphRecipe<String>> recipes, Map<String, Long> stock,
                                                int[] maximum, int depth) {
        var seen = new HashSet<List<Integer>>();
        var next = new ArrayDeque<State>();
        List<Integer> zero = Collections.nCopies(maximum.length, 0);
        seen.add(zero);
        next.add(new State(zero, stock));
        for (int d = 0; d < depth; d++) {
            for (int left = next.size(); left > 0; left--) {
                var s = next.remove();
                for (int i = 0; i < recipes.size(); i++) {
                    if (s.counts.get(i) >= maximum[i]) continue;
                    var r = recipes.get(i);
                    boolean ready = true;
                    for (var entry : r.inputs().entrySet())
                        if (s.held.getOrDefault(entry.getKey(), 0L) < entry.getValue()) ready = false;
                    if (!ready) continue;
                    var counts = new ArrayList<>(s.counts);
                    counts.set(i, counts.get(i) + 1);
                    if (!seen.add(counts)) continue;
                    var held = new HashMap<>(s.held);
                    r.inputs().forEach((k, v) -> held.merge(k, -v, Math::addExact));
                    r.outputs().forEach((k, v) -> held.merge(k, v, Math::addExact));
                    next.add(new State(counts, held));
                }
            }
        }
        return seen;
    }

    private static void accept(List<CountExecution.Proof<String>> proofs, List<Integer> counts, PlanningBudget b) {
        var point = counts.stream().map(x -> ExactRational.of(valueOf(x))).toArray(ExactRational[]::new);
        for (var proof : proofs) {
            if (proof.guard().violated(point, b)) throw new AssertionError("executable multiset rejected " + counts);
            guards++;
        }
        enabled++;
    }

    private static GraphRecipe<String> rule(String name, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(name, name, inputs.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }

    private static void prefixes(List<GraphRecipe<String>> recipes, Map<String, Long> stock, int depth) {
        var b = new PlanningBudget(0, 10_000_000, 128L << 20, () -> false, System::nanoTime);
        var all = new ArrayList<>(recipes);
        var keys = new HashSet<String>();
        for (var rule : recipes) {
            keys.addAll(rule.inputs().keySet());
            keys.addAll(rule.outputs().keySet());
        }
        for (var key : keys) all.add(rule("dummy_" + key, Map.of(key, 1L), Map.of(key, 1L)));
        var maximum = new int[all.size()];
        Arrays.fill(maximum, 0, recipes.size(), depth);
        var seen = reachable(all, stock, maximum, depth);
        try (var model = RecipeCountModel.forShell(all, Map.of(), stock, Set.of(), b);
             var execution = new CountExecution<>(model, b)) {
            while (!execution.refine(model)) { /* also test cooperatively discovered pools */ }
            var rules = execution.proofs();
            for (var counts : seen) accept(rules, counts, b);
            var rng = new Random(17);
            for (int sample = 0; sample < 100; sample++) {
                var counts = new ArrayList<Integer>();
                for (int i = 0; i < all.size(); i++) counts.add(i < recipes.size() ? rng.nextInt(3) : 0);
                var x = counts.stream().map(BigInteger::valueOf).toArray(BigInteger[]::new);
                var point = Arrays.stream(x).map(ExactRational::of).toArray(ExactRational[]::new);
                for (var rule : rules) {
                    var guard = rule.guard();
                    boolean forbidden = guard.conflict().impliedBy(x, x, b);
                    if (forbidden != guard.violated(point, b) || forbidden && seen.contains(counts))
                        throw new AssertionError("invalid complement " + counts);
                    if (forbidden) excluded++;
                }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("prefix storage");
    }

    private static void prefixModels() {
        var rng = new Random(19292627);
        for (int sample = 0; sample < 500; sample++) {
            var recipes = new ArrayList<GraphRecipe<String>>();
            var stock = new HashMap<String, Long>();
            for (int k = 0; k < 4; k++) stock.put("m" + k, (long) rng.nextInt(5));
            for (int i = 0; i < 2 + rng.nextInt(4); i++) {
                var in = new HashMap<String, Long>();
                var out = new HashMap<String, Long>();
                for (int j = 0; j < 4; j++) {
                    long a = rng.nextInt(3), b = rng.nextInt(3);
                    if (a > 0) in.put("m" + j, a);
                    if (b > 0) out.put("m" + j, b);
                }
                if (out.isEmpty()) out.put("m0", 1L);
                recipes.add(rule("r" + i, in, out));
            }
            prefixes(recipes, stock, 8);
        }
        prefixes(List.of(rule("loss", Map.of("A", 2L), Map.of("A", 1L, "P", 1L)),
                rule("repair", Map.of("B", 1L), Map.of("A", 1L))), Map.of("A", 2L, "B", 3L), 8);
        prefixes(List.of(rule("grow", Map.of("A", 1L), Map.of("A", 2L))), Map.of(), 8);
        prefixes(List.of(rule("long", Map.of("A", Long.MAX_VALUE), Map.of("A", Long.MAX_VALUE - 1, "P", 1L))),
                Map.of("A", Long.MAX_VALUE), 2);
    }

    private static void checkPlaces(RecipeCountModel<String> model, PlanningBudget b) {
        for (var kind : CountPlaceSets.Kind.values()) try (var sets = new CountPlaceSets<>(model, b, kind)) {
            while (!sets.step()) {}
            for (var pool : sets.result()) {
                if (pool.isEmpty() || new HashSet<>(pool).size() != pool.size())
                    throw new AssertionError("invalid pool " + pool);
                for (var recipe : model.recipes) {
                    long take = 0, give = 0;
                    for (var key : pool) {
                        take += recipe.inputs().getOrDefault(key, 0L);
                        give += recipe.outputs().getOrDefault(key, 0L);
                    }
                    boolean valid = switch (kind) {
                        case CONSERVATION -> take >= give;
                        case SIPHON -> give == 0 || take != 0;
                        case TRAP -> take == 0 || give != 0;
                    };
                    if (!valid) throw new AssertionError(kind + " " + pool + " " + recipe.id());
                }
                pools++;
            }
        }
    }

    private static void placeModels() {
        var rng = new Random(299253);
        for (int sample = 0; sample < 2000; sample++) {
            int keys = 3 + rng.nextInt(4), n = 2 + rng.nextInt(5);
            var recipes = new ArrayList<GraphRecipe<String>>();
            for (int r = 0; r < n; r++) {
                var in = new LinkedHashMap<String, Long>();
                var out = new LinkedHashMap<String, Long>();
                out.put("Q", 1L);
                for (int j = 0; j < keys; j++) {
                    long a = rng.nextInt(3), b = rng.nextInt(3);
                    if (a > 0) in.put("K" + j, a);
                    if (b > 0) out.put("K" + j, b);
                }
                recipes.add(rule("r" + r, in, out));
            }
            var stock = new LinkedHashMap<String, Long>();
            for (int k = 0; k < keys; k++) stock.put("K" + k, (long) rng.nextInt(5));
            var b = new PlanningBudget(0, 20_000_000, 256L << 20, () -> false, System::nanoTime);
            try (var model = RecipeCountModel.create(new GraphCompiler<>(recipes), "Q", 1, stock,
                    Map.of(), Set.of(), Set.of(), false, b);
                 var execution = new CountExecution<>(model, b)) {
                checkPlaces(model, b);
                while (!execution.refine(model)) {}
                var rules = execution.proofs();
                for (int trial = 0; trial < 8; trial++) {
                    var total = new int[n];
                    for (int i = 0; i < n; i++) total[i] = rng.nextInt(3);
                    var point = Arrays.stream(total).boxed().toList();
                    if (reachable(model.recipes, stock, total, Arrays.stream(total).sum()).contains(point))
                        accept(rules, point, b);
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("pool storage");
        }
    }

    public static void main(String[] args) {
        prefixModels();
        long before = guards;
        placeModels();
        if (pools == 0 || guards == before || excluded == 0) throw new AssertionError("missing guard coverage");
        System.out.println("networks=2503 pools=" + pools + " enabled=" + enabled +
                " guard checks=" + guards + " excluded points=" + excluded);
    }
}
