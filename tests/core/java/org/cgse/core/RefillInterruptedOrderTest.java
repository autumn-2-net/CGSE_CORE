// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** A common first material must not hide an already paid receipt on a limit. */
public final class RefillInterruptedOrderTest {
    private record Key(int id) {
        static boolean sealed;
        @Override public int hashCode() {
            if (sealed) throw new AssertionError("map lookup after cutoff");
            return 17; // even the key hash cannot witness a difference
        }
    }

    private static GraphPlan<Key> order(int n, int rotation, int price, boolean owned) {
        var inputs = new LinkedHashMap<Key, BigInteger>();
        var slots = new ArrayList<GraphRecipe.Slot<Key>>();
        for (int i = 0; i < n; i++) {
            Key k = new Key((i + rotation) % n);
            int qty = k.id == n - 1 ? price : 1;
            slots.add(new GraphRecipe.Slot<>(k, qty));
            inputs.put(k, BigInteger.valueOf(qty));
        }
        var target = new Key(-1);
        var r = new GraphRecipe<>("job" + price, "job", slots, Map.of(target, 1L));
        var p = new GraphPlan<>(target, 1, false, new PlanStep.Batch(r.id(), 1),
                Map.of(r.id(), r), inputs, Map.of(), inputs, PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 1, 1);
        PlanVerifier.verify(p.fundedForVerification());
        return owned ? p.restrictedChoice() : p;
    }

    private static void run(int n, int rotation, boolean copy) {
        var saved = order(n, rotation, 3, copy);
        var next = order(n, (rotation + 1) % n, 2, !copy);
        var budget = new PlanningBudget(0, 1, () -> false);
        budget.charge(1);
        var before = budget.nodes();
        // On the first cut, no new charged comparison is possible.
        var retained = RefillPublication.interrupted(saved, next, budget);
        if (!PlanRetention.sameWitness(retained, next) || retained.alternatives().size() != 1 ||
                !PlanRetention.sameWitness(retained.alternatives().get(0), saved))
            throw new AssertionError("missed verified improvement, rotation=" + rotation + ", size=" + n);
        Key.sealed = true;
        try {
            var again = RefillPublication.interrupted(saved, next, budget);
            if (!PlanRetention.sameWitness(again, next) || again.alternatives().size() != 1 ||
                    !PlanRetention.sameWitness(again.alternatives().get(0), saved))
                throw new AssertionError("post-limit copy lost price or previous word");
            var replay = RefillPublication.interrupted(again, next, budget);
            if (!PlanRetention.sameWitness(replay, next) || replay.alternatives().size() != 1)
                throw new AssertionError("duplicated option");
            var reversed = RefillPublication.interrupted(next, saved, budget);
            if (!PlanRetention.sameWitness(reversed, next) || reversed.alternatives().size() != 1)
                throw new AssertionError("order-dependent provisional price");
        } finally { Key.sealed = false; }
        if (before != budget.nodes() || budget.reservedBytes() != 0) throw new AssertionError("post-cut charge");
        // The charged replay can also decide the missing-only order. Do
        // not defer that decision until a later archive comparison.
        var active = new PlanningBudget(0, 100_000, () -> false);
        var catalog = new GraphCompiler<>(List.copyOf(next.recipes().values()));
        var verifier = new RefillWitnessCheck<>(catalog, Map.of(), Set.of(), Map.of(), Set.of(), true, active);
        try (var merge = new RefillPublication<>(saved, next, active).recheck(verifier)) {
            while (true) {
                if (merge.step()) throw new AssertionError("deferred to full comparison");
                if (PlanRetention.sameWitness(merge.result(), next)) break;
            }
            active.charge(active.remainingWork());
            long stop = active.nodes();
            Key.sealed = true;
            try {
                if (!PlanRetention.sameWitness(merge.result(), next) || active.nodes() != stop)
                    throw new AssertionError("lost checked improvement during interruption");
            } finally { Key.sealed = false; }
        }
        if (active.reservedBytes() != 0) throw new AssertionError("replay leak");
        var funded = new PlanningBudget(0, 100_000, () -> false);
        try (var merge = RefillPublication.merge(saved, next, next, funded)) {
            if (!PlanRetention.sameWitness(merge.result(), next)) throw new AssertionError("lost selection");
            while (!merge.step()) {}
            if (merge.result().missingExact().get(new Key(n - 1)).intValueExact() != 2 ||
                    !merge.result().alternatives().isEmpty()) throw new AssertionError("archive dominance");
        }
    }

    public static void main(String[] args) {
        for (int n : new int[]{2, 73})
            for (int offset : new int[]{0, 1, n - 1})
                for (boolean copy : new boolean[]{false, true}) run(n, offset, copy);
        var a = new ReceiptAmounts<Key, BigInteger>();
        var b = new ReceiptAmounts<Key, BigInteger>();
        var x = BigInteger.ONE.shiftLeft(190);
        for (int i = 0; i < 80; i++) {
            a.put(new Key(i), x);
            b.put(new Key(79 - i), x);
        }
        a.put(new Key(80), BigInteger.ONE);
        a.remove(new Key(80));
        if (ReceiptAmounts.distinct(a, b)) throw new AssertionError("permutation");
        a.put(new Key(79), x.add(BigInteger.ONE.shiftLeft(128)));
        if (!ReceiptAmounts.distinct(a, b)) throw new AssertionError("wide reduction");
    }
}
