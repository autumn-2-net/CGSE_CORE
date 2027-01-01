// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Independent production and restart oracles for closed gain paths. */
public final class ClosedGainTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 100_000, 8192, 16L << 20, () -> false, System::nanoTime);
    }

    private static GraphRecipe<String> make(String name, String out, long count, Object... inputs) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < inputs.length; i += 2)
            slots.add(new GraphRecipe.Slot<>((String) inputs[i], ((Number) inputs[i + 1]).longValue()));
        return new GraphRecipe<>(name, name, slots, Map.of(out, count));
    }

    private record State(int a, int b, int spent) {}
    private record Loop(int lot, int gainOutput, int debit, int returned) {
        List<GraphRecipe<String>> recipes(boolean other) {
            var r = new ArrayList<>(List.of(
                    make("growth", "B", gainOutput, "R", 1, "A", lot),
                    make("transfer", "A", returned, "B", debit),
                    make("goal", "T", 1, "B", 1)));
            if (other) r.add(make("fresh", "A", lot, "R", 1));
            return r;
        }

        // Only growth or a fresh batch spends R. Demand is all withdrawn
        // at the end. A retained A lot may be reconstituted by transfers.
        int witness(int a, int b, int amount, boolean keep, boolean other) {
            var seen = new HashSet<State>();
            var queue = new ArrayDeque<State>();
            queue.add(new State(a, b, 0));
            int best = Integer.MAX_VALUE;
            while (!queue.isEmpty()) {
                var x = queue.removeFirst();
                if (x.spent >= best || x.spent > 8 || !seen.add(x)) continue;
                if (x.b >= amount && (!keep || other || x.a + ((x.b - amount) / debit) * returned >= lot))
                    best = x.spent;
                if (x.a >= lot)
                    queue.add(new State(x.a - lot, x.b + gainOutput, x.spent + 1));
                if (x.b >= debit)
                    queue.add(new State(x.a + returned, x.b - debit, x.spent));
                if (other) queue.add(new State(x.a + lot, x.b, x.spent + 1));
            }
            return best;
        }

        boolean price(List<GraphRecipe<String>> recipes, Map<String, Long> stock,
                      int amount, boolean keep, int bill) {
            var request = new GraphPlan<>("T", amount, keep, new PlanStep.Sequence(List.of()),
                    Map.of(), stock, Map.of(), Map.of("R", bill), PlanningStatus.refill(false), 0, 0);
            var b = budget();
            try (var proof = new TerminalPriceProof<>(new GraphCompiler<>(recipes), request,
                    stock, Map.of(), Set.of(), b)) {
                while (!proof.step()) {}
                return proof.minimum();
            } finally {
                if (b.reservedBytes() != 0) throw new AssertionError("unreleased price");
            }
        }

        boolean lost(int take, boolean other) {
            var catalog = recipes(other);
            var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("growth", 1),
                    new PlanStep.Batch("goal", take)));
            var byId = new LinkedHashMap<String, GraphRecipe<String>>();
            catalog.forEach(r -> byId.put(r.id(), r));
            var b = budget();
            try (var guard = new SeedStartupGuard<>(catalog, SequenceSummary.of(word, byId),
                    Map.of("A", (long) lot, "R", 1L), Map.of(), Set.of(), "T", take, b)) {
                while (!guard.step()) {}
                return !guard.lost().isEmpty();
            } finally {
                if (b.reservedBytes() != 0) throw new AssertionError("unreleased guard");
            }
        }
    }

    private static void enumeration() {
        var random = new Random(795439);
        int tested = 0, certified = 0, safe = 0, shortOfLot = 0;
        for (int i = 0; i < 2500; i++) {
            var loop = new Loop(1 + random.nextInt(7), 2 + random.nextInt(10),
                    1 + random.nextInt(6), 1 + random.nextInt(7));
            if (loop.gainOutput * loop.returned <= loop.lot * loop.debit) continue;
            boolean other = random.nextInt(5) == 0;
            int amount = 1 + random.nextInt(21), x = random.nextInt(loop.lot + 2), y = random.nextInt(14);
            var stock = new LinkedHashMap<String, Long>();
            if (x > 0) stock.put("A", (long) x);
            if (y > 0) stock.put("B", (long) y);
            var r = loop.recipes(other);
            Collections.shuffle(r, random);
            for (boolean keep : new boolean[]{false, true}) {
                int cost = loop.witness(x, y, amount, keep, other);
                if (cost == Integer.MAX_VALUE) continue;
                if (loop.price(r, stock, amount, keep, cost + 1))
                    throw new AssertionError("overpriced " + loop + " " + stock + " " + amount + " " + cost);
                tested++;
                if (cost != 0 && loop.price(r, stock, amount, keep, cost)) certified++;
            }
            int sale = 1 + random.nextInt(loop.gainOutput);
            int b = loop.gainOutput - sale;
            var lost = loop.lost(sale, other);
            if (other || b / loop.debit * loop.returned >= loop.lot) {
                if (lost) throw new AssertionError("recoverable stock rejected " + loop + " b=" + b);
                safe++;
            } else if (b * loop.returned < loop.lot * loop.debit) {
                if (!lost) throw new AssertionError("finite stock treated as infinite " + loop + " b=" + b);
                shortOfLot++;
            }
        }
        if (certified == 0 || safe == 0 || shortOfLot == 0) throw new AssertionError("no examples");
        System.out.println("Bounded witnesses=" + tested + ", certified=" + certified +
                ", recoverable=" + safe + ", insufficient=" + shortOfLot);
    }


    // Split one complete startup across arbitrary stages. Each lot is
    // convertible to exactly one final lot. Growth spends "lots" of these
    // and makes their cost plus g. Therefore r firings are necessary. A
    // witness for each repetition is to transfer the stock to the final
    // stage, grow once, and restore that same distribution.
    private static void split(int stages, int order, boolean keep, boolean direct, int missing) {
        var rng = new Random(order);
        int lots = 3 + rng.nextInt(19), g = 1 + rng.nextInt(5);
        long r = 2_000_000_001L + rng.nextInt(500_000_000);
        long[] lot = new long[stages];
        lot[0] = 1_000_003 + rng.nextInt(1_000_000);
        for (int i = 1; i < stages; i++) lot[i] = 1 + rng.nextInt(29);
        var stock = new LinkedHashMap<String, Long>();
        for (int i = 0; i < lots; i++) {
            int stage = i == 0 ? 0 : i == 1 ? stages - 1 : rng.nextInt(stages);
            stock.merge("k" + stage, lot[stage], Long::sum);
        }
        var recipes = new ArrayList<GraphRecipe<String>>();
        long cost = lots * lot[0];
        recipes.add(make("grow", "k0", cost + g, "ore", 3, "fuel", 1,
                "k" + (stages - 1), lots * lot[stages - 1]));
        for (int i = 1; i < stages; i++)
            recipes.add(make("transfer" + i, "k" + i, lot[i], "k" + (i - 1), lot[i - 1]));
        String target = direct ? "k0" : "goal";
        if (!direct) recipes.add(make("finish", target, 1, "k0", 1));
        Collections.shuffle(recipes, rng);
        stock.put("ore", 3 * r - (missing > 0 ? 1 : 0));
        stock.put("fuel", r - (missing > 1 ? 1 : 0));
        long amount = g * r + (keep ? 0 : cost);
        var expected = switch (missing) {
            case 0 -> Map.<String, BigInteger>of();
            case 1 -> Map.of("ore", ONE);
            default -> Map.of("ore", ONE, "fuel", ONE);
        };
        var b = budget();
        var result = new GraphPlanner<>(new GraphCompiler<>(recipes)).plan(target, amount, stock, keep, true, b);
        if (result.status().executable() != expected.isEmpty() || !result.missingExact().equals(expected) ||
                !valueOf(r).equals(result.patternTimesExact().get("grow")))
            throw new AssertionError(stages + " " + order + " " + keep + " " + direct + " " +
                    result.status() + " " + result.missingExact() + " " + b.diagnostics());
        var initial = PlanVerifier.initialExact(result.steps(), result.recipes(), target, amount, result.seeds());
        initial.forEach((k,v) -> {
            if (v.compareTo(valueOf(stock.getOrDefault(k, 0L)).add(expected.getOrDefault(k, ZERO))) > 0)
                throw new AssertionError("not funded " + k);
        });
        var paid = new GraphPlan<>(target, amount, keep, result.steps(), result.recipes(), initial, result.seeds(),
                Map.of(), PlanningStatus.funded(), 0, 0);
        PlanVerifier.verify(paid);
        PlanVerifier.verifyRuntimeInventory(paid);
        if (keep) {
            var word = SequenceSummary.of(paid.steps(), paid.recipes());
            BigInteger movable = ZERO;
            for (int i = 0; i < stages; i++) {
                String key = "k" + i;
                var left = valueOf(stock.getOrDefault(key, 0L)).add(word.delta(key));
                if (key.equals(target)) left = left.subtract(valueOf(amount));
                movable = movable.add(left.divide(valueOf(lot[i])));
            }
            if (movable.compareTo(valueOf(lots)) < 0) throw new AssertionError("spent the last startup lot");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("order leak");
    }

    private static void longPropagation() {
        int n = 512;
        var q = ONE.shiftLeft(93);
        var d = q.add(valueOf(3));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 1; i < n; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i - 1, ONE, i, ONE.negate()), ZERO));
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, q.negate(), n - 1, q.subtract(ONE)), d.negate()));
        Collections.shuffle(rows, new Random(3707552));
        var b = budget();
        try (var bounds = CountBounds.propagationOnly(n, rows, b)) {
            while (!bounds.step()) {}
            if (bounds.blocked() || !Arrays.stream(bounds.lowerBounds()).allMatch(d::equals))
                throw new AssertionError("lost necessary bound " + b.diagnostics());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("unreleased projection");
    }

    public static void main(String[] args) {
        enumeration();
        longPropagation();
        for (int n : new int[]{2, 5, 7, 64, 241}) {
            for (int order : new int[]{290824, 892360}) {
                for (int missing = 0; missing <= 2; missing++) {
                    split(n, order, true, false, missing);
                    split(n, order, true, true, missing);
                    split(n, order, false, false, missing);
                }
            }
        }
        System.out.println("ClosedGainTest PASS");
    }
}
