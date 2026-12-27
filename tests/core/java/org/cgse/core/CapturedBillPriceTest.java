// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedProof.Claim.*;

/** Independently replay every published price and count cut, including
 * partial receipts. A legal, more expensive word cannot prove its own bill. */
public final class CapturedBillPriceTest {
    private static final int TARGET = 0, RAW = 1, ONE = 2, TWO = 3, LINE = 4;
    private static final long COUNT = 201, SPACE = 16L << 20, REPLAY = 1_000_000;
    private final List<CapturedCatalog.Entry<Integer>> rules = new ArrayList<>();
    private final Map<String, GraphRecipe<Integer>> used = new LinkedHashMap<>();
    private final List<PlanStep> word = new ArrayList<>();

    private void add(String id, int input, int debit, long runs, int... products) {
        var in = new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>(input, debit), null, false)));
        var out = new ArrayList<CapturedRecipe.Amount<Integer>>();
        var credit = new LinkedHashMap<Integer, Long>();
        for (int key : products) {
            out.add(new CapturedRecipe.Amount<>(key, 1));
            credit.put(key, 1L);
        }
        rules.add(new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(List.of(in), out, false, false)));
        if (runs <= 0) return;
        used.put(id + "#0", new GraphRecipe<>(id + "#0", id, List.of(
                new GraphRecipe.Slot<>(input, debit, 0)), credit));
        word.add(PlanStep.batch(id + "#0", BigInteger.valueOf(runs)));
    }

    private void check(boolean alternate, boolean overpay, boolean reverse) {
        var initial = new LinkedHashMap<Integer, Long>();
        var stock = new LinkedHashMap<Integer, Long>();
        int end = LINE + 64;
        long least;
        if (alternate) {
            // Each spare unit buys one output. Manufacturing a spare costs
            // more than direct production. The paid minimum is COUNT - spares.
            long spares = COUNT / 2;
            add("mint", RAW, 3, 0, LINE);
            initial.put(LINE, spares);
            stock.put(LINE, spares);
            for (int i = LINE; i < end; i++) add("link" + i, i, 1, spares, i + 1);
            add("rich", end, 1, spares, TARGET, ONE);
            add("direct", RAW, 1, COUNT - spares, TARGET);
            least = COUNT - spares;
        } else {
            // Even an arbitrary mixture needs at least one raw unit per goal.
            add("cheap", RAW, 1, overpay ? 0 : COUNT, ONE, LINE);
            add("parallel", RAW, overpay ? 2 : 1, overpay ? COUNT : 0, LINE, TWO);
            for (int i = LINE; i < end; i++) add("link" + i, i, 1, COUNT, i + 1);
            add("goal", end, 1, COUNT, TARGET);
            least = COUNT;
        }
        if (reverse) Collections.reverse(rules);
        stock.put(RAW, least - 1);
        initial.put(RAW, overpay ? 2 * least : least);
        var bill = Map.of(RAW, initial.get(RAW) - stock.get(RAW));
        var order = new CapturedBounds.Order<>(TARGET, COUNT, stock, Set.of(), Map.of(), false);
        var plan = new GraphPlan<>(TARGET, COUNT, false, new PlanStep.Sequence(word), used, initial,
                Map.of(), bill, GraphPlan.Result.MISSING_INPUT, 0, 0);
        var coverage = new CapturedCatalog.Coverage(1, rules.stream().map(r ->
                new CapturedCatalog.DomainCoverage(r.id(), BigInteger.ONE, BigInteger.ONE, List.of(), true)).toList(), true);
        var answer = new CapturedCatalog.Result<>(plan, coverage);
        var anchor = CapturedProof.capture(rules, true, TARGET, COUNT, stock, Set.of(), Map.of(),
                false, false, GraphMode.FULL, null, CapturedBounds.Facts.empty(), REPLAY, SPACE);
        var target = new CapturedProof.Target(anchor.snapshot(), anchor.request(), GraphMode.FULL);
        var budget = new PlanningBudget(0, 32_768, SPACE, () -> false, System::nanoTime);
        var previous = CapturedBounds.Facts.<Integer>empty();
        try (var work = new CapturedCertification<>(rules, order, plan, budget)) {
            boolean done;
            do {
                done = work.step();
                var paid = work.paid();
                if (paid == previous) continue;
                var proof = CapturedProof.capture(rules, true, TARGET, COUNT, stock, Set.of(), Map.of(),
                        false, false, GraphMode.FULL, answer, paid, REPLAY, SPACE);
                var result = CapturedProof.verifyAgainst(proof, target, REPLAY, SPACE);
                if (!result.anchored() || result.conditional() != CountProof.Verdict.VERIFIED ||
                        result.evidence() != CountProof.Verdict.VERIFIED || !result.checked().equals(paid.claims()) ||
                        !paid.claims().containsAll(previous.claims()) || overpay && paid.has(REFILL_PARETO))
                    throw new AssertionError("Invalid invoice evidence " + result);
                previous = paid;
            } while (!done);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked proof workspace");
        if (!overpay && !previous.claims().containsAll(Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO)))
            throw new AssertionError("Unproved invoice " + previous.claims());
    }

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            new CapturedBillPriceTest().check(false, false, reverse);
            new CapturedBillPriceTest().check(false, true, reverse);
            new CapturedBillPriceTest().check(true, false, reverse);
        }
    }
}
