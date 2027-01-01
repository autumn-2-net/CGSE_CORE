// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** Cheap row/key supports are suggestions. Verify all debits, including off-support options. */
public final class CapturedActivePriceTest {
    private static Candidate<String> offer(String key, int price) {
        return new Candidate<>(new Amount<>(key, price), null, false);
    }

    private static CapturedCatalog.Entry<String> entry(String output, List<Input<String>> rows) {
        return new CapturedCatalog.Entry<>(output, output,
                new CapturedRecipe<>(rows, List.of(new Amount<>(output, 1)), false, false));
    }

    private static String raw(int k) { return "raw" + k; }

    // Each of six rows can use either adjacent key at one normalized copy,
    // or a non-proportional premium offer. A hidden split exhausts all six
    // keys. Removing one item from each of h keys removes h whole copies.
    // Buying fewer than h items cannot restore the necessary capacity.
    private static void ring(int h, boolean reverse, boolean separate, boolean stacked, GraphMode mode) {
        int runs = 113;
        var stock = new LinkedHashMap<String, Long>();
        var sources = new ArrayList<CapturedCatalog.Entry<String>>();
        var input = new ArrayList<Input<String>>();
        for (int i = 0; i < 6; i++) {
            int a = i, b = (i + 1) % 6, c = (i + 2) % 6;
            // Alternating mixed stacks and indivisible pairs use the same
            // whole debit in different ways. A premium is not a multiple.
            boolean mixed = stacked && (i & 1) != 0;
            int scale = stacked ? 2 : 1;
            int unit = mixed ? scale : 1;
            int copies = mixed ? 3 : 1;
            var options = new ArrayList<>(List.of(offer(raw(c), unit * (c + 2) + 3),
                    offer(raw(a), unit * (a + 2)), offer(raw(b), unit * (b + 2))));
            if (reverse) Collections.reverse(options);
            var row = mixed ? new Input<>(copies, options, InputMode.MIXED)
                    : new Input<>(scale, options, InputMode.INDIVISIBLE);
            long left = 9L * i + 7;
            stock.merge(raw(a), left * scale * (a + 2), Long::sum);
            stock.merge(raw(b), (runs * copies - left) * scale * (b + 2), Long::sum);
            if (separate) {
                sources.add(entry("p" + i, List.of(row)));
                input.add(new Input<>(1, List.of(offer("p" + i, 1))));
            } else input.add(row);
        }
        for (int i = 0; i < h; i++) stock.merge(raw(i * 3), -1L, Long::sum);
        if (reverse) Collections.reverse(input);
        sources.add(entry("T", input));
        if (reverse) Collections.reverse(sources);
        solve(sources, stock, runs, h, mode);
    }

    private static void solve(List<CapturedCatalog.Entry<String>> sources, Map<String, Long> stock,
                              int runs, int gap, GraphMode mode) {
        var catalog = new CapturedCatalog<>(sources);
        var b = new PlanningBudget(0, 250_000, 250_000, 8192, 8L << 20, () -> false, System::nanoTime);
        try (var work = catalog.begin("T", runs, stock, false, true, b).graphMode(mode).conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            long actual = plan.missingExact().values().stream().mapToLong(BigInteger::longValueExact).sum();
            if (actual != gap || plan.status().executable() != (gap == 0))
                throw new AssertionError(mode + " expected " + gap + " got " + plan.missingExact());
            var funded = plan.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            if (mode == GraphMode.FULL && gap > 0) {
                var proof = work.certificate(1_000_000, 16L << 20);
                var replay = CapturedProof.verify(proof, 1_000_000, 16L << 20);
                if (!replay.checked().contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE) ||
                        !replay.checked().contains(CapturedProof.Claim.REFILL_PARETO)) throw new AssertionError(replay);
            } else if (work.latest() != null && work.latest().status().originalInfeasible()) throw new AssertionError(mode);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Unreleased " + b.reservedBytes());
    }

    private static void premiumOnly() {
        // The first two rows both prefer A, but R1(B), R2(A), R3(C) fits.
        var rows = List.of(new Input<>(1, List.of(offer("A", 1), offer("B", 2), offer("C", 3))),
                new Input<>(1, List.of(offer("A", 1), offer("B", 3), offer("C", 10))),
                new Input<>(1, List.of(offer("C", 1), offer("B", 1), offer("A", 9))));
        solve(List.of(entry("T", rows)), Map.of("A", 1L, "B", 2L, "C", 1L), 1, 0, GraphMode.FULL);
    }

    public static void main(String[] args) {
        premiumOnly();
        for (var mode : GraphMode.values()) for (boolean reversed : List.of(false, true))
            for (boolean separate : List.of(false, true)) for (int gap = 0; gap <= 2; gap++)
                for (boolean stacked : List.of(false, true)) ring(gap, reversed, separate, stacked, mode);
    }
}
