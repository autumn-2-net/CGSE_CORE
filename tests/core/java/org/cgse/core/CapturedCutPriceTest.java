// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** All slots have alternatives. Neither the cheapest column nor the cheapest
 * row reveals the common basis on which the chosen debits balance exactly. */
public final class CapturedCutPriceTest {
    private static final int[][] PRICES = {
            { 3, 20, 4, 19, 2, 12, 1, 24, 0, 34 },
            { 0, 16, 2, 13, 5, 6, 4, 15, 3, 12 },
            { 4, 28, 5, 26, 1, 37, 2, 18, 3, 30, 0, 48 },
            { 4, 22, 3, 20, 0, 28, 5, 12, 1, 24 },
            { 2, 22, 5, 18, 0, 42 },
            { 4, 8, 5, 6, 3, 10, 1, 18, 2, 6 },
            { 0, 28, 5, 9, 1, 18 },
            { 4, 16, 2, 12, 3, 23 }
    };

    // Independent constructive upper bound and lower bound in whole units.
    // Never send these counts, weights or raw scales to the planner.
    private static void oracle(long[] stock, int shortage) {
        int[] scale = { 7, 6, 3, 5, 4, 3 };
        int[] weights = { 4, 2, 6, 4, 6, 2, 3, 4 };
        int[][] amounts = {
                { 0, 159, 234, 7, 0, 0 }, { 0, 0, 0, 0, 0, 400 },
                { 0, 0, 227, 173, 0, 0 }, { 124, 72, 0, 137, 0, 67 },
                { 56, 0, 0, 0, 0, 344 }, { 0, 0, 43, 226, 48, 83 },
                { 0, 97, 0, 0, 0, 303 }, { 0, 0, 145, 0, 255, 0 }
        };
        long[] spent = new long[stock.length];
        long lower = 0;
        for (int i = 0; i < PRICES.length; i++) {
            int count = 0;
            int[] row = PRICES[i];
            for (int j = 0; j < row.length; j += 2) {
                int key = row[j], price = row[j + 1];
                if (price < scale[key] * weights[i]) throw new AssertionError("lower bound");
                count += amounts[i][key];
                spent[key] += (long) amounts[i][key] * price;
            }
            if (count != 400) throw new AssertionError("slot");
            lower += (long) weights[i] * count;
        }
        long upper = 0;
        for (int i = 0; i < stock.length; i++) {
            upper += Math.max(0, spent[i] - stock[i]);
            lower -= stock[i] / scale[i];
        }
        if (lower != shortage || upper != shortage) throw new AssertionError("witness");
    }

    private static void run(int shortage, boolean items) {
        var inputs = new ArrayList<Input<Integer>>();
        for (var row : PRICES) {
            var choices = new ArrayList<Candidate<Integer>>();
            for (int j = 0; j < row.length; j += 2) choices.add(new Candidate<>(new Amount<>(row[j], row[j + 1]), null, false));
            inputs.add(new Input<>(1, choices, InputMode.INDIVISIBLE));
        }
        var source = new CapturedRecipe<>(inputs, List.of(new Amount<>(6, 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("R", "R", source)));
        long[] stock = { 5824, 7290, 8892, 10330, 4464, 12621 };
        if (shortage >= 1) stock[2]--;
        if (shortage >= 2) stock[4]--;
        oracle(stock, shortage);
        var initial = new LinkedHashMap<Integer, Long>();
        for (int i = 0; i < stock.length; i++) initial.put(i, stock[i]);
        var b = new PlanningBudget(0, 250_000, 250_000, 8192, 128L << 20, () -> false, System::nanoTime)
                .unitCompatibility((a, z) -> items || Objects.equals(a, z));
        b.enableAlgorithmMetrics();
        try (var work = catalog.begin(6, 400, initial, false, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
            while (!work.step()) {}
            var p = work.result().plan();
            var bill = p.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add);
            if (!PlanRetention.usable(p) || p.status().executable() != (shortage == 0) || bill.intValueExact() != shortage)
                throw new AssertionError(p.status() + " " + p.missingExact());
            PlanVerifier.verify(p.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
            var proof = work.certificate(1_000_000, 64L << 20);
            var target = new CapturedProof.Target(proof.snapshot(), proof.request(), GraphMode.FULL);
            var replay = CapturedProof.verifyAgainst(proof, target, 1_000_000, 64L << 20);
            if (!replay.anchored() || replay.coverage() != VERIFIED) throw new AssertionError(replay);
            if (shortage == 0) {
                if (replay.execution() != VERIFIED || replay.checked().contains(ORIGINAL_INFEASIBLE))
                    throw new AssertionError(replay);
            } else if (replay.evidence() != VERIFIED || replay.conditional() != VERIFIED ||
                    !replay.checked().containsAll(Set.of(ORIGINAL_INFEASIBLE, REFILL_PARETO))) {
                throw new AssertionError(replay);
            } else {
                var prices = b.algorithmMetrics().algorithms().get("capture.word_price");
                if (prices == null || !prices.events().keySet().containsAll(Set.of(
                        AlgorithmEvent.CANDIDATE, AlgorithmEvent.CONSTRAINT, AlgorithmEvent.PROOF)))
                    throw new AssertionError("missing verified word price " + prices);
                var e = proof.evidence();
                // A positive delivery price unsupported by any input must
                // not inherit the checked claim from the original receipt.
                var fake = new CapturedProof.Valuation(Map.of(), BigInteger.ONE);
                var evidence = new CapturedProof.Evidence(e.mode(), e.conditional(), e.bill(),
                        e.claims(), List.of(fake), e.projections(), e.envelopes());
                var changed = new CapturedProof.Certificate(proof.snapshot(), proof.request(),
                        proof.coverage(), proof.witness(), evidence);
                if (CapturedProof.verifyAgainst(changed, target, 1_000_000, 64L << 20).evidence() == VERIFIED)
                    throw new AssertionError("forged price");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
    }

    public static void main(String[] args) {
        for (int n = 0; n <= 2; n++) {
            run(n, true);
            run(n, false);
        }
    }
}
