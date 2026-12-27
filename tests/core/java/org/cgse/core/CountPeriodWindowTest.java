// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.CountPeriodPipelineTest.recipe;

public final class CountPeriodWindowTest {
    private static int checked;

    public static void main(String[] args) {
        var recipes = List.of(
                recipe("open", Map.of("A", 2L, "fuel", 1L), Map.of("B", 2L, "A", 1L)),
                recipe("return", Map.of("B", 1L), Map.of("A", 1L)),
                recipe("ship", Map.of("B", 1L, "A", 1L), Map.of("A", 1L, "T", 1L)));
        for (var a : recipes) for (var b : recipes) for (var c : recipes) {
            if (a == b || a == c || b == c) continue;
            var perm = List.of(a, b, c);
            for (long n : new long[]{2, 3, 11, 127}) {
                var stock = Map.of("A", 2L, "fuel", n);
                var p = period(perm, valueOf(n), stock, Set.of());
                check(p != null, "lost a crossing period");
                CountPeriodBoundaryTest.replay(p, perm, stock,
                        Map.of("open", valueOf(n), "return", valueOf(n), "ship", valueOf(n)));
                check(period(perm, valueOf(n), Map.of("A", 2L, "fuel", n - 1), Set.of()) == null, "unpaid last turn");
                check(period(perm, valueOf(n), Map.of("A", 1L, "fuel", n), Set.of()) == null, "borrowed startup");
            }
        }
        BigInteger huge = ONE.shiftLeft(100).add(ONE);
        var word = period(recipes, huge, Map.of("A", 2L), Set.of("fuel"));
        check(word != null && CountPeriodBoundaryTest.exactCounts(word, ONE).equals(
                Map.of("open", huge, "return", huge, "ship", huge)), "wide external");
        // The proposal's bounded arithmetic is optional. Overflow must
        // decline it before any placement, never wrap a negative stock.
        check(period(recipes, TWO, Map.of("A", Long.MAX_VALUE, "fuel", 2L), Set.of()) == null, "overflow");
        budgetChecks(recipes);
        disputedStock();
        primitiveWord();
        tiledTail();
        recovery();
        delayedEnablers();
        contestedOpenings();
        coupledSpans();
        paidOpening();
        competingReturns();
        suffixReceipts();
        fuzz();
        System.out.println("CountPeriodWindowTest passed " + checked + " checks");
    }

    // Each call first verifies the hand-written firing word, then hides
    // its order and asks for the same counts under shuffled registration.
    private static void delayedEnablers() {
        // Both H and C draw from A. One route to replenish A takes
        // three H plus B, the other passes through C, F and G.
        // Individual firings can unlock a competitor several steps later.
        block(List.of(
                recipe("a", Map.of("D", 1L), Map.of("E", 1L)),
                recipe("b", Map.of("A", 1L), Map.of("C", 3L, "D", 1L)),
                recipe("c", Map.of("F", 1L), Map.of("G", 1L)),
                recipe("d", Map.of("H", 3L, "B", 1L), Map.of("A", 2L)),
                recipe("e", Map.of("G", 1L), Map.of("A", 1L)),
                recipe("f", Map.of("C", 1L), Map.of("K", 1L, "B", 1L)),
                recipe("g", Map.of("K", 1L, "E", 1L), Map.of("K", 2L, "C", 1L)),
                recipe("h", Map.of("C", 1L), Map.of("F", 1L)),
                recipe("i", Map.of("A", 1L), Map.of("H", 1L))),
                Map.of("A", 10L, "B", 1L, "C", 1L), 9, 8, 7, 8, 2, 4, 8, 3, 1, 0, 5, 5, 6, 7);

        // A and E both have competing consumers. Recycling four B is
        // necessary before the last draw on E in the poorer second turn.
        block(List.of(
                recipe("a", Map.of("A", 1L), Map.of("B", 1L)),
                recipe("b", Map.of("C", 1L, "A", 1L), Map.of("D", 1L, "B", 1L)),
                recipe("c", Map.of("B", 4L), Map.of("E", 1L)),
                recipe("d", Map.of("E", 1L), Map.of("C", 2L)),
                recipe("e", Map.of("D", 1L), Map.of("F", 1L)),
                recipe("f", Map.of("E", 1L, "G", 1L), Map.of("B", 1L, "A", 1L)),
                recipe("g", Map.of("F", 1L), Map.of("G", 2L, "A", 1L))),
                Map.of("E", 4L, "A", 1L), 2, 3, 1, 4, 6, 0, 5, 1, 2, 5);

        // Paying either direct conversion at the start blocks the other
        // withdrawals. The five-D batch and the single-D branch must be
        // interleaved so the shared stock is restored before conversion.
        block(List.of(
                recipe("a", Map.of("B", 3L), Map.of("A", 1L)),
                recipe("b", Map.of("A", 1L, "B", 1L), Map.of("E", 1L)),
                recipe("c", Map.of("C", 1L), Map.of("F", 1L)),
                recipe("d", Map.of("D", 1L), Map.of("G", 1L)),
                recipe("e", Map.of("H", 1L, "A", 2L), Map.of("D", 1L)),
                recipe("f", Map.of("D", 5L), Map.of("A", 2L)),
                recipe("g", Map.of("A", 2L), Map.of("B", 3L)),
                recipe("h", Map.of("A", 1L, "B", 2L), Map.of("C", 1L)),
                recipe("i", Map.of("E", 1L), Map.of("H", 1L)),
                recipe("j", Map.of("G", 1L), Map.of("A", 3L, "C", 1L)),
                recipe("k", Map.of("F", 1L), Map.of("D", 5L))),
                Map.of("A", 2L, "B", 3L), 1, 7, 2, 10, 5, 1, 8, 4, 3, 9, 6, 0);
    }

