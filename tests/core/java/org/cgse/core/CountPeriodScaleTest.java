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
        for (int d : new int[]{5, 7}) {
            interchangeable(2, d);
            interchangeable(8, d);
        }
        slope();
        rejectNondivisor();
        resumeAfterPhysicalRejection();
        cancelAndRelease();
        System.out.println("CountPeriodScaleTest passed " + cases + " blocks and credit checks");
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, stop::get, System::nanoTime);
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
            var copies = flow.counts().get("ship").gcd(flow.counts().get("pack"));
            check(copies.equals(valueOf(n / q)) && flow.counts().get("ship").divide(copies).equals(valueOf(q)),
                    "Lift changed the primitive shipping ratio");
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

    // Each part can be made in either of two lot sizes. Total raw stock
    // permits exactly one batch per part and finished unit in the block.
    private static void interchangeable(int parts, int shares) {
        var b = budget(new AtomicBoolean());
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        var target = new BalancedFlow.Material<>("T");
        target.index = 0;
        target.term(0, ONE);
        rows.add(target);
        var raw = new BalancedFlow.Material<>("R");
        raw.raw = true;
        for (int i = 0; i < parts; i++) {
            var part = new BalancedFlow.Material<>("P" + i);
            part.index = rows.size();
            part.term(0, ONE.negate());
            part.term(2 * i + 1, TWO);
            part.term(2 * i + 2, valueOf(3));
            raw.term(2 * i + 1, ONE.negate());
            raw.term(2 * i + 2, ONE.negate());
            rows.add(part);
        }
        raw.index = rows.size();
        rows.add(raw);
        int columns = 1 + 2 * parts;
        var demand = valueOf(shares);
        try (var original = new CountDualTableau(columns, b);
                var scale = new CountPeriodScale<>(rows, columns, Map.of("R", (long) shares * parts),
                        demand, Map.of(), Map.of(), List.of(), b, original)) {
            while (!scale.step()) b.charge(1);
            check(scale.found() && scale.count(0).equals(demand), "delivery " + b.diagnostics());
            for (int i = 1; i < columns; i += 2) {
                var left = scale.count(i);
                var right = scale.count(i + 1);
                check(left.signum() >= 0 && right.signum() >= 0 && left.add(right).equals(demand), "raw");
                // A prime number of shares only admits one unit per repeated block.
                check(left.equals(ZERO) || right.equals(ZERO), "No integral common block");
            }

        }
        check(b.reservedBytes() == 0, "block leak");
    }

    private static void slope() {
        // Check every admissible k, even those not dividing d. The
        // projected opening must have exactly the same lot capacity.
        for (int d = 2; d <= 48; d++) {
            var shares = valueOf(d);
            int repeat = (d & 1) == 0 ? 2 : 3;
            for (var g : List.of(ONE, valueOf(72), valueOf(Long.MAX_VALUE))) {
                for (int r = 0; r < d; r++) {
                    var b = g.multiply(shares.shiftLeft(140).add(valueOf(r)));
                    var a = CountPeriodScale.blockSlope(b, g, shares);
                    check((a != null) == (r > 0 && d - r <= repeat), "slope band");
                    if (a == null) continue;
                    for (int k = 1; k <= d / repeat; k++) {
                        var direct = b.multiply(valueOf(k)).divide(shares.multiply(g));
                        var bound = a.multiply(valueOf(k)).subtract(g).divide(g);
                        check(direct.equals(bound), "whole lot projection");
                    }
                }
            }
        }
    }

    private static void rejectNondivisor() {
        var b = budget(new AtomicBoolean());
        try (var work = projection(b)) {
            while (!work.step()) b.charge(1);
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
                var held = new LinkedHashMap<String, BigInteger>();
                stock.forEach((key, value) -> held.put(key, valueOf(value)));
                flow.gaps().forEach((key, value) -> held.merge(key, value, BigInteger::add));
                var index = new LinkedHashMap<String, GraphRecipe<String>>();
                var word = new ArrayList<PlanStep>();
                for (var rule : rules) {
                    index.put(rule.id(), rule);
                    long runs = counts.getOrDefault(rule.id(), ZERO).longValueExact();
                    if (runs > 0) word.add(new PlanStep.Batch(rule.id(), runs));
                }
                CountPeriodPipelineTest.replay(new PlanStep.Sequence(word), index, held, new LinkedHashMap<>(), new boolean[1]);
                check(held.get("B").signum() == 0 && held.get("T").equals(valueOf(48)), "Wrong primitive payment");
                if (pass == 0) {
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
                    b.charge(1);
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
