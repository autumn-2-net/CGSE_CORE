// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** A whole assignment exists even though the priced stocks have spare units. */
public final class CapturedStockSlackTest {
    private static final int[][] PRICES = {
            { 3, 27, 5, 35, 2, 59, 0, 16, 1, 48, 4, 33 },
            { 3, 127, 1, 208, 5, 149, 4, 143, 2, 227 },
            { 3, 212, 2, 333, 0, 72, 5, 198, 1, 288, 4, 238 },
            { 2, 113, 3, 56, 0, 20, 4, 67, 5, 55 },
            { 0, 45, 4, 121, 2, 187, 5, 121, 3, 99 }
    };

    private static void run(boolean sameUnit, int removed) {
        var inputs = new ArrayList<Input<Integer>>();
        for (int[] row : PRICES) {
            var options = new ArrayList<Candidate<Integer>>();
            for (int i = 0; i < row.length; i += 2)
                options.add(new Candidate<>(new Amount<>(row[i], row[i + 1]), null, false));
            inputs.add(new Input<>(1, options, InputMode.INDIVISIBLE));
        }
        var source = new CapturedRecipe<>(inputs, List.of(new Amount<>(6, 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("R", "R", source)));
        long[] stock = { 1264, 2620, 935, 540, 6083, 4455 };
        if (removed > 0) stock[4]--;
        if (removed > 1) stock[2]--;
        var initial = new LinkedHashMap<Integer, Long>();
        for (int i = 0; i < stock.length; i++) initial.put(i, stock[i]);

        var b = new PlanningBudget(0, 250_000, 250_000, 8192, 128L << 20, () -> false, System::nanoTime)
                .unitCompatibility((a, z) -> sameUnit || Objects.equals(a, z));
        try (var work = catalog.begin(6, 31, initial, false, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
            while (!work.step()) {}
            var p = work.result().plan();
            var bill = p.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add);
            // Production still fits after removing one. With two removed,
            // adding one back is a feasible upper bound, not a lower bound.
            if (!PlanRetention.usable(p) || p.status().executable() != (bill.signum() == 0)
                    || bill.intValueExact() > Math.max(0, removed - 1))
                throw new AssertionError(p.status() + " " + p.missingExact());
            PlanVerifier.verify(p.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
            var proof = work.certificate(1_000_000, 64L << 20);
            var target = new CapturedProof.Target(proof.snapshot(), proof.request(), GraphMode.FULL);
            var replay = CapturedProof.verifyAgainst(proof, target, 1_000_000, 64L << 20);
            if (!replay.anchored() || replay.coverage() != VERIFIED ||
                    (p.status().executable() ? replay.execution() : replay.conditional()) != VERIFIED ||
                    (p.status().executable() && replay.checked().contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE)))
                throw new AssertionError(replay);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("memory " + b.reservedBytes());
    }

    public static void main(String[] args) {
        for (int removed = 0; removed <= 1; removed++) {
            run(true, removed);
            run(false, removed);
        }
        run(true, 2);
    }
}
