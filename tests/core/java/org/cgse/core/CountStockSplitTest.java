// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A two-source trial must respect physical batch sizes and may use spare lots. */
public final class CountStockSplitTest {
    private enum Case { SINGLE, SPARE, REMAINDER, DIFFERENT_COST, PARITY, CANCEL, MEMORY }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void run(long cost, Case which, boolean reverse) {
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        var catalog = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        boolean odd = which == Case.PARITY;
        // Nine markers are required. The two deliveries need ten lots,
        // so with one spare lot the first marker must be overproduced.
        // When each lot makes two units and nine are required on each
        // side, no assignment of nine lots suffices, even with excess dust.
        // A single paired raw is already a complete allocation domain.
        int sources = which == Case.SINGLE ? 1 : 3;
        for (int i = 0; i < sources; i++) {
            String raw = "raw" + i, marker = "frame" + i;
            long lots = i == 0 && !odd && which != Case.REMAINDER ? 4 : 3;
            stock.put(raw, lots * cost + cost - 1);
            inputs.add(new GraphRecipe.Slot<>(marker, 3));
            for (int j = 0; j < 2; j++) {
                String id = raw + "/" + j;
                long debit = which == Case.DIFFERENT_COST && j == 1 ? cost + 1 : cost;
                var output = new LinkedHashMap<String, Long>();
                output.put(marker, 1L);
                output.put("part" + j, odd ? 2L : 1L);
                if (odd) output.put("dust" + j, 1L);
                catalog.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(raw, debit)), output));
            }
        }
        for (int j = 0; j < 2; j++) {
            inputs.add(new GraphRecipe.Slot<>("part" + j, which == Case.SINGLE ? 2 : odd ? 9 : 5));
            if (odd) inputs.add(new GraphRecipe.Slot<>("dust" + j, 1));
        }
        catalog.add(new GraphRecipe<>("finish", "finish", inputs, Map.of("goal", 1L)));
        if (reverse) Collections.reverse(catalog);
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 100_000, 100_000, 8192, 1L << 20, stop::get, System::nanoTime);
        var compiler = new GraphCompiler<>(catalog);
        if (which == Case.SINGLE) {
            try (var trial = new BalanceTrial<>(compiler, "goal", 1, stock, Set.of(), false, false, b, System.nanoTime())) {
                while (!trial.step()) {}
                var plan = trial.result();
                check(plan != null && plan.status().executable());
                check(plan.initialExact().equals(Map.of("raw0", BigInteger.valueOf(cost * 4))));
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            }
            check(b.reservedBytes() == 0);
        }
        try (var root = RecipeCountModel.create(compiler, "goal", 1, stock, Map.of(), Set.of(), Set.of(), true, b);
             var relaxed = root.terminalView(stock.keySet())) {
            var x = new BigInteger[root.recipes.size()];
            Arrays.fill(x, BigInteger.ZERO);
            for (int i = 0; i < x.length; i++)
                if (root.recipes.get(i).id().equals("finish")) x[i] = BigInteger.ONE;
            long held = which == Case.MEMORY ? b.availableBytes() : 0;
            check(b.tryReserve(held));
            long before = b.reservedBytes();
            try (var attempt = CountSplitRepair.propose(root, relaxed, stock.keySet(), x, b)) {
                if (which == Case.MEMORY) { check(attempt == null); return; }
                int steps = 0;
                while (!attempt.step()) if (which == Case.CANCEL && ++steps == 4) stop.set(true);
                check(which != Case.CANCEL);
                if (which == Case.REMAINDER || which == Case.DIFFERENT_COST) {
                    check(!attempt.solved());
                    return;
                }
                check(attempt.solved());
                // Independent physical prefix: run the chosen suppliers
                // from raw material, then execute the final recipe once.
                var stockAfter = new HashMap<>(stock);
                for (int i = 0; i < x.length; i++) {
                    var r = root.recipes.get(i);
                    if (r.id().equals("finish")) { check(x[i].equals(BigInteger.ONE)); continue; }
                    long q = x[i].longValueExact();
                    check(q >= 0);
                    var slot = r.slots().get(0);
                    stockAfter.merge(slot.key(), -Math.multiplyExact(slot.amount(), q), Math::addExact);
                    r.outputs().forEach((k,v) -> stockAfter.merge(k, v * q, Math::addExact));
                }
                for (var slot : inputs) check(stockAfter.get(slot.key()) >= slot.amount());
                long missing = 0;
                for (var raw : stock.keySet()) missing += Math.max(0, -stockAfter.get(raw));
                check(missing == (odd ? 1 : 0));
            } catch (CancellationException cancelled) {
                check(which == Case.CANCEL && stop.get());
            } finally {
                check(b.reservedBytes() == before);
                b.release(held);
            }
        } finally { check(b.reservedBytes() == 0); }
    }

    public static void main(String[] args) {
        for (boolean reverse : new boolean[]{false, true}) {
            run(1, Case.SINGLE, reverse);
            run(1, Case.SPARE, reverse);
            run(1, Case.PARITY, reverse);
            for (long cost : new long[]{3, 1L << 55}) {
                run(cost, Case.SINGLE, reverse);
                run(cost, Case.SPARE, reverse);
                run(cost, Case.REMAINDER, reverse);
                run(cost, Case.DIFFERENT_COST, reverse);
                run(cost, Case.CANCEL, reverse);
                run(cost, Case.MEMORY, reverse);
            }
        }
    }
}
