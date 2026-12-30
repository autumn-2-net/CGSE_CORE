// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** Two production lines satisfy their private outputs from stock only
 * if the second line also changes sides. The paid recipe cannot be
 * trimmed in isolation. No permutation may invent an unpaid plan. */
public final class CountPairedRefundTest {
    private static final Map<String, Long> STOCK = Map.of("p", 1L, "q", 1L);

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("Unexpected shared production");
    }

    private static GraphRecipe<String> make(String id, String common, String side, long amount) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(id.substring(0, 1), 1)),
                Map.of(common, 1L, side, amount));
    }

    private static List<GraphRecipe<String>> recipes(boolean possible) {
        return new ArrayList<>(List.of(
                make("pA", "P", "A", 1), make("pB", "P", "B", 1),
                make("qA", "Q", "A", possible ? 2 : 1), make("qB", "Q", "B", 2),
                new GraphRecipe<>("end", "end", List.of(new GraphRecipe.Slot<>("P", 1),
                        new GraphRecipe.Slot<>("Q", 1), new GraphRecipe.Slot<>("A", 2),
                        new GraphRecipe.Slot<>("B", 1)), Map.of("T", 1L))));
    }

    private static void polish(boolean possible, boolean reverse) {
        var list = recipes(possible);
        if (reverse) Collections.reverse(list);
        var catalog = new LinkedHashMap<String, GraphRecipe<String>>();
        for (var r : list) catalog.put(r.id(), r);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("pA", 2),
                new PlanStep.Batch("qB", 1), new PlanStep.Batch("end", 1)));
        var paid = new GraphPlan<>("T", 1, false, word, catalog, Map.of("p", TWO, "q", ONE),
                Map.of(), Map.of("p", ONE), GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(paid.fundedForVerification());
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        for (String key : List.of("T", "p", "q", "P", "Q", "A", "B")) {
            var row = new BalancedFlow.Material<>(new String(key));
            row.raw = STOCK.containsKey(key);
            row.index = rows.size();
            for (int j = 0; j < list.size(); j++) {
                var r = list.get(j);
                long v = r.outputs().getOrDefault(key, 0L) - r.inputs().getOrDefault(key, 0L);
                if (v != 0) row.term(j, valueOf(v));
            }
            rows.add(row);
        }
        var budget = new PlanningBudget(0, 100000, 1L << 20, () -> false, System::nanoTime);
        try (var step = new CountBillDescent<>(rows, STOCK, ONE, list.size(),
                i -> list.get(i).id(), paid, budget)) {
            step.priceRawInputs();
            while (!step.step()) {}
            var x = step.result();
            // The operator only emits a changed vector. A failed refund
            // leaves the verified incumbent available to the caller.
            require((x != null) == possible);
            if (x == null) {
                x = new BigInteger[list.size()];
                for (int i = 0; i < list.size(); i++)
                    x[i] = paid.patternTimesExact().getOrDefault(list.get(i).id(), ZERO);
            }
            var balances = new HashMap<>(STOCK);
            for (int j = 0; j < x.length; j++) {
                var r = list.get(j);
                if (r.id().equals("end")) { require(x[j].equals(ONE)); continue; }
                for (int run = 0; run < x[j].intValueExact(); run++) {
                    for (var slot : r.slots()) balances.merge(slot.key(), -slot.amount(), Long::sum);
                    r.outputs().forEach((k, v) -> balances.merge(k, v, Long::sum));
                }
            }
            require(balances.get("p") == (possible ? 0 : -1) && balances.get("q") == 0);
            catalog.get("end").inputs().forEach((k, v) -> require(balances.getOrDefault(k, 0L) >= v));
            require(paid.missingExact().equals(Map.of("p", ONE)));
        }
        require(budget.reservedBytes() == 0);
    }

    private static void preview(Map<String, Long> stock, int stop) {
        var flag = new AtomicBoolean();
        var b = new PlanningBudget(0, 100000, 4L << 20, flag::get, System::nanoTime);
        var compiler = new GraphCompiler<>(recipes(true));
        var dropped = Set.of(new String("p"), new String("q"));
        try (var original = RecipeCountModel.forProofs(compiler, "T", 1, stock,
                Map.of(), Set.of(), Set.of(), true, b);
             var view = original.terminalView(dropped)) {
            var lower = new BigInteger[original.recipes.size()];
            for (int j = 0; j < lower.length; j++) lower[j] = original.recipes.get(j).id().equals("end") ? ONE : ZERO;
            long held = b.reservedBytes();
            var small = new PlanningBudget(0, 100000, 1L, () -> false, System::nanoTime);
            require(CountSplitRepair.propose(original, view, dropped, lower, small) == null);
            require(small.reservedBytes() == 0);
            try (var trial = CountSplitRepair.propose(original, view, dropped, lower, b)) {
                int visits = 0;
                while (true) {
                    if (++visits == stop) flag.set(true);
                    if (trial.step()) break;
                }
                require(!flag.get());
                if (!stock.equals(STOCK)) require(!trial.solved());
            } catch (CancellationException cancel) {
                require(stop > 0 && flag.get());
            }
            require(b.reservedBytes() == held);
        }
        require(b.reservedBytes() == 0);
    }

    public static void main(String[] args) {
        for (boolean possible : new boolean[]{true, false}) {
            polish(possible, false);
            polish(possible, true);
        }
        preview(STOCK, -1);
        preview(Map.of("p", 1L, "q", 1_000_000L), -1);
        for (int i = 1; i <= 20; i++) preview(STOCK, i);
    }
}
