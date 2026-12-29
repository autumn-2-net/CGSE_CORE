// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Same-domain archival, immutable publication and cross-domain redaction. */
public final class ReceiptArchiveTest {
    private static GraphPlan<String> make(int index) {
        var id = "lot" + index;
        var recipe = new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(id, 1)), Map.of("end", 1L));
        var plan = new GraphPlan<>("end", 1, false, new PlanStep.Batch(id, 1),
                Map.of(id, recipe), recipe.inputs(), Map.of(), recipe.inputs(),
                GraphPlan.Result.MISSING_INPUT, 1, 0);
        PlanVerifier.verify(plan.fundedForVerification());
        return plan.withRefillOptimality(new GraphPlan.RefillOptimality(true, true));
    }

    private static GraphPlan<String> share(String left, int x, String right, int y) {
        var id = left + x + right + y;
        var recipe = new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(left, x),
                new GraphRecipe.Slot<>(right, y)), Map.of("end", 1L));
        var plan = new GraphPlan<>("end", 1, false, new PlanStep.Batch(id, 1),
                Map.of(id, recipe), recipe.inputs(), Map.of(), recipe.inputs(),
                GraphPlan.Result.MISSING_INPUT, 1, 0);
        PlanVerifier.verify(plan.fundedForVerification());
        return plan;
    }

    private static void payloads(long mainCharge) {
        var b = new PlanningBudget(0, 100_000, 1L << 20, () -> false, System::nanoTime);
        var primary = make(0);
        var a = share("ore", 5, "dust", 8);
        var c = share("ore", 6, "dust", 6);
        var d = share("ore", 5, "dust", 7);
        var bad = share("ore", 7, "dust", 7);
        var e = share("ore", 3, "dust", 5);
        var path = List.of(a, c, d, bad, e);
        // The third offer replaces one option, the fourth is dominated.
        // The last takes over and deletes both former siblings.
        var sizes = List.of(1700L, 4100L, 9000L, 2100L, 7300L);
        var kept = List.of(1700L, 5800L, 13100L, 13100L, 7300L);
        b.reserve(mainCharge);
        var result = primary;
        for (int i = 0; i < path.size(); i++) {
            var candidate = path.get(i);
            long before = b.reservedBytes();
            b.reserve(sizes.get(i));
            var merge = RefillFrontier.trade(result, candidate, i == path.size() - 1, b);
            merge.account(mainCharge, sizes.get(i));
            while (!merge.step()) {
                if (b.reservedBytes() != before + sizes.get(i)) throw new AssertionError("Premature release");
            }
            result = merge.result();
            if (merge.retainedBytes() != mainCharge + kept.get(i) ||
                    merge.primaryBytes() != (i == path.size() - 1 ? sizes.get(i) : mainCharge))
                throw new AssertionError("Wrong receipt charge at " + i + " " + merge.retainedBytes());
            b.release(b.reservedBytes() - merge.retainedBytes());
        }
        if (!PlanRetention.sameWitness(result, e) || result.alternatives().size() != 1 ||
                !PlanRetention.sameWitness(result.alternatives().get(0), primary))
            throw new AssertionError("Lost non-dominated material choice");
        b.release(b.reservedBytes());
    }

    private static void families() {
        var main = make(0);
        var group = new ArrayList<GraphPlan<String>>();
        for (int i = 1; i < 96; i++) group.add(share("ore", i, "dust", 96 - i));
        var other = share("wood", 12, "oil", 27);
        for (int where : new int[] { 0, 47, group.size() }) {
            var arrivals = new ArrayList<>(group);
            arrivals.add(where, other);
            for (var kind : List.of("bulk", "stream", "reclaim")) {
                boolean reclaim = "reclaim".equals(kind);
                long cap = reclaim ? 2L << 20 : 8192;
                var budget = new PlanningBudget(0, 100_000, cap, () -> false, System::nanoTime);
                try (var store = new ReceiptOptions.Storage(budget)) {
                    var result = main;
                    if ("stream".equals(kind)) {
                        for (var option : arrivals) {
                            var next = ReceiptOptions.copy(result.alternatives()).append(option);
                            result = store.retain(result, main.comparedAlternatives(next));
                        }
                    } else {
                        result = store.retain(result, main.comparedAlternatives(ReceiptOptions.copy(arrivals)));
                        if (reclaim) {
                            if (result.alternativesLimited()) throw new AssertionError("Premature eviction");
                            result = store.reclaim(result, cap - 8192);
                        }
                    }
                    if (!result.alternativesLimited() || !result.alternativesCompared() ||
                            result.alternatives().size() < 2 || !result.alternatives().contains(other) ||
                            !PlanRetention.sameWitness(result, main) || budget.reservedBytes() > 8192)
                        throw new AssertionError("Lost a payable source " + kind + " " + where + " " +
                                result.alternatives().size() + " " + budget.reservedBytes());
                    for (var option : result.alternatives()) PlanVerifier.verify(option.fundedForVerification());
                }
                if (budget.reservedBytes() != 0) throw new AssertionError("Archive pressure leak");
            }
        }
    }

    public static void main(String[] args) {
        payloads(0); // previously transferred to the parent
        payloads(3200);
        families();
        var start = make(0);
        var published = new PlanChannel<String>(1);
        var paid = ReceiptOptions.<String>empty();
        var expected = new ArrayList<GraphPlan<String>>();
        var first = new ArrayList<GraphPlan<String>>();
        var random = new Random(32921);
        for (int i = 1; i <= 1024; i++) {
            var item = make(i);
            int slot = random.nextInt(paid.size() + 1);
            // Model removal of dominated ranges and insertion of a replacement.
            int end = i % 7 == 0 ? Math.min(paid.size(), slot + 2) : slot;
            paid = paid.range(0, slot).append(item).concat(paid.range(end, paid.size()));
            expected.subList(slot, end).clear();
            expected.add(slot, item);
            published.selectArchive(start.comparedAlternatives(paid), false);
            if (i <= 3) first.add(published.latest().plan());
            if ((i & (i - 1)) == 0) {
                if (!paid.equals(expected)) throw new AssertionError("Splice reordered a witness");
                var visible = published.latest().plan();
                if (visible.alternatives().size() != paid.size() || !visible.alternativesCompared())
                    throw new AssertionError("Unstable checked prefix");
                for (int j = 0; j < paid.size(); j++) {
                    var option = visible.alternatives().get(j);
                    if (option.refillOptimality() != null || !option.conditionalPreview()
                            || !PlanRetention.sameWitness(option, paid.get(j))
                            || paid.get(j).refillOptimality() == null)
                        throw new AssertionError("Scope or identity leaked");
                }
            }
        }
        for (int i = 0; i < first.size(); i++) {
            if (first.get(i).alternatives().size() != i + 1) throw new AssertionError("Published prefix mutated");
        }
        var plan = start.comparedAlternatives(paid);
        for (long memory : new long[] { 8192, 65536, 8L << 20 }) {
            var b = new PlanningBudget(0, 100_000, memory, () -> false, System::nanoTime);
            try (var store = new ReceiptOptions.Storage(b)) {
                var seen = start;
                for (int i = 1; i <= paid.size(); i++)
                    seen = store.retain(seen, start.comparedAlternatives(paid.range(0, i)));
                boolean truncated = seen.alternatives().size() < paid.size();
                if (truncated != seen.alternativesLimited() || truncated != (memory < (8L << 20))
                        || !seen.alternativesCompared() || !PlanRetention.sameWitness(seen, plan)
                        || b.reservedBytes() > memory || seen.alternatives().isEmpty())
                    throw new AssertionError("Retention at " + memory);
                if (!truncated && !seen.alternatives().equals(expected)) throw new AssertionError("Silent truncation");
                // A full optional store must never block the newly selected primary.
                var better = paid.get(0);
                var replacement = store.retain(seen, better.withAlternatives(paid.range(1, paid.size()).append(start)));
                if (!PlanRetention.sameWitness(better, replacement)) throw new AssertionError("Lost leader");
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Archive leak");
        }
    }
}
