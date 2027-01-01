// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/**
 * Each press consumes one fuel, grows T by one and can spend or
 * return either tool. A fresh press needs no T, so terminal resupply
 * always permits a restart. Fuel exhausts every possible firing word.
 * No smaller subword can have the same net production as a forced
 * solution. This oracle does not call the planner's fold or guards.
 */
public final class SeedDebitOracleTest {
    private record Move(int a, int b, int t, int outA, int outB) {
        GraphRecipe<String> recipe(int i) {
            var slots = new ArrayList<GraphRecipe.Slot<String>>();
            slots.add(new GraphRecipe.Slot<>("U", 1));
            if (a > 0) slots.add(new GraphRecipe.Slot<>("A", a));
            if (b > 0) slots.add(new GraphRecipe.Slot<>("B", b));
            if (t > 0) slots.add(new GraphRecipe.Slot<>("T", t));
            var out = new TreeMap<String, Long>();
            if (outA > 0) out.put("A", (long) outA);
            if (outB > 0) out.put("B", (long) outB);
            out.put("T", t + 1L);
            return new GraphRecipe<>("r" + i, "r" + i, slots, out);
        }
    }

    private static final String[] keys = {"A", "B", "T", "U"};
    private static Map<String, Long> positive(int[] vector) {
        Map<String, Long> map = new LinkedHashMap<>();
        for (int i = 0; i < vector.length; i++)
            if (vector[i] > 0) map.put(keys[i], (long) vector[i]);
        return map;
    }
    private final Move[] moves = new Move[4];
    private final int[] reserve = new int[4], stock = new int[4], raw = new int[4];
    private final int n;
    private final boolean force;
    private final GraphPlan<String> initial;
    private final int id;
    private final List<int[]> vectors = new ArrayList<>();
    private int minimum = 4;
    private int reports, types, pareto, interrupted;

    // Debit before each return, including the first firing.
    private record Fold(int[] limits, int[] need, int[] peak, int[] used) {}
    private Fold replay(int[] word) {
        int[] used = new int[4], peak = new int[4];
        for (int x : word) {
            Move m = moves[x];
            int[] debit = {m.a, m.b, m.t, 1}, credit = {m.outA, m.outB, m.t + 1, 0};
            for (int i = 0; i < 4; i++) {
                used[i] += debit[i];
                peak[i] = Math.max(peak[i], used[i]);
                used[i] -= credit[i];
            }
        }
        int[] retained = reserve.clone(), need = peak.clone();
        for (int i = 0; i < 4; i++) {
            if (used[i] <= 0) retained[i] = Math.max(retained[i], peak[i]);
            need[i] = Math.max(peak[i], retained[i] + used[i] + (i == 2 ? n : 0));
        }
        return new Fold(retained, need, peak, used);
    }
    private static int size(int[] v) {
        int cost = 0;
        for (int i : v)
            if (i > 0) cost++;
        return cost;
    }

    private void add(int[] word) {
        // A forced order must have actual machine output covering
        // delivery. Every firing increases the target by exactly one.
        if (force) {
            int gross = 0;
            for (int i : word) gross += moves[i].t + 1;
            if (gross < n) return;
        }
        var alt = replay(word);
        // For a fixed word the balances are independent. Enumerate
        // every distinct possible minimum retention in each coordinate.
        // Going above the largest prefix can never help: both the opening
        // funds and the final obligation would grow by the same amount.
        for (int j = 0; j < 4; j++) {
            boolean found = false;
            for (int loan = reserve[j]; loan <= Math.max(reserve[j], alt.peak[j]); loan++) {
                if (alt.used[j] <= 0 && loan < alt.peak[j]) continue;
                int cash = initial.status().executable() ? stock[j] : raw[j] + loan;
                if (alt.peak[j] > cash || cash - alt.used[j] < loan + (j == 2 ? n : 0)) continue;
                alt.limits[j] = loan;
                found = true;
                break;
            }
            if (!found) return;
        }
        vectors.add(alt.limits);
        minimum = Math.min(minimum, size(alt.limits));
    }

    private SeedDebitOracleTest(int number, long seed) {
        id = number;
        var r = new Random(seed + number * 31L);
        n = 1 + r.nextInt(3);
        force = r.nextBoolean();
        var required = new ArrayList<PlanStep>();
        for (int i = 0; i < n; i++) required.add(new PlanStep.Batch("r0", 1));
        for (int i = 0; i < 4; i++) {
            int a = i == 0 ? r.nextInt(4) + 1 : r.nextInt(5);
            int b = i == 0 ? r.nextInt(3) + 1 : r.nextInt(4);
            int t = i == 0 ? r.nextInt(4) + 1 : i == 1 ? 0 : r.nextInt(4);
            moves[i] =
                    new Move(a, b, t, r.nextBoolean() ? a : r.nextInt(a + 1), r.nextBoolean() ? b : r.nextInt(b + 1));
        }
        for (int i = 0; i < 3; i++) reserve[i] = r.nextInt(4) == 0 ? 1 + r.nextInt(2) : 0;
        var ref = replay(new int[n]);
        int[] missing = new int[4];
        for (int j = 0; j < 4; j++) {
            stock[j] = j == 3
                    ? n
                    : (number % 2 == 0 || r.nextBoolean() ? ref.need[j] + r.nextInt(3) : r.nextInt(ref.need[j] + 1));
            missing[j] = Math.max(0, ref.need[j] - stock[j]);
            raw[j] = Math.max(stock[j], ref.need[j] - ref.limits[j]);
        }
        initial = new GraphPlan<>("T", n, true, new PlanStep.Sequence(required), Map.of("r0", moves[0].recipe(0)),
                positive(ref.need), positive(ref.limits), positive(missing),
                size(missing) == 0 ? PlanningStatus.funded() : PlanningStatus.refill(false), 0,
                0);
        for (int length = force ? 1 : 0; length <= n; length++) {
            for (int encoded = 0; encoded < (1 << (2 * length)); encoded++) {
                int[] word = new int[length];
                for (int j = 0; j < length; j++) word[j] = (encoded >>> (2 * j)) & 3;
                add(word);
            }
        }
        if (vectors.isEmpty()) throw new AssertionError("Original word lost");
    }