    // Both refine and recycle can spend the four initial coolant units.
    // Taking refine first prevents every other transition from starting.
    // A legal turn is recycle, press, refine, recover, press x3.
    private static void disputedStock() {
        var rules = List.of(
                recipe("refine", Map.of("coolant", 4L), Map.of("plate", 3L, "wire", 4L)),
                recipe("press", Map.of("plate", 1L, "wire", 1L, "coolant", 4L), Map.of("plate", 4L, "coolant", 4L)),
                recipe("recycle", Map.of("wire", 3L, "coolant", 1L), Map.of("plate", 7L, "coolant", 4L)),
                recipe("recover", Map.of("plate", 4L), Map.of("coolant", 1L)));
        var expected = Map.of("refine", TWO, "press", valueOf(8), "recycle", TWO, "recover", TWO);
        var counts = rules.stream().map(r -> expected.get(r.id())).toArray(BigInteger[]::new);
        for (long coolant : new long[]{0, 4}) {
            var b = budget(new AtomicBoolean());
            var stock = Map.of("wire", 7L, "coolant", coolant);
            try (var model = CountScheduleInput.fixed(rules, Map.of(), stock, Set.of(), b);
                 var work = CountPeriodWindow.create(model, counts, 13, 8192, ONE, b)) {
                check(work != null, "fork admission");
                while (!work.step()) b.check();
                if (coolant == 0) check(work.result() == null, "borrowed from a future return");
                else {
                    check(work.result() != null, "failed to recover the disputed coolant");
                    CountPeriodBoundaryTest.replay(work.result(), rules, stock, expected);
                }
            }
            check(b.reservedBytes() == 0, "journal leak");
        }
    }

