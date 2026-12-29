// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Compare first-gain prices with all firing words on bounded fuel. */
public final class SeedLaunchTest {
    private static final String[] NAMES = {"T", "A", "B"};

    private static GraphRecipe<String> action(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.forEach((key, count) -> slots.add(new GraphRecipe.Slot<>(key, count)));
        return new GraphRecipe<>(id, id, slots, outputs);
    }

    private static long floor(List<GraphRecipe<String>> actions, Map<String, Long> opening, Set<String> external) {
        var cash = new HashMap<String, BigInteger>();
        opening.forEach((k, v) -> cash.put(k, BigInteger.valueOf(v)));
        var b = new PlanningBudget(0, 2_000_000, () -> false);
        var amount = SeedLaunch.floor(actions, new String("T"), cash, external, b);
        if (b.reservedBytes() != 0) throw new AssertionError("Memory leak");
        return amount.longValueExact();
    }

    private static void sharedPrelude() {
        // Each A_i is delivered to the launch, and a separate unit is
        // consumed in each firing making A_(i-1). Demands therefore grow
        // by one per level, even when the slots are listed in reverse.
        int n = 16;
        long required = n * (n + 1L) / 2L;
        for (boolean reversed : new boolean[]{false, true}) {
            var rows = new ArrayList<GraphRecipe<String>>();
            rows.add(action("open", Map.of("T", 1L), Map.of("U", 1L, "slag", 1L)));
            var order = new LinkedHashMap<String, Long>();
            for (int i = 0; i < n; i++) {
                order.put("A" + (reversed ? n - 1 - i : i), 1L);
                var inputs = new LinkedHashMap<String, Long>();
                inputs.put("U", 1L);
                if (i + 1 < n) inputs.put("A" + (i + 1), 1L);
                rows.add(action("part" + i, inputs, Map.of("A" + i, 1L)));
            }
            rows.add(action("release", order, Map.of("T", required + 1)));
            var bound = floor(rows, Map.of(), Set.of());
            if (bound != required) throw new AssertionError("Lost shared debit " + bound + "/" + required);
        }
    }

    private static void alternativeRoutes() {
        // Both routes to X_0 cost one or more T. The downstream chain is
        // arbitrarily deep and its order should not alter the certificate.
        var rows = new ArrayList<GraphRecipe<String>>();
        rows.add(action("open", Map.of("T", 1L), Map.of("X0", 1L)));
        rows.add(action("other", Map.of("T", 2L), Map.of("X0", 1L)));
        for (int i = 1; i <= 16; i++)
            rows.add(action("step" + i, Map.of("X" + (i - 1), 1L), Map.of("X" + i, 1L)));
        rows.add(action("release", Map.of("X16", 1L), Map.of("T", 2L)));
        for (int order = 0; order < 2; order++) {
            if (floor(rows, Map.of(), Set.of()) != 1 || floor(rows, Map.of("X3", 1L), Set.of()) != 0)
                throw new AssertionError("Missed a supply route in order " + order);
            Collections.reverse(rows);
        }
    }