    private AssertionError error(String detail, GraphPlan<String> p) {
        return new AssertionError(id + " " + detail + " rows=" + Arrays.toString(moves) + " n=" + n + " force=" + force
                + " hold=" + positive(reserve) + " stock=" + positive(stock) + " spend=" + positive(raw) + " original="
                + initial.seeds() + " " + initial.initial() + " bill=" + initial.missing() + " found=" + p.seeds() + " "
                + p.initial() + " " + p.patternTimesExact() + " cert=" + p.seedOptimality() + " best types=" + minimum);
    }

    private void audit(GraphPlan<String> p) {
        reports++;
        PlanVerifier.verify(p.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
        for (int j = 0; j < 4; j++) {
            long kept = p.seeds().getOrDefault(keys[j], 0L);
            long paid = p.initial().getOrDefault(keys[j], 0L);
            if (kept < reserve[j] || paid > (initial.status().executable() ? stock[j] : raw[j] + kept)
                    || p.missing().getOrDefault(keys[j], 0L) != Math.max(0L, paid - stock[j]))
                throw error("funding", p);
        }
        BigInteger count = p.patternTimesExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add);
        if (force) {
            int gross = 0;
            for (int i = 0; i < moves.length; i++)
                gross +=
                        (moves[i].t + 1) * p.patternTimesExact().getOrDefault("r" + i, BigInteger.ZERO).intValueExact();
            if (count.signum() == 0 || gross < n) throw error("missing forced manufacture", p);
        }
        var c = p.seedOptimality();
        if (c == null) return;
        if (c.types() != p.seeds().size() || c.lowerTypeBound() > minimum
                || c.cardinalityProven() && c.types() != minimum)
            throw error("type", p);
        if (c.quantitiesParetoProven()) {
            for (var v : vectors) {
                boolean less = false, larger = false;
                for (int i = 0; i < 4; i++) {
                    long field = p.seeds().getOrDefault(keys[i], 0L);
                    less |= v[i] < field;
                    larger |= v[i] > field;
                }
                if (less && !larger) throw error("Pareto " + positive(v), p);
            }
        }
    }
    private void run(long quota) {
        var catalog = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 4; i++) catalog.add(moves[i].recipe(i));
        if ((id & 2) != 0) Collections.reverse(catalog);
        var budget = new PlanningBudget(0, quota, () -> false);
        try (var search = new SeedOptimization<>(new GraphCompiler<>(catalog), initial, positive(stock),
                     positive(reserve), Set.of(), Set.of(), force, budget, false)) {
            search.publishTo(this::audit);
            try {
                while (!search.step()) {}
            } catch (PlanningBudget.Exhausted stop) {
                // Small reruns deliberately interrupt the request. Check the
                // retained word and all claims even when the final trial paused.
                if (quota == 2_000_000 || stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw stop;
                interrupted++;
            }
            var p = search.result();
            audit(p);
            var c = p.seedOptimality();
            if (c != null && c.cardinalityProven()) types++;
            if (c != null && c.quantitiesParetoProven()) pareto++;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("seed workspace");
        }
    }

    public static void main(String[] args) {
        int samples = args.length > 0 ? Integer.parseInt(args[0]) : 192;
        long seed = args.length > 1 ? Long.parseLong(args[1]) : 0x2724d5L;
        int start = args.length > 2 ? Integer.parseInt(args[2]) : 0;
        int tested = 0, checks = 0, types = 0, pareto = 0, failed = 0, stock = 0, interrupted = 0;
        for (int i = start; i < start + samples; i++) {
            var test = new SeedDebitOracleTest(i, seed);
            try {
                test.run(2_000_000);
                if (i % 8 == 0) test.run(128L << (i % 7));
                tested++;
                checks += test.reports;
                types += test.types;
                pareto += test.pareto;
                interrupted += test.interrupted;
                if (test.initial.status().executable()) stock++;
            } catch (RuntimeException | AssertionError e) {
                failed++;
                if (failed <= 4) e.printStackTrace();
            }
        }
        System.out.println("models=" + tested + " stock=" + stock + " audited=" + checks + " types=" + types
                + " pareto=" + pareto + " smallStops=" + interrupted + " failed=" + failed);
        if (failed != 0) throw new AssertionError("false reports=" + failed);
    }
}