    // Reduced from shuffled, physically executed orders. Only counts
    // and ports are passed to the window. The original order is used by
    // the independent inventory replay and does not influence placement.
    // The vector (2,2,1,3,1) has no common repeat. One paid word is
    // a,b,e,b,d,d,a,c,d. In particular c cannot start on the initial D.
    // A single turn cannot fund the refund. A two-turn bulk would also
    // require a three-turn suffix. That suffix alone can tile all fifteen.
    private static void tiledTail() {
        var rules = List.of(
                recipe("deposit", Map.of("R", 1L), Map.of("X", 1L, "Y", 2L)),
                recipe("convert", Map.of("X", 1L, "Y", 1L), Map.of("Z", 1L)),
                recipe("refund", Map.of("Z", 2L), Map.of("X", 2L, "F", 1L)),
                recipe("ship", Map.of("F", 1L, "X", 1L), Map.of("T", 1L)));
        var stock = Map.of("R", 15L);
        var n = valueOf(15);
        var amounts = new BigInteger[]{n, n.multiply(TWO), n, n};
        var b = new PlanningBudget(0, 1600, 1600, 8192, 1L << 20, () -> false, System::nanoTime, true);
        try (var model = CountScheduleInput.fixed(rules, Map.of("T", n), stock, Set.of(), b);
             var work = CountSchedule.forFlow(model, amounts, b, false)) {
            while (!work.step()) b.check();
            check(work.result() == CountSchedule.Result.WITNESS, "unfunded first turn");
            check(work.witness() instanceof PlanStep.Repeat w && w.times() == 5, "expected a single three-turn tile");
            CountPeriodBoundaryTest.replay(work.witness(), rules, stock,
                    Map.of("deposit", n, "convert", n.multiply(TWO), "refund", n, "ship", n));
        }
        check(b.reservedBytes() == 0, "tiled tail leak");
    }

    private static void primitiveWord() {
        var rules = new ArrayList<>(List.of(
                recipe("a", Map.of("A", 2L, "C", 4L, "D", 2L, "E", 3L), Map.of("T", 2L, "C", 1L)),
                recipe("b", Map.of("B", 2L, "D", 3L, "E", 4L), Map.of("B", 1L, "C", 2L)),
                recipe("c", Map.of("D", 13L, "E", 2L), Map.of("T", 1L, "D", 12L)),
                recipe("d", Map.of("B", 1L, "C", 3L, "D", 2L), Map.of("A", 2L, "C", 3L, "E", 4L)),
                recipe("e", Map.of("B", 1L), Map.of("B", 4L, "C", 2L, "D", 15L))));
        var stock = Map.of("A", 2L, "B", 2L, "C", 4L, "D", 12L, "E", 11L);
        var expected = Map.of("a", TWO, "b", TWO, "c", ONE, "d", valueOf(3), "e", ONE);
        var random = new Random(418533);
        for (int i = 0; i < 24; i++) {
            var amounts = rules.stream().map(r -> expected.get(r.id())).toArray(BigInteger[]::new);
            var b = budget(new AtomicBoolean());
            try (var model = CountScheduleInput.fixed(rules, Map.of("T", valueOf(5)), stock, Set.of(), b);
                 var work = CountSchedule.forFlow(model, amounts, b, false)) {
                while (!work.step()) b.check();
                check(work.result() == CountSchedule.Result.WITNESS, "lost the primitive word");
                CountPeriodBoundaryTest.replay(work.witness(), rules, stock, expected);
                check(b.searchWork() <= 512, "repeated ordering effort " + b.searchWork());
            }
            check(b.reservedBytes() == 0, "primitive word leak");
            Collections.shuffle(rules, random);
        }
        // An extra returned catalyst cannot start from zero. The probe must
        // leave the full search in charge of the remaining alternatives.
        var competing = List.of(
                recipe("left", Map.of("A", 1L), Map.of("B", 1L)),
                recipe("undoLeft", Map.of("B", 1L), Map.of("A", 1L)),
                recipe("right", Map.of("A", 1L), Map.of("C", 1L)),
                recipe("undoRight", Map.of("C", 1L), Map.of("A", 1L)),
                recipe("tool", Map.of("K", 1L), Map.of("K", 1L)));
        var counts = new BigInteger[]{ONE, ONE, ONE, ONE, ONE};
        var b = budget(new AtomicBoolean());
        try (var model = CountScheduleInput.fixed(competing, Map.of(), Map.of("A", 1L), Set.of(), b);
             var probe = new CountPeriodSchedule<>(model, counts, b)) {
            check(probe.probeWindow(ONE), "primitive probe was skipped");
            while (!probe.step()) b.check();
            check(probe.witness() == null && b.diagnostics().contains("blocked_endpoint"),
                    "did not detect absent starter " + b.diagnostics());
        }
        check(b.reservedBytes() == 0, "endpoint leak");
    }