    private static void bounds() {
        var take = action("take", Map.of("T", 6L), Map.of("T", 2L, "A", 2L, "B", 3L));
        var fire = action("fire", Map.of("A", 3L, "B", 8L), Map.of("T", 15L));
        // Three joint firings. Each debits four but must have six in hand.
        if (floor(List.of(take, fire), Map.of(), Set.of()) != 14
                || floor(List.of(take, fire), Map.of("B", 2L), Set.of()) != 10
                || floor(List.of(take, fire), Map.of(), Set.of("A", "B")) != 0)
            throw new AssertionError("Counted joint batches twice or forgot the refund");
        var assemble = action("press", Map.of("R", 11L), Map.of("T", 3L));
        var x = action("x", Map.of("T", 1L), Map.of("X", 1L));
        var r = action("r", Map.of("X", 1L), Map.of("R", 10L));
        var u = action("u", Map.of("X", 1L), Map.of("U", 10L));
        var v = action("v", Map.of("U", 1L), Map.of("R", 1L));
        var direct = action("bypass", Map.of("U", 1L), Map.of("R", 2L));
        var actions = List.of(assemble, r, v, u, x);
        if (floor(actions, Map.of("X", 1L), Set.of()) != 1 || floor(actions, Map.of("X", 1L), Set.of("U")) != 0
                || floor(List.of(assemble, r, v, u, x, direct), Map.of("X", 1L), Set.of()) != 0)
            throw new AssertionError("Supply alternative omitted from the price certificate");
        var tiny = new PlanningBudget(0, 10000L, 1024L, () -> false, System::nanoTime);
        if (SeedLaunch.floor(actions, "T", Map.of(), Set.of(), tiny).signum() != 0 || tiny.reservedBytes() != 0)
            throw new AssertionError("Unfunded price");
        int interrupted = 0;
        for (int i = 1; i < 80; i++) {
            var quota = new PlanningBudget(0, i, () -> false);
            try {
                var proof = SeedLaunch.floor(actions, "T", Map.of("X", BigInteger.ONE), Set.of(), quota);
                if (!proof.equals(BigInteger.ONE)) throw new AssertionError("Changed result");
            } catch (PlanningBudget.Exhausted expected) {
                interrupted++;
            }
            if (quota.reservedBytes() != 0) throw new AssertionError("Unreleased launch scratch");
        }
        if (interrupted == 0 || interrupted == 79) throw new AssertionError("Missed boundary");
        var huge = action("huge", Map.of("T", Long.MAX_VALUE), Map.of("X", 1L));
        var buy = action("release", Map.of("X", Long.MAX_VALUE), Map.of("T", 1L));
        var b = new PlanningBudget(0, 10000L, () -> false);
        if (!SeedLaunch.floor(List.of(huge, buy), "T", Map.of(), Set.of(), b)
                .equals(BigInteger.valueOf(Long.MAX_VALUE).pow(2)))
            throw new AssertionError("Truncated startup debt");
        var middle = action("middle", Map.of("X", Long.MAX_VALUE), Map.of("Y", 1L));
        var end = action("end", Map.of("Y", Long.MAX_VALUE), Map.of("T", 1L));
        if (!SeedLaunch.floor(List.of(huge, middle, end), "T", Map.of(), Set.of(), b)
                .equals(BigInteger.valueOf(Long.MAX_VALUE).pow(3)) || b.reservedBytes() != 0)
            throw new AssertionError("Truncated replenishment multiplicity");
        var rows = List.of(huge, middle, end);
        var tight = new PlanningBudget(0, 10000L, b.peakBytes() - 1, () -> false, System::nanoTime);
        if (SeedLaunch.floor(rows, "T", Map.of(), Set.of(), tight).signum() != 0 || tight.reservedBytes() != 0)
            throw new AssertionError("Partial wide debt escaped");
        var twice = action("twice", Map.of("T", Long.MAX_VALUE), Map.of("Z", 1L));
        var prefix = action("prefix", Map.of("Z", Long.MAX_VALUE), Map.of("X", 1L));
        var wide = List.of(twice, prefix, middle, end);
        var fees = new PlanningBudget(0, 10000L, () -> false);
        if (!SeedLaunch.floor(wide, "T", Map.of(), Set.of(), fees)
                .equals(BigInteger.valueOf(Long.MAX_VALUE).pow(4)) || fees.reservedBytes() != 0)
            throw new AssertionError("Wide debt was changed");
        var observed = new PlanningBudget[1];
        long[] initial = {0};
        var stop = observed[0] = new PlanningBudget(0, 10000L, () -> {
            if (observed[0] == null) return false;
            long rented = observed[0].reservedBytes();
            if (initial[0] == 0) initial[0] = rented;
            return rented > initial[0];
        });
        try {
            SeedLaunch.floor(wide, "T", Map.of(), Set.of(), stop);
            throw new AssertionError("Did not cancel a wide sweep");
        } catch (java.util.concurrent.CancellationException expected) {
            if (stop.reservedBytes() != 0) throw new AssertionError("Cancellation retained wide scratch");
        }
    }

    private record Move(int[] pay, int[] refund) {
        GraphRecipe<String> recipe(int id) {
            Map<String, Long> in = new TreeMap<>(), out = new TreeMap<>();
            in.put("fuel", 1L);
            for (int i = 0; i < 3; i++) {
                if (pay[i] > 0) in.put(NAMES[i], (long) pay[i]);
                if (refund[i] > 0) out.put(NAMES[i], (long) refund[i]);
            }
            if (out.isEmpty()) out.put("waste", 1L);
            return action("m" + id, in, out);
        }
    }

    private static int credit(Move[] moves, int fuel, int a, int b, int lost, int peak, int best) {
        if (fuel == 0) return best;
        for (var m : moves) {
            if (m.pay[1] > a || m.pay[2] > b) continue;
            int needed = Math.max(peak, lost + m.pay[0]);
            if (needed >= best) continue;
            if (m.refund[0] > m.pay[0])
                best = needed;
            else
                best = credit(moves, fuel - 1, a - m.pay[1] + m.refund[1], b - m.pay[2] + m.refund[2],
                        lost + m.pay[0] - m.refund[0], needed, best);
        }
        return best;
    }

    private static void random(int count, long seed) {
        var r = new Random(seed);
        int compared = 0, positive = 0;
        for (int trial = 0; trial < count; trial++) {
            Move[] moves = new Move[3 + r.nextInt(4)];
            var rows = new ArrayList<GraphRecipe<String>>();
            for (int i = 0; i < moves.length; i++) {
                int t = r.nextInt(6);
                int out = i == 0 || (i == 1 && trial % 5 == 0) ? t + 1 : r.nextInt(t + 1);
                moves[i] = new Move(
                        new int[] {t, r.nextInt(4), r.nextInt(4)}, new int[] {out, r.nextInt(6), r.nextInt(6)});
                rows.add(moves[i].recipe(i));
            }
            int a = r.nextInt(5), b = r.nextInt(5), fuel = 2 + r.nextInt(5);
            int exact = credit(moves, fuel, a, b, 0, 0, Integer.MAX_VALUE);
            if (exact == Integer.MAX_VALUE) continue;
            Collections.shuffle(rows, r);
            var stock = Map.of("A", (long) a, "B", (long) b, "fuel", (long) fuel);
            long value = floor(rows, stock, Set.of());
            if (value > exact || value < 0)
                throw new AssertionError("trial=" + trial + " price=" + value + " exact=" + exact);
            compared++;
            if (value > 0) positive++;
        }
        if (compared == 0 || positive == 0) throw new AssertionError("No nonzero comparisons");
        System.out.println("seed=" + seed + " examples=" + count + " compared=" + compared + " positive=" + positive);
    }

    public static void main(String[] args) {
        bounds();
        sharedPrelude();
        alternativeRoutes();
        random(args.length > 0 ? Integer.parseInt(args[0]) : 1200, args.length > 1 ? Long.parseLong(args[1]) : 7364291);
    }
}
