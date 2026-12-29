// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** An exact order on the input bills is an independent oracle here: a
 * single firing, no stock, no seed and no other source of any input. */
public final class ReceiptAntichainTest {
    private record Key(int id, int hash) {
        @Override public int hashCode() { return hash; }
    }

    private static GraphPlan<Key> word(Key goal, List<Key> keys, int[] v, int id) {
        var inputs = new ArrayList<GraphRecipe.Slot<Key>>();
        for (int k = 0; k < v.length; k++) if (v[k] > 0)
            inputs.add(new GraphRecipe.Slot<>(keys.get(k), v[k]));
        String name = "word" + id;
        var r = new GraphRecipe<>(name, name, inputs, Map.of(goal, 1L));
        var p = new GraphPlan<>(goal, 1, false, new PlanStep.Batch(name, 1), Map.of(name, r),
                r.inputs(), Map.of(), r.inputs(), GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(p.fundedForVerification());
        return p;
    }

    private static boolean atMost(int[] a, int[] b) {
        for (int i = 0; i < a.length; i++) if (a[i] > b[i]) return false;
        return true;
    }

    private static long run(List<int[]> offers, boolean collision, boolean checkEach) {
        var keys = new ArrayList<Key>();
        for (int i = 0; i < offers.get(0).length; ++i) keys.add(new Key(i, collision ? 0 : i));
        var goal = new Key(-1, -1);
        var oracle = new ArrayList<int[]>();
        var budget = new PlanningBudget(0, 60_000_000, () -> false);
        GraphPlan<Key> plan = null;
        int count = 0;
        for (var vector : offers) {
            var p = word(goal, keys, vector, count++);
            if (oracle.stream().noneMatch(old -> atMost(old, vector))) {
                oracle.removeIf(old -> atMost(vector, old));
                oracle.add(vector);
            }
            if (plan == null) plan = p;
            else {
                var prior = plan;
                var frontier = RefillFrontier.trade(prior, p, budget);
                while (!frontier.step()) {
                    if (frontier.result() != prior) throw new AssertionError("Half-published reduction");
                }
                plan = frontier.result();
            }
            if (!plan.alternativesCompared() || plan.alternativesLimited() || plan.alternatives().size() + 1 != oracle.size())
                throw new AssertionError("Archive cardinality changed after offer " + count);
            if (!checkEach && count < offers.size()) continue;
            var actual = new HashSet<List<BigInteger>>();
            var all = new ArrayList<>(plan.alternatives());
            all.add(plan);
            for (var item : all) {
                PlanVerifier.verifyRuntimeInventory(item.fundedForVerification());
                actual.add(keys.stream().map(k -> item.missingExact().getOrDefault(k, BigInteger.ZERO)).toList());
            }
            for (var row : oracle)
                if (!actual.remove(Arrays.stream(row).mapToObj(BigInteger::valueOf).toList()))
                    throw new AssertionError("Dropped " + Arrays.toString(row) + " after " + count);
            if (!actual.isEmpty()) throw new AssertionError("Dominated plans retained");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Archive scratch leak");
        return budget.nodes();
    }

    public static void main(String[] args) {
        var random = new Random(57231);
        var offers = new ArrayList<int[]>();
        for (int i = 0; i < 512; i++) offers.add(new int[] {i, 511 - i});
        long work = run(offers, false, false);
        Collections.shuffle(offers, random);
        long shuffled = run(offers, false, false);
        offers.add(new int[]{0, 1});
        offers.add(new int[]{1, 0});
        long compressed = run(offers, true, false);
        System.out.println("fixed=" + work + " shuffled=" + shuffled + " reduced=" + compressed);
        offers.clear();
        for (int i = 0; i < 126; i++) {
            int[] v = random.ints(6, 0, 6).toArray();
            v[i % v.length]++;
            offers.add(v);
            if (i % 9 == 0) offers.add(v.clone());
        }
        for (boolean collide : List.of(false, true)) {
            Collections.shuffle(offers, random);
            run(offers, collide, true);
        }
    }
}