    private static void recovery() {
        // Paying from both ends can strand the two return loops.
        // A suffix-led ordering recovers the full 13-firing period.
        block(List.of(
                recipe("press", Map.of("A", 3L, "C", 2L, "D", 4L), Map.of("B", 1L, "C", 1L)),
                recipe("cast", Map.of("C", 1L, "D", 4L), Map.of("A", 1L)),
                recipe("grow", Map.of("B", 3L, "C", 2L), Map.of("A", 4L, "B", 4L)),
                recipe("return", Map.of("A", 5L, "C", 1L), Map.of("C", 3L)),
                recipe("split", Map.of("B", 2L, "C", 1L), Map.of("C", 2L, "D", 1L))),
                Map.of("A", 39L, "B", 2L, "C", 5L, "D", 40L), 3,
                0, 3, 3, 0, 2, 3, 4, 2, 4, 1, 0, 2, 4);
        // A prefix can consume the only unit needed by the exchange.
        // A repeat of this trap requires a different consumer first.
        block(List.of(
                recipe("grow", Map.of("A", 1L), Map.of("A", 2L)),
                recipe("use", Map.of("B", 1L, "C", 1L), Map.of("B", 2L)),
                recipe("exchange", Map.of("A", 1L, "C", 1L), Map.of("B", 1L, "C", 2L)),
                recipe("prime", Map.of("B", 1L), Map.of("A", 2L))),
                Map.of("B", 1L, "C", 1L), 2, 3, 2, 0, 1);
        // Reverse scheduling must still leave four W available to
        // press. Its net cost is only one W.
        block(List.of(
                recipe("press", Map.of("Y", 1L, "W", 4L), Map.of("W", 3L)),
                recipe("tap", Map.of("W", 1L), Map.of("Y", 1L)),
                recipe("feed", Map.of("A", 2L), Map.of("A", 1L, "Y", 1L)),
                recipe("mix", Map.of("A", 1L), Map.of("Z", 1L)),
                recipe("hold", Map.of("Z", 1L, "W", 3L), Map.of("W", 3L)),
                recipe("open", Map.of("A", 1L, "Z", 1L), Map.of("Z", 1L, "W", 2L))),
                Map.of("A", 6L, "Z", 1L, "W", 2L), 2, 2, 5, 4, 0, 3, 1);
        // Exchanging the last two independent firings on the same
        // boundary can waste the rewind before the feed fork.
        block(List.of(
                recipe("pour", Map.of("A", 1L), Map.of("B", 1L)),
                recipe("refine", Map.of("A", 1L), Map.of("C", 1L)),
                recipe("prime", Map.of("C", 1L, "A", 1L), Map.of("D", 1L)),
                recipe("drain", Map.of("B", 2L), Map.of("E", 1L)),
                recipe("feed", Map.of("D", 1L, "E", 2L), Map.of("D", 1L, "A", 1L, "B", 2L)),
                recipe("convert", Map.of("B", 1L), Map.of("E", 1L))),
                Map.of("B", 2L, "A", 2L), 1, 5, 5, 1, 2, 4, 0, 3);
        // Similar-looking swaps involving repeated steps still have
        // useful interleavings. The second charge needs the return.
        block(List.of(
                recipe("charge", Map.of("A", 1L, "C", 2L), Map.of("A", 1L, "B", 1L, "C", 1L)),
                recipe("return", Map.of("B", 2L, "C", 3L), Map.of("C", 5L)),
                recipe("start", Map.of("A", 1L), Map.of("B", 1L)),
                recipe("finish", Map.of("C", 4L), Map.of("A", 1L))),
                Map.of("A", 2L, "C", 4L), 1, 2, 0, 1, 0, 3);
        // Many local permutations cannot escape the same dead end.
        block(List.of(
                recipe("charge", Map.of("B", 1L), Map.of("A", 1L, "C", 1L)),
                recipe("regen", Map.of("B", 1L, "C", 1L), Map.of("A", 1L, "B", 2L)),
                recipe("split", Map.of("A", 2L), Map.of("A", 1L, "C", 1L)),
                recipe("recover", Map.of("A", 1L, "C", 2L), Map.of("A", 2L, "C", 1L))),
                Map.of("A", 2L, "B", 1L, "C", 3L), 1, 2, 1, 3, 0, 1, 3, 2);
    }

