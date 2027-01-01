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
                PlanningStatus.refill(false).proven(), 1, 0);
        PlanVerifier.verify(plan.fundedForVerification());
        return plan.withRefillOptimality(new GraphPlan.RefillOptimality(true, true));
    }

    private static GraphPlan<String> share(String left, int x, String right, int y) {
        var id = left + x + right + y;
        var recipe = new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(left, x),
                new GraphRecipe.Slot<>(right, y)), Map.of("end", 1L));
        var plan = new GraphPlan<>("end", 1, false, new PlanStep.Batch(id, 1),
                Map.of(id, recipe), recipe.inputs(), Map.of(), recipe.inputs(),
                PlanningStatus.refill(false).proven(), 1, 0);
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

    private static void relay(boolean expired, long memory, boolean settled) {
        boolean[] late = {false};
        var b = new PlanningBudget(1000, 1, 1000, 8192, memory, () -> false,
                () -> late[0] ? 1_000_000_000L : 0);
        var a = make(0);
        var g = new ArrayList<GraphPlan<String>>();
        for (int i = 1; i <= 18; i++) g.add(make(i));
        var left = a.withAlternatives(g.subList(0, 12));
        var right = a.withAlternatives(g.subList(8, 18));
        b.charge(1);
        late[0] = expired;
        int bound = settled ? g.size() : left.alternatives().size() + right.alternatives().size();
        var first = RefillPublication.interrupted(left, right, b);
        var second = RefillPublication.interrupted(right, left, b);
        for (int round = 0; round < 64; round++) {
            var prior = first;
            first = RefillPublication.interrupted(first, second, b);
            second = prior;
            if (first.alternatives().size() > bound || !first.alternatives().containsAll(g) ||
                    first.alternativesCompared() || b.nodes() != 1 || b.reservedBytes() != 0 || first.alternativesLimited())
                throw new AssertionError("relay duplicated or lost approved witnesses " + first.alternatives().size());
        }
    }

    private static void overlap() {
        var b = new PlanningBudget(0, 10_000, 1L << 20, () -> false, System::nanoTime);
        var shared = make(1);
        var whole = ReceiptOptions.copy(List.of(shared, make(2)));
        var projected = ReceiptOptions.restricted(List.of(shared, make(3)));
        var conditional = ReceiptOptions.conditional(List.of(shared, make(4)));
        var bundle = whole.overlay(projected, b).overlay(conditional, b);
        // Equal parent and physical references do not let a redacted
        // receipt replace a priced one. Conversely a second delivery of
        // the same projection must not materialize a fresh archive.
        for (var replay : List.of(ReceiptOptions.restricted(List.of(shared)),
                ReceiptOptions.conditional(List.of(shared)), ReceiptOptions.copy(List.of(shared))))
            bundle = bundle.overlay(replay, b);
        var copies = bundle.stream().filter(p -> p.steps() == shared.steps()).toList();
        if (bundle.size() != 6 || copies.size() != 3 || !copies.contains(shared) ||
                copies.stream().filter(value -> value.status().conditionalPreview()).count() != 2 ||
                copies.stream().filter(p -> p.refillOptimality() == null).count() != 1 ||
                b.reservedBytes() != 0)
            throw new AssertionError("Mixed receipt exposures " + bundle.stream().map(p ->
                    p.steps() + "/" + p.status() + "/" + p.refillOptimality()).toList());
    }

    public static void main(String[] args) {
        overlap();
        var plain = share("a", 4, "b", 2).withAlternatives(List.of(make(1)));
        var cut = new PlanningBudget(0, 1, 1, () -> false, System::nanoTime);
        cut.charge(1);
        var cardinality = plain.withRefillOptimality(new GraphPlan.RefillOptimality(true, false));
        var quantities = plain.withRefillOptimality(new GraphPlan.RefillOptimality(false, true)).withLimitedAlternatives();
        for (boolean reverse : new boolean[]{false, true}) {
            var joined = RefillPublication.interrupted(reverse ? quantities : cardinality, reverse ? cardinality : quantities, cut);
            if (!joined.refillOptimality().equals(new GraphPlan.RefillOptimality(true, true)) ||
                    joined.alternatives() != plain.alternatives() || !joined.alternativesLimited() || cut.nodes() != 1)
                throw new AssertionError("metadata-only handoff lost scope-matched evidence");
        }
        relay(false, 1L << 20, true);
        relay(true, 1L << 20, false);
        relay(false, 1, false);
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
                    if (option.refillOptimality() != null || !option.status().conditionalPreview()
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
