// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Exhaust all B/ore startup combinations. The oracle executes every primitive
 * using integer inventory and has no access to the plan's order or counts. */
public final class LoopFrontierTest {
    private record State(int a, int b, int feed) {}
    private static boolean canDeliver(int need, int b, int ore) {
        // All ore may be refined at once. The remaining two moves cannot
        // loop forever: one uses feed, the other strictly decreases B.
        var pending = new ArrayDeque<State>();
        var seen = new HashSet<State>();
        pending.add(new State(0, b, 2 * ore));
        while (!pending.isEmpty()) {
            var s = pending.removeFirst();
            if (!seen.add(s)) continue;
            if (s.a >= need) return true;
            if (s.b > 0) pending.add(new State(s.a + 2, s.b - 1, s.feed));
            if (s.a > 0 && s.feed > 0) pending.add(new State(s.a - 1, s.b + 1, s.feed - 1));
        }
        return false;
    }

    private static Set<Map<String, Long>> frontier(int n, int held) {
        var result = new HashSet<Map<String, Long>>();
        int best = Integer.MAX_VALUE;
        for (int b = 0; b <= n - held; b++) for (int ore = 0; ore <= n; ore++) {
            if (!canDeliver(n * 2, b + held, ore)) continue;
            if (ore < best) {
                best = ore;
                var bill = new HashMap<String, Long>();
                if (b > 0) bill.put("B", (long) b);
                if (ore > 0) bill.put("ore", (long) ore);
                result.add(bill);
            }
            break;
        }
        return result;
    }

    private static void run(int n, int held, boolean reverse, boolean force, boolean explore) {
        var expected = frontier(n, held);
        var rows = new ArrayList<>(OrderUnionTest.CATALOG);
        rows.set(2, new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("A", n * 2)), Map.of("G", 1L)));
        if (reverse) Collections.reverse(rows);
        var stock = held == 0 ? Map.<String, Long>of() : Map.of("B", (long) held);
        var b = new PlanningBudget(0, 1_000_000, 8L << 20, () -> false, System::nanoTime);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(rows), "G", 1, stock, false, force, b)
                .catalysts(CatalystPolicy.MINIMAL);
        if (explore) work.exploreRefillAllocations();
        try {
            while (!work.step()) {}
            var answer = work.result();
            var visible = new HashSet<Map<String, Long>>();
            for (var offer : OpeningLifecycle.options(answer)) {
                RefillWordPruningTest.literalVerify(offer, stock, Set.of());
                if (Set.of("B","ore").containsAll(offer.missing().keySet())) visible.add(offer.missing());
            }
            if (!explore && !answer.status().executable()) expected.removeIf(p -> p.size() > 1);
            if (!visible.containsAll(expected) || answer.alternativesLimited())
                throw new AssertionError("Missing exchange " + n + "/" + held + "/" + reverse + "/" + force +
                        "/" + explore + " expected " + expected + " among " + visible);
            if (held > 0 && held < n && !answer.missing().equals(Map.of("ore", (long) n - held)))
                throw new AssertionError("Lost best raw feed " + answer.missing());
        } finally { work.close(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Storage leaked");
    }

    private static GraphRecipe<String> exchange(String from, long cost, String to, long yield) {
        String name = from + "-" + to;
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(from, cost)), Map.of(to, yield));
    }

    // Exchanging X and Y preserves the token total. With one raw in
    // stock neither lot can open. A second raw enables three tokens,
    // so a plan needing all three stocked X to deliver five is not
    // minimal even though its single-unit bill is already optimal.
    private static void roundedOpening(int permutation) {
        var rows = new ArrayList<>(List.of(exchange("ore", 2, "X", 3), exchange("X", 1, "Y", 1),
                exchange("Y", 1, "X", 1), exchange("X", 1, "goal", 1), exchange("ore", 3, "goal", 3)));
        if (permutation == 1) Collections.reverse(rows);
        if (permutation > 1) Collections.shuffle(rows, new Random(permutation));
        var stock = Map.of("X", 3L, "ore", 1L);
        var budget = new PlanningBudget(0, 180_000, 32L << 20, () -> false, System::nanoTime);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(rows), "goal", 5, stock, false, true, budget)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!work.step()) {}
            var answer = work.result();
            var openings = new HashSet<Map<String, Long>>();
            var bills = new HashSet<Map<String, Long>>();
            for (var offer : OpeningLifecycle.options(answer)) {
                RefillWordPruningTest.literalVerify(offer, stock, Set.of());
                openings.add(offer.initial());
                bills.add(offer.missing());
            }
            var optimum = Map.of("ore", 1L);
            if (!optimum.equals(answer.missing()) || !openings.contains(Map.of("X", 2L, "ore", 2L)) ||
                    !bills.containsAll(List.of(optimum, Map.of("X", 2L), Map.of("Y", 2L))))
                throw new AssertionError(permutation + " wrong opening " + openings + " for " + bills);
        } finally { work.close(); }
        if (budget.reservedBytes() != 0) throw new AssertionError("Stock workspace leaked");
    }

    public static void main(String[] args) {
        for (int i = 0; i < 8; i++) roundedOpening(i);
        for (int n : new int[]{2, 5, 8}) for (int held = 0; held <= n; held++)
            for (var reverse : List.of(false, true)) for (var force : List.of(true, false))
                for (var explore : List.of(false, true)) run(n, held, reverse, force, explore);
    }
}