    private static void contestedOpenings() {
        // If the last two actions compete for B, it is useful to
        // commit disputed firings from the beginning instead.
        block(List.of(
                recipe("tap", Map.of("A", 2L, "B", 1L), Map.of("A", 2L, "C", 1L)),
                recipe("feed", Map.of("A", 1L, "C", 1L), Map.of("A", 1L, "B", 1L)),
                recipe("pack", Map.of("B", 3L), Map.of("A", 1L)),
                recipe("mix", Map.of("A", 2L, "B", 1L, "C", 1L), Map.of("B", 4L))),
                Map.of("A", 5L, "B", 1L, "C", 4L), 4, 0, 1, 3, 2);
        // Acting on the four ready inputs independently can strand the
        // initial charge. Reclaiming heat costs one unit of C, which
        // cannot be restored without a charge.
        var rules = List.of(
                recipe("turn", Map.of("A", 1L, "B", 1L, "H", 2L), Map.of("B", 2L, "H", 2L)),
                recipe("charge", Map.of("A", 2L, "B", 3L, "C", 2L, "H", 28L),
                        Map.of("A", 3L, "B", 2L, "C", 3L, "H", 25L)),
                recipe("feed", Map.of("H", 1L), Map.of("A", 2L)),
                recipe("reclaim", Map.of("C", 2L), Map.of("C", 1L, "H", 5L)));
        block(rules, Map.of("A", 2L, "B", 3L, "C", 2L, "H", 28L), 1, 1, 3, 2, 0, 1, 0, 3, 1, 0, 1);
        var stock = Map.of("A", 2L, "B", 3L, "C", 2L, "H", 27L);
        var b = budget(new AtomicBoolean());
        try (var model = CountScheduleInput.fixed(rules, Map.of(), stock, Set.of(), b);
             var work = CountPeriodWindow.create(model, new BigInteger[]{valueOf(3), valueOf(4), ONE, TWO},
                     20, 8192, ONE, b)) {
            check(work != null, "credit guard admission");
            while (!work.step()) b.check();
            check(work.result() == null, "reclamation cannot fund its own startup stock");
        }
        check(b.reservedBytes() == 0, "opening leak");
    }

    // Finishing one tier at a time can spend the G needed to
    // release D. The independent word below pays both startup costs.
    private static void competingReturns() {
        blockWithin(512, List.of(
                recipe("open", Map.of("E", 2L), Map.of("A", 1L, "F", 1L, "G", 7L)),
                recipe("recover", Map.of("A", 3L, "D", 1L), Map.of("E", 1L)),
                recipe("use", Map.of("D", 1L, "F", 1L, "G", 1L), Map.of("A", 1L)),
                recipe("ship", Map.of("E", 2L, "G", 1L), Map.of("A", 1L, "D", 4L, "E", 2L, "T", 1L))),
                Map.of("E", 2L, "G", 42L, "F", 35L, "A", 1L), 7,
                3, 2, 3, 2, 1, 0, 1, 2, 3, 3, 2, 1, 2, 3, 3, 1, 2, 3);
    }

