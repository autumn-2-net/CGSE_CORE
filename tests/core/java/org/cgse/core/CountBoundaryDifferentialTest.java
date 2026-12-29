// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * A, B, C and T jointly conserve one or two tokens. The finite-state
 * reference below uses no recipe deltas, compiler indices or plan replay.
 * Both alternative pairs have a shared binding but distinct recipe ids.
 */
public final class CountBoundaryDifferentialTest {
    private record Mark(int a, int b, int c, int t) {}
    private record Order(int ore, boolean key, boolean external, int reserve, boolean excludeKey) {}
    private static final String[] IDS = {"hot", "cold", "back", "seed", "cast", "direct"};
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE;
    private static int hits, local, closed, replayed;
    private static GraphRecipe.Slot<String> slot(String k) { return new GraphRecipe.Slot<>(k, 1); }
    private static List<GraphRecipe<String>> catalog() {
        var token = new GraphRecipe.Slot<>("K", 1, 1, true, true);
        return List.of(
                new GraphRecipe<>("hot", "convert", List.of(slot("A"), slot("C")), Map.of("B", 1L, "C", 1L, "waste", 1L)),
                new GraphRecipe<>("cold", "convert", List.of(slot("A"), token), Map.of("B", 1L, "K", 1L)),
                new GraphRecipe<>("back", "back", List.of(slot("B")), Map.of("A", 1L)),
                new GraphRecipe<>("seed", "seed", List.of(slot("B")), Map.of("C", 1L)),
                new GraphRecipe<>("cast", "finish", List.of(slot("B"), slot("C")), Map.of("C", 1L, "T", 1L)),
                new GraphRecipe<>("direct", "finish", List.of(slot("B"), slot("Y")), Map.of("T", 1L)));
    }
    private static Mark fire(Order o, Mark m, int i) {
        return switch (i) {
            case 0 -> m.a > 0 && m.c > 0 ? new Mark(m.a - 1, m.b + 1, m.c, m.t) : null;
            case 1 -> m.a > 0 && o.key && !o.excludeKey ? new Mark(m.a - 1, m.b + 1, m.c, m.t) : null;
            case 2 -> m.b > 0 ? new Mark(m.a + 1, m.b - 1, m.c, m.t) : null;
            case 3 -> m.b > 0 ? new Mark(m.a, m.b - 1, m.c + 1, m.t) : null;
            case 4 -> m.b > 0 && m.c > 0 ? new Mark(m.a, m.b - 1, m.c, m.t + 1) : null;
            case 5 -> m.b > 0 && o.external ? new Mark(m.a, m.b - 1, m.c, m.t + 1) : null;
            default -> throw new AssertionError(i);
        };
    }
    private record Result(int exits, String path) {}
    private static Result enumerate(Order o, int mask) {
        var reached = new LinkedHashMap<Mark, String>();
        var queue = new ArrayDeque<Mark>();
        queue.add(new Mark(o.ore, 0, 0, 0));
        reached.put(queue.getFirst(), "");
        while (!queue.isEmpty()) {
            var m = queue.removeFirst();
            String path = reached.get(m);
            if (m.t > 0 && m.a >= o.reserve) return new Result(-1, path);
            for (int i = 0; i < 6; i++) if ((mask & (1 << i)) != 0) {
                var next = fire(o, m, i);
                if (next != null && reached.putIfAbsent(next, path + i) == null) queue.add(next);
            }
        }
        int exits = 0;
        for (var m : reached.keySet()) for (int i = 0; i < 6; i++) {
            var next = fire(o, m, i);
            if (next != null && !reached.containsKey(next)) exits |= 1 << i;
        }
        return new Result(exits, null);
    }
    public static void main(String[] args) {
        var cases = List.of(new Order(2, true, false, 0, false), new Order(1, true, false, 0, false),
                new Order(2, false, true, 0, false), new Order(2, true, false, 1, false),
                new Order(2, true, true, 1, false), new Order(2, true, true, 0, true),
                new Order(2, true, false, 0, false));
        hits = local = closed = replayed = 0;
        var list = new ArrayList<>(catalog());
        for (int pass = 0; pass < 2; pass++) {
            var compiler = new GraphCompiler<>(list);
            for (var o : cases) run(compiler, o);
            Collections.reverse(list);
        }
        if (hits == 0 || closed == 0 || local == 0 || replayed == 0) throw new AssertionError("missing path");
    }
    private static void run(GraphCompiler<String> compiler, Order order) {
        var b = new PlanningBudget(0, 4_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        b.enableMetrics();
        var stock = order.key ? Map.of("A", (long) order.ore, "K", 1L) : Map.of("A", (long) order.ore);
        Map<String, Long> seeds = order.reserve == 0 ? Map.of() : Map.of("A", (long) order.reserve);
        Set<String> ext = order.external ? Set.of("Y") : Set.of();
        Set<String> excluded = order.excludeKey ? Set.of("cold") : Set.of();
        try (var m = RecipeCountModel.create(compiler, "T", 1, stock, seeds, ext, excluded, true, b);
             var guards = new CountExecution<>(m, b)) {
            int n = m.recipes.size();
            var ids = new int[n];
            var names = Arrays.asList(IDS);
            for (int j = 0; j < n; j++) ids[j] = names.indexOf(m.recipes.get(j).id());
            if (n != (order.excludeKey ? 5 : 6) || Arrays.stream(ids).distinct().count() != n)
                throw new AssertionError("binding alias lost " + order);
            var paths = new HashSet<String>();
            for (int mask = 0; mask < 64; mask++) {
                if (order.excludeKey && (mask & 2) != 0) continue;
                var reference = enumerate(order, mask);
                String detail = order + " mask=" + mask + " expected=" + reference + " order=" + Arrays.toString(ids);
                var counts = new BigInteger[n];
                for (int j = 0; j < n; j++) counts[j] = (mask & (1 << ids[j])) == 0 ? Z : O;
                try (var search = new CountSupportSearch<>(m, counts, b)) {
                    while (!search.step()) {}
                    if (reference.path != null) {
                        hits++;
                        if (search.result() != CountSupportSearch.Result.WITNESS)
                            throw new AssertionError("lost witness " + detail + " actual=" + search.result());
                        if (!paths.add(reference.path)) continue;
                        // Feed an independently produced physical count vector to
                        // the startup and material-pool guard generators.
                        for (int j = 0; j < n; j++) {
                            int digit = ids[j] + '0';
                            counts[j] = BigInteger.valueOf(reference.path.chars().filter(c -> c == digit).count());
                        }
                        var rational = Arrays.stream(counts).map(ExactRational::of).toArray(ExactRational[]::new);
                        try (var startup = new CountStartup<>(m, counts, b)) {
                            while (!startup.step()) {}
                            if (guards.violated(rational) != null || startup.cut() != null)
                                throw new AssertionError("guard pruned physical sequence " + detail);
                        }
                        replayed++;
                    } else {
                        if (search.result() != CountSupportSearch.Result.CLOSED || !search.cut().upper().equals(O.negate()))
                            throw new AssertionError("expected checked boundary " + detail + " actual=" + search.result());
                        int exits = 0;
                        for (var e : search.cut().terms().entrySet()) {
                            if (!O.negate().equals(e.getValue())) throw new AssertionError("bad cut coefficient " + detail);
                            exits |= 1 << ids[e.getKey()];
                        }
                        if (exits != reference.exits)
                            throw new AssertionError("wrong exit mask " + detail + " actual=" + exits);
                        if (exits == 0) closed++;
                        else local++;
                    }
                }
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
