// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.CountPeriodPipelineTest.recipe;

public final class CountPeriodScaleTest {
    private static int cases;

    public static void main(String[] args) {
        // A pack creates q while shipping consumes p. Tight raw stock
        // forces p*x = q*y. In lowest terms the shortest block ships q.
        for (int p = 1; p <= 7; p++) for (int q = 2; q <= 9; q++) if (valueOf(p).gcd(valueOf(q)).equals(ONE)) {
            for (int missing = 0; missing <= 2; missing++) {
                checkScale(p, q, q * 4L, missing, false);
                checkScale(p, q, q * 1_000_003L, missing, true);
            }
        }
        rejectNondivisor();
        resumeAfterPhysicalRejection();
        cancelAndRelease();
        System.out.println("CountPeriodScaleTest passed " + cases + " blocks and credit checks");
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, stop::get, System::nanoTime, true);
    }

    private static void checkScale(int p, int q, long n, int missing, boolean reverse) {
        var pack = recipe("pack", Map.of("R", (long) q), Map.of("X", (long) q, "tag", 1L));
        var ship = recipe("ship", Map.of("X", (long) p, "B", 1L), Map.of("T", 1L));
        var rules = reverse ? List.of(ship, pack) : List.of(pack, ship);
        var stock = Map.of("R", p * n - (missing > 0 ? 1 : 0), "B", n - (missing > 1 ? 1 : 0));
        var expected = new HashMap<String, BigInteger>();
        if (missing > 0) expected.put("R", ONE);
        if (missing > 1) expected.put("B", ONE);
        var b = budget(new AtomicBoolean());
        var counts = Map.of("ship", valueOf(n), "pack", valueOf(n / q * p));
        try (var flow = new BalancedFlow<>(new GraphCompiler<>(rules), null, null, "T", n, stock, Set.of(), true, b)) {
            while (!flow.step()) {}
            check(flow.success() && flow.gaps().equals(expected) && flow.counts().equals(counts), "base counts");
            // Model a physical rejection of the initial point. Re-enter
            // through the exact same completion state used by BalanceTrial.
            check(flow.rescale(), "could not resume after completed flow");
            while (!flow.step()) {}
            check(flow.success() && !flow.rescale(), "lost or repeated proposal");
            check(flow.gaps().equals(expected) && flow.counts().equals(counts), "lifted quantities or credits");
            check(b.diagnostics().contains("block=" + q + "; repeats=" + n / q), "block " + b.diagnostics());
            cases++;
        }
        check(b.reservedBytes() == 0, "balance leak");
    }

    private static CountPeriodScale<String> projection(PlanningBudget b) {
        var target = new BalancedFlow.Material<>("T");
        target.term(0, ONE);
        var item = new BalancedFlow.Material<>("X");
        item.term(0, valueOf(-3));
        item.term(1, TWO);
        var ore = new BalancedFlow.Material<>("R");
        ore.raw = true;
        ore.term(1, TWO.negate());
        // Two shares make one block, but the request has nine shares.
        return new CountPeriodScale<>(List.of(target, item, ore), 2, Map.of("R", 27L), valueOf(9),
                Map.of(), Map.of("ship", valueOf(9), "pack", valueOf(14)), List.of(), b);
    }

    private static void rejectNondivisor() {
        var b = budget(new AtomicBoolean());
        try (var work = projection(b)) {
            while (!work.step()) b.check();
            check(!work.found(), "rounded repetitions");
        }
        check(b.reservedBytes() == 0, "failed projection leak");
    }

    // The two products have three suppliers. A primitive block and an
    // unscaled count vector can consume different amounts of the funded R
    // but must need exactly one additional B. Simulate the scheduler
    // rejecting the block, then check the other point in the original rows.
    private static void resumeAfterPhysicalRejection() {
        var ship = new LinkedHashMap<String, Long>();
        ship.put("X", 5L);
        ship.put("Y", 3L);
        ship.put("B", 1L);
        var rules = List.of(
                recipe("r0", Map.of("R", 1L), Map.of("X", 9L, "Y", 8L)),
                recipe("r1", Map.of("R", 2L), Map.of("X", 9L, "Y", 3L)),
                recipe("r2", Map.of("R", 2L), Map.of("X", 7L, "Y", 2L)),
                recipe("ship", ship, Map.of("T", 1L)));
        var stock = Map.of("R", 96L, "B", 47L);
        var b = budget(new AtomicBoolean());
        try (var flow = new BalancedFlow<>(new GraphCompiler<>(rules), null, null,
                "T", 48, stock, Set.of(), true, b)) {
            Map<String, BigInteger> first = Map.of();
            for (int pass = 0; pass < 2; pass++) {
                while (!flow.step()) {}
                check(flow.success() && flow.gaps().equals(Map.of("B", ONE)), "bad resumed credits");
                check(!first.equals(flow.counts()), "retried the rejected point");
                var counts = flow.counts();
                long x = counts.getOrDefault("r0", ZERO).longValueExact();
                long y = counts.getOrDefault("r1", ZERO).longValueExact();
                long z = counts.getOrDefault("r2", ZERO).longValueExact();
                check(x >= 0 && y >= 0 && z >= 0 && x + 2 * (y + z) <= 96 &&
                        9 * (x + y) + 7 * z >= 240 && 8 * x + 3 * y + 2 * z >= 144 &&
                        valueOf(48).equals(counts.get("ship")), "invalid unscaled firing counts");
                if (pass == 0) {
                    check(b.diagnostics().contains("repeats="), "expected early block " + b.diagnostics());
                    first = Map.copyOf(counts);
                    check(flow.rescale(), "lost suspended search");
                }
            }
            check(!flow.rescale(), "resumed twice");
        }
        check(b.reservedBytes() == 0, "resumption leak");
    }

    private static void cancelAndRelease() {
        var stop = new AtomicBoolean();
        var b = budget(stop);
        try (var work = projection(b)) {
            try {
                for (int step = 0; !work.step(); step++) {
                    if (step == 8) stop.set(true);
                    b.check();
                }
                throw new AssertionError("failed to cancel");
            } catch (CancellationException expected) {
                check(stop.get(), "unexpected cancellation");
            }
        }
        check(b.reservedBytes() == 0, "cancel leak");
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
}