    // With both end sweeps stuck, committing the two-output suffix
    // first can take a receipt needed by the prefix. The order below
    // pays all five turns and stays out of the search input.
    private static void suffixReceipts() {
        // Both sources of B also compete for A. Reading the schedule
        // backwards, a locally affordable last receipt can prevent the
        // remaining source of C from fitting at the same boundary.
        block(List.of(
                recipe("a", Map.of("A", 2L), Map.of("B", 1L, "D", 1L)),
                recipe("b", Map.of("A", 6L), Map.of("B", 1L, "C", 1L)),
                recipe("c", Map.of("A", 2L, "F", 1L), Map.of("C", 1L)),
                recipe("d", Map.of("A", 1L), Map.of("D", 1L)),
                recipe("e", Map.of("B", 2L, "C", 1L), Map.of("A", 1L)),
                recipe("f", Map.of("A", 3L, "C", 1L), Map.of("A", 6L, "C", 1L)),
                recipe("g", Map.of("D", 1L, "E", 1L), Map.of("A", 4L))),
                Map.of("A", 6L, "E", 1L, "F", 1L), 1, 3, 2, 5, 0, 6, 1, 4);

        block(List.of(
                recipe("a", Map.of("A", 4L), Map.of("H", 1L, "D", 1L)),
                recipe("b", Map.of("D", 3L), Map.of("E", 1L, "B", 2L)),
                recipe("c", Map.of("I", 1L), Map.of("G", 1L, "D", 8L)),
                recipe("d", Map.of("B", 2L, "C", 1L), Map.of("A", 11L)),
                recipe("e", Map.of("F", 1L), Map.of("B", 4L)),
                recipe("f", Map.of("E", 1L, "A", 3L), Map.of("T", 1L)),
                recipe("g", Map.of("C", 2L, "G", 14L, "A", 2L), Map.of("F", 2L)),
                recipe("h", Map.of("F", 2L, "J", 4L, "A", 1L), Map.of("C", 3L, "I", 6L)),
                recipe("i", Map.of("D", 6L), Map.of("K", 1L, "J", 1L)),
                recipe("j", Map.of("K", 4L, "B", 1L), Map.of("D", 3L)),
                recipe("k", Map.of("B", 2L), Map.of("C", 1L))),
                Map.of("A", 25L, "B", 9L, "C", 1L, "D", 23L, "E", 10L, "F", 6L, "G", 55L),
                5, 0, 3, 8, 8, 8, 8, 9, 1, 5, 5, 5, 7, 2, 2, 2, 10, 10, 6, 4);
    }

    private static void block(List<GraphRecipe<String>> rules, Map<String, Long> stock, int repetitions,
                              int... order) {
        blockWithin(Long.MAX_VALUE, rules, stock, repetitions, order);
    }

    private static void blockWithin(long maxWork, List<GraphRecipe<String>> rules, Map<String, Long> stock,
                                    int repetitions, int... order) {
        var expected = new LinkedHashMap<String, BigInteger>();
        var witness = new ArrayList<PlanStep>();
        for (int i : order) {
            String id = rules.get(i).id();
            expected.merge(id, valueOf(repetitions), BigInteger::add);
            witness.add(new PlanStep.Batch(id, 1));
        }
        CountPeriodBoundaryTest.replay(PlanStep.repeat(new PlanStep.Sequence(witness), valueOf(repetitions)),
                rules, stock, expected);
        long ports = rules.stream().mapToLong(r -> r.inputs().size() + r.outputs().size()).sum();
        var shuffled = new ArrayList<>(rules);
        var random = new Random(553781);
        for (int trial = 0; trial < 24; trial++) {
            var counts = shuffled.stream().map(r -> expected.get(r.id())).toArray(BigInteger[]::new);
            var b = budget(new AtomicBoolean());
            try (var model = CountScheduleInput.fixed(shuffled, Map.of(), stock, Set.of(), b);
                 var work = CountPeriodWindow.create(model, counts, ports, 8192, ONE, b)) {
                check(work != null, "window refused reduced block");
                while (!work.step()) b.check();
                check(work.result() != null, "lost reduced block " + shuffled);
                check(b.searchWork() <= maxWork, "recovery cost " + b.searchWork() + " for " + shuffled);
                CountPeriodBoundaryTest.replay(work.result(), shuffled, stock, expected);
            }
            check(b.reservedBytes() == 0, "recovery leak");
            Collections.shuffle(shuffled, random);
        }
    }

    private static PlanningBudget budget(AtomicBoolean cancel) {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 4096, 64L << 20, cancel::get, System::nanoTime, true);
    }

    private static PlanStep period(List<GraphRecipe<String>> recipes, BigInteger count,
                                   Map<String, Long> stock, Set<String> external) {
        var b = budget(new AtomicBoolean());
        var counts = new BigInteger[recipes.size()];
        Arrays.fill(counts, count);
        try (var model = CountScheduleInput.fixed(recipes, Map.of("T", count), stock, external, b);
             var work = new CountPeriodSchedule<>(model, counts, b)) {
            check(work.probeWindow(TWO), "window admission");
            while (!work.step()) {}
            return work.witness();
        } finally {
            check(b.reservedBytes() == 0, "period leak");
        }
    }

    private static void budgetChecks(List<GraphRecipe<String>> recipes) {
        var cancel = new AtomicBoolean();
        var b = budget(cancel);
        var counts = new BigInteger[]{TWO, TWO, TWO};
        try (var model = CountScheduleInput.fixed(recipes, Map.of("T", TWO), Map.of("A", 2L, "fuel", 2L), Set.of(), b)) {
            model.graphMode = GraphMode.ACYCLIC;
            try (var work = new CountPeriodSchedule<>(model, counts, b)) {
                check(!work.probeWindow(TWO), "cycle ordering in the acyclic domain");
            }
            model.graphMode = GraphMode.FULL;
            try (var work = new CountPeriodSchedule<>(model, counts, b)) {
                check(work.probeWindow(TWO), "cancel test setup");
                check(!work.step(), "not sliced");
                cancel.set(true);
                while (!work.step()) {}
                throw new AssertionError("cancellation ignored");
            } catch (CancellationException expected) {
                cancel.set(false);
            }
        }
        check(b.reservedBytes() == 0, "cancel leak");
    }

    // A single primitive turn makes one S, but the machine needs a
    // whole batch of S before it can return the catalyst. For k >= batch
    // execute open^k, (work, close)^k, drain^k. If N = q*k + r put r
    // in the last block. Checking the count alone would miss using the
    // last r as a short standalone batch that can never start.
    private static void coupledSpans() {
        for (long batch : new long[]{2, 3, 6, 15, 37, 127, 729}) {
            for (long n : new long[]{2, 3, 4, 5, 9, 24, 45, 92, 4096, 65537, 1_000_003, Long.MAX_VALUE}) {
                if (n < batch) continue;
                for (boolean split : new boolean[]{false, true}) {
                    var rules = new ArrayList<>(List.of(
                            recipe("open", Map.of("F", 1L), Map.of("S", 1L)),
                            recipe("work", Map.of("S", batch), Map.of(split ? "V" : "S", batch, "X", 1L)),
                            recipe("drain", Map.of("X", 1L, "S", 1L), Map.of("T", 1L))));
                    if (split) rules.add(recipe("close", Map.of("V", batch), Map.of("S", batch)));
                    var expected = new HashMap<String, BigInteger>();
                    for (var recipe : rules) expected.put(recipe.id(), valueOf(n));
                    for (int order = 0; order < 2; order++) {
                        var stock = Map.of("F", n);
                        var plan = period(rules, valueOf(n), stock, Set.of());
                        check(plan != null, "startup " + batch + " for " + n + " split=" + split);
                        check(CountPeriodBoundaryTest.exactCounts(plan, ONE).equals(expected), "remainder counts");
                        if (n <= 100) CountPeriodBoundaryTest.replay(plan, rules, stock, expected);
                        Collections.reverse(rules);
                    }
                }
            }
        }
    }

    // Producing an intermediate returns four S but first spends
    // three S. Each additional turn can lend only one S at startup,
    // even when all outputs are eventually repaid.
    private static void paidOpening() {
        var recipes = List.of(
                recipe("open", Map.of("F", 1L, "S", 3L), Map.of("U", 1L)),
                recipe("close", Map.of("U", 1L), Map.of("S", 4L, "G", 1L)),
                recipe("mix", Map.of("S", 9L, "G", 1L), Map.of("S", 9L, "P", 1L)),
                recipe("wrap", Map.of("S", 4L, "P", 1L), Map.of("W", 1L)),
                recipe("ship", Map.of("W", 1L), Map.of("S", 3L, "T", 1L)));
        for (long n : new long[]{5, 6, 12, 18}) {
            var stock = Map.of("F", n, "S", 3L);
            var plan = period(recipes, valueOf(n), stock, Set.of());
            if (n < 6) check(plan == null, "unpaid opening");
            else {
                check(plan != null, "failed to cover startup from paid turns");
                var counts = new LinkedHashMap<String, BigInteger>();
                for (var rule : recipes) counts.put(rule.id(), valueOf(n));
                CountPeriodBoundaryTest.replay(plan, recipes, stock, counts);
            }
        }
        for (boolean cancel : new boolean[]{false, true}) {
            var stop = new AtomicBoolean();
            var b = budget(stop);
            var q = valueOf(7);
            var stock = Map.of("F", 7L, "S", 3L);
            var counts = new BigInteger[recipes.size()];
            Arrays.fill(counts, q);
            var expected = new LinkedHashMap<String, BigInteger>();
            for (var rule : recipes) expected.put(rule.id(), q);
            try (var model = CountScheduleInput.fixed(recipes, Map.of("T", q), stock, Set.of(), b);
                 var work = new CountSchedule<>(model, counts, b).preferComponents().retainWitnessForAssembly()) {
                while (!b.diagnostics().contains("deferred_expansion"))
                    check(!work.step(), "missed cheap scan");
                if (cancel) {
                    stop.set(true);
                    try {
                        while (!work.step()) {}
                        throw new AssertionError("cancelled expansion resumed");
                    } catch (CancellationException expectedCancellation) {
                        check(work.witness() == null, "cancelled witness");
                    }
                } else {
                    while (!work.step()) {}
                    check(work.completedPasses() > 0 && b.diagnostics().contains("verified_repeat"),
                            "stalled scan lost the pending window");
                    CountPeriodBoundaryTest.replay(work.witness(), recipes, stock, expected);
                    check(work.retryAfterRejectedWitness(), "lost the interrupted scan");
                    while (!work.step()) {}
                    CountPeriodBoundaryTest.replay(work.witness(), recipes, stock, expected);
                }
            }
            check(b.reservedBytes() == 0, "deferred window leak");
        }
    }

    // Build actual traces before shuffling their count vectors. Open each
    // test with exactly the minimum prefix inventory for that trace. Replay
    // every positive proposal one physical firing at a time in isolation.
    private static void fuzz() {
        var random = new Random(71919321);
        int hits = 0;
        for (int trial = 0; trial < 400; trial++) {
            var recipes = new ArrayList<GraphRecipe<String>>();
            var counts = new HashMap<String, BigInteger>();
            var turn = new ArrayList<GraphRecipe<String>>();
            int keys = 2 + random.nextInt(6), n = 3 + random.nextInt(8);
            int repeats = 2 + random.nextInt(8);
            for (int i = 0; i < n; i++) {
                var in = Map.of("k" + random.nextInt(keys), random.nextLong(1, 6));
                var out = Map.of("k" + random.nextInt(keys), random.nextLong(1, 6));
                var r = recipe("r" + i, in, out);
                recipes.add(r);
                int copies = 1 + random.nextInt(4);
                counts.put(r.id(), valueOf((long) repeats * copies));
                for (int j = 0; j < copies; j++) turn.add(r);
            }
            Collections.shuffle(turn, random);
            Collections.shuffle(recipes, random);
            var stock = new TreeMap<String, Long>();
            var owed = new TreeMap<String, Long>();
            for (int j = 0; j < repeats; j++) for (var r : turn) {
                r.inputs().forEach((k, v) -> stock.merge(k, owed.merge(k, v, Long::sum), Math::max));
                r.outputs().forEach((k, v) -> owed.merge(k, -v, Long::sum));
            }
            stock.values().removeIf(v -> v <= 0);
            var b = budget(new AtomicBoolean());
            var ordered = recipes.stream().map(r -> counts.get(r.id())).toArray(BigInteger[]::new);
            try (var model = CountScheduleInput.fixed(recipes, Map.of(), stock, Set.of(), b);
                 var work = new CountPeriodSchedule<>(model, ordered, b)) {
                check(work.probeWindow(TWO), "bounded trace declined before search");
                while (!work.step()) {}
                if (work.witness() != null) {
                    CountPeriodBoundaryTest.replay(work.witness(), recipes, stock, counts);
                    hits++;
                }
            }
            check(b.reservedBytes() == 0, "random leak");
        }
        check(hits > 200, "no useful positive coverage " + hits);
        System.out.println("Verified " + hits + "/400 randomized period proposals");
    }

    private static void check(boolean ok, String message) {
        checked++;
        if (!ok) throw new AssertionError(message);
    }
}
