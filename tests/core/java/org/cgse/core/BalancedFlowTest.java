// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;

/** Positive proposals, independent raw lower bounds and physical order. */
public final class BalancedFlowTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 100_000, 8192, 16L << 20, () -> false, System::nanoTime);
    }

    private static GraphRecipe<String> rule(String id, Map<String, Long> in, Map<String, Long> out) {
        var ports = new ArrayList<GraphRecipe.Slot<String>>();
        in.forEach((k, n) -> ports.add(new GraphRecipe.Slot<>(k, n)));
        return new GraphRecipe<>(id, id, ports, out);
    }

    private static void verify(GraphPlan<String> plan, Map<String, Long> stock, Map<String, BigInteger> expected) {
        if (plan == null || !plan.missingExact().equals(expected) || expected.isEmpty() != plan.status().executable())
            throw new AssertionError("Expected " + expected + ", got " + (plan == null ? null : plan.missingExact()));
        var demand = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", plan.amount(), plan.seeds());
        if (!demand.equals(plan.initialExact())) throw new AssertionError(demand);
        var gap = new HashMap<String, BigInteger>();
        demand.forEach((k, n) -> {
            var d = n.subtract(valueOf(stock.getOrDefault(k, 0L)));
            if (d.signum() > 0) gap.put(k, d);
        });
        if (!gap.equals(expected)) throw new AssertionError("Wrong opening stock " + gap);
        var funded = new GraphPlan<>("T", plan.amount(), false, plan.steps(), plan.recipes(), demand,
                plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
    }

    // Both ports of each stage are consumed together. Stocking the
    // coproduct C does not pay a single X, so every stage still fires
    // exactly n times. Giving C the entire price would hide both debts.
    private static void stockedPorts() {
        for (int depth : new int[]{32, 96}) {
            var reference = new long[3];
            for (boolean first : new boolean[]{false, true}) {
                long n = 20_003;
                var rules = new ArrayList<GraphRecipe<String>>();
                var stock = new HashMap<String, Long>();
                for (int i = 0; i <= depth; i++) {
                    var in = new LinkedHashMap<String, Long>();
                    if (i == 0) {
                        in.put("R", 2L);
                        in.put("B", 7L);
                    } else {
                        if (first) in.put("C" + i, 1L);
                        in.put("X" + i, 1L);
                        if (!first) in.put("C" + i, 1L);
                        stock.put("C" + i, n);
                    }
                    var out = i == depth ? Map.of("T", 1L) : Map.of("C" + (i + 1), 1L, "X" + (i + 1), 1L);
                    rules.add(rule("r" + i, in, out));
                }
                if (first) Collections.reverse(rules);
                var compiler = new GraphCompiler<>(rules);
                for (int gaps = 0; gaps <= 2; gaps++) {
                    stock.put("R", n * 2 - (gaps > 0 ? 1 : 0));
                    stock.put("B", n * 7 - (gaps > 1 ? 1 : 0));
                    var b = budget();
                    try (var trial = new BalanceTrial<>(compiler, "T", n, stock, Set.of(),
                            false, gaps != 0, b, System.nanoTime())) {
                        while (!trial.step()) {}
                        verify(trial.result(), stock, gaps == 0 ? Map.of() :
                                gaps == 1 ? Map.of("R", ONE) : Map.of("R", ONE, "B", ONE));
                    }
                    if (b.reservedBytes() != 0) throw new AssertionError("leaked chain");
                    if (!first) reference[gaps] = b.searchWork();
                    else if (b.searchWork() > reference[gaps] + reference[gaps] / 10)
                        throw new AssertionError("port order changed pricing cost " + b.searchWork());
                }
            }
        }
    }

    private static void turns() {
        // 17*2 + 7*15 + 19 = 158. A cover of the pooled demand 316
        // need not contain a cover of 158, the first physical turn.
        var rules = new ArrayList<>(List.of(
                rule("open", Map.of("R", 1L, "S", 3L), Map.of("X", 1L, "busy", 1L)),
                rule("start", Map.of("X", 1L, "R", 2L), Map.of("U", 158L, "lock", 1L)),
                rule("left", Map.of("U", 17L), Map.of("V", 17L)),
                rule("middle", Map.of("U", 7L), Map.of("V", 7L)),
                rule("right", Map.of("U", 19L), Map.of("V", 19L)),
                rule("end", Map.of("V", 158L, "lock", 1L), Map.of("Y", 1L)),
                rule("close", Map.of("Y", 1L, "busy", 1L), Map.of("Z", 1L, "S", 3L)),
                rule("out", Map.of("Z", 1L, "B", 1L), Map.of("T", 1L))));
        var rng = new Random(753711);
        for (int i = 0; i < 18; i++) {
            Collections.shuffle(rules, rng);
            long n = i < 9 ? 2 : 1_000_000_007;
            long red = i % 3 == 0 ? 0 : 1, blue = i % 3 == 2 ? 1 : 0;
            var held = Map.of("S", 3L, "R", 3 * n - red, "B", n - blue);
            var b = budget();
            try (var trial = new BalanceTrial<>(new GraphCompiler<>(rules), "T", n, held, Set.of(),
                    false, red != 0, b, System.nanoTime())) {
                while (!trial.step()) {}
                verify(trial.result(), held, red == 0 ? Map.of() : blue == 0 ? Map.of("R", ONE) : Map.of("R", ONE, "B", ONE));
            }
            if (b.reservedBytes() != 0) throw new AssertionError(b.reservedBytes());
        }
    }

    private static void internalLots() {
        var item = new BalancedFlow.Material<>("tank");
        var one = Map.of("tank", 1L);
        item.index = 1;
        item.observeLot(6);
        item.observeLot(10);
        if (item.available(one).signum() != 0 || !item.available(Map.of("tank", 3L)).equals(TWO))
            throw new AssertionError("Gross input/return lots");
        var large = ONE.shiftLeft(86).add(ONE);
        var wide = PlanningInventory.exactSnapshot(Map.of("tank", large));
        if (!item.available(wide).equals(large.subtract(ONE)) ||
                !PlanningInventory.exactAmount(wide, "tank").equals(large))
            throw new AssertionError("Wide stock or snapshot altered");
        item.raw = true;
        if (!item.available(one).equals(ONE)) throw new AssertionError("Terminal undercount");
        item.raw = false;
        item.perPush = true;
        if (!item.available(one).equals(ONE)) throw new AssertionError("Configuration undercount");
        item.perPush = false;
        item.index = 0;
        if (!item.available(one).equals(ONE)) throw new AssertionError("Target undercount");
        item.index = 1;
        item.observeLot(3);
        if (!item.available(one).equals(ONE)) throw new AssertionError("Later alternative ignored");
    }

    private static void residues() {
        // One turn costs 2 R and 2 B. Spend three X in the 11-lot,
        // restore them with three 10-lots, then 4*12 + 3*8 closes
        // the 113-lot exactly. A direct batch costs more R and cannot
        // save B. Leftovers below a lot cannot improve either bill.
        var random = new Random(6649213);
        for (int i = 0; i < 36; i++) {
            long u = 12, v = 3_600, x = 27, h = 12;
            long n = 9;
            var rules = new ArrayList<>(List.of(
                    rule("open", Map.of("R", 2L, "B", 1L), Map.of("lock", 1L, "U", 113 * u)),
                    rule("direct", Map.of("R", 8L, "B", 3L), Map.of("Y", 3L)),
                    rule("12", Map.of("U", 12 * u), Map.of("V", 12 * v)),
                    rule("deliver", Map.of("Y", 1L, "B", 1L), Map.of("T", 1L)),
                    rule("close", Map.of("V", 113 * v, "lock", 1L), Map.of("Y", 1L)),
                    rule("10", Map.of("U", 10 * u, "H", h), Map.of("V", 10 * v, "X", x)),
                    rule("11", Map.of("U", 11 * u, "X", 3 * x), Map.of("V", 11 * v, "H", 3 * h)),
                    rule("8", Map.of("U", 8 * u), Map.of("V", 8 * v))));
            Collections.shuffle(rules, random);
            long red = i % 3 == 0 ? 0 : 1, blue = i % 3 == 2 ? 1 : 0;
            var stock = Map.of("R", 2 * n - red, "B", 2 * n - blue, "U", random.nextLong(u),
                    "V", random.nextLong(v), "H", random.nextLong(h), "X", 3 * x + random.nextLong(x));
            var b = budget();
            try (var trial = new BalanceTrial<>(new GraphCompiler<>(rules), "T", n, stock,
                    Set.of(), false, red != 0, b, System.nanoTime())) {
                while (!trial.step()) {}
                verify(trial.result(), stock, red == 0 ? Map.of() : blue == 0 ? Map.of("R", ONE) : Map.of("R", ONE, "B", ONE));
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Retained lot rows");
        }
    }

    private static void credit() {
        // Buy a bundle, top up either side, join. Enumerate all possible
        // numbers of purchased bundles, including plans with leftovers.
        var random = new Random(9119423);
        int priced = 0;
        for (int i = 0; i < 1024; i++) {
            long bundle = 1 + random.nextInt(8), a = 1 + random.nextInt(7), b = 1 + random.nextInt(7);
            long n = 1 + random.nextInt(30), x = random.nextInt(3), y = random.nextInt(3), raw = random.nextInt(8);
            var rules = new ArrayList<>(List.of(
                    rule("both", Map.of("R", bundle), Map.of("A", 1L, "B", 1L)),
                    rule("a", Map.of("R", a), Map.of("A", 1L)),
                    rule("b", Map.of("R", b), Map.of("B", 1L)),
                    rule("join", Map.of("A", 1L, "B", 1L), Map.of("T", 1L))));
            Collections.shuffle(rules, random);
            var stock = Map.of("R", raw, "A", x, "B", y);
            long minimum = Long.MAX_VALUE;
            for (long k = 0; k <= n; k++)
                minimum = Math.min(minimum, k * bundle + Math.max(0, n - x - k) * a + Math.max(0, n - y - k) * b);
            var budget = budget();
            try (var flow = new BalancedFlow<>(new GraphCompiler<>(rules), null, null, "T", n, stock, Set.of(), true, budget)) {
                while (!flow.step()) {}
                if (flow.success()) {
                    var expected = raw >= minimum ? Map.of() : Map.of("R", valueOf(minimum - raw));
                    if (!expected.equals(flow.gaps())) throw new AssertionError(i + " " + flow.gaps() + " " + expected);
                    if (!expected.isEmpty()) priced++;
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError();
        }
        if (priced == 0) throw new AssertionError("No certified credit");
    }

    private static void guards() {
        var config = new GraphRecipe<>("per-push", "c",
                List.of(new GraphRecipe.Slot<>("C", 1, 0, true)), Map.of("T", 1L, "waste", 1L));
        for (String mode : List.of("charge", "cancel", "memory")) {
            var b = budget();
            long held = mode.equals("memory") ? b.availableBytes() - 4096 : 0;
            if (!b.tryReserve(held)) throw new AssertionError();
            try (var flow = new BalancedFlow<>(new GraphCompiler<>(List.of(config)), null, null, "T", 10,
                    Map.of("C", 1L), Set.of(), true, b)) {
                if (mode.equals("cancel")) b.cancel();
                while (!flow.step()) {}
                if (flow.success() || mode.equals("cancel")) throw new AssertionError(mode);
            } catch (CancellationException stop) {
                if (!mode.equals("cancel")) throw stop;
            }
            b.release(held);
            if (b.reservedBytes() != 0) throw new AssertionError();
        }
    }

    private static void paymentHandoff() {
        // Between four maximum and six minimum lots, an exact payment
        // must use five lots. Base-seven digits force each source once.
        var b = budget();
        var service = new PlanningBudget.Meter();
        int[] lots = {8193, 8199, 8241, 8535, 10593};
        try (var balance = new CountBalance(lots.length, b)) {
            balance.begin(false, valueOf(Arrays.stream(lots).sum()));
            for (int i = 0; i < lots.length; i++) balance.add(i, valueOf(lots[i]));
            balance.end();
            boolean handedOff = false;
            while (true) {
                try (var visit = service.enter(b)) {
                    if (balance.step(1)) break;
                }
                if (!handedOff && balance.preferCounts(service.search())) {
                    handedOff = true;
                    b.charge(2048);
                }
            }
            if (!handedOff || balance.point() == null ||
                    !Arrays.stream(balance.point()).allMatch(ONE::equals))
                throw new AssertionError("Lost the pending payment");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked payment state");
    }

    private static void repeatedJoins() {
        // Two working tokens cover one round. Neither raw supplier alone
        // covers the mixed order, and no first split can start without C.
        var recipes = new ArrayList<>(List.of(
                rule("left", Map.of("A", 1L, "C", 1L), Map.of("X", 2L, "Y", 3L)),
                rule("other", Map.of("D", 1L, "C", 1L), Map.of("X", 2L, "Y", 3L)),
                rule("right", Map.of("B", 1L, "C", 1L), Map.of("U", 5L, "V", 7L)),
                rule("first", Map.of("X", 2L, "V", 7L), Map.of("P", 1L, "C", 1L)),
                rule("second", Map.of("Y", 3L, "U", 5L), Map.of("Q", 1L, "C", 1L)),
                rule("finish", Map.of("P", 1L, "Q", 1L), Map.of("T", 2L))));
        var stocked = Map.of("A", 6L, "B", 6L, "C", 2L);
        for (boolean reversed : new boolean[]{false, true}) {
            if (reversed) Collections.reverse(recipes);
            var b = budget();
            try (var trial = new BalanceTrial<>(new GraphCompiler<>(recipes), "T", 11L, stocked,
                    Set.of(), false, true, b, System.nanoTime())) {
                while (!trial.step()) {}
                verify(trial.result(), stocked, Map.of());
            }
            if (b.reservedBytes() != 0) throw new AssertionError("leaked balance");
        }
        var mixed = Map.of("A", 3L, "D", 3L, "B", 6L, "C", 2L);
        for (var stock : List.of(stocked, mixed, Map.of("A", 6L, "B", 6L))) {
            var b = budget();
            try (var packet = new BalancedPacket<>(recipes.iterator(), stock, "T", 2L, 6L, b)) {
                while (!packet.step()) {}
                if ((packet.proposal != null) != stock.equals(stocked)) throw new AssertionError(stock);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("leaked packet");
        }
        var mixedBudget = budget();
        var plan = new GraphPlanner<>(new GraphCompiler<>(recipes)).plan("T", 11L, mixed, false, true, mixedBudget);
        verify(plan, mixed, Map.of());
        if (mixedBudget.reservedBytes() != 0) throw new AssertionError("leaked mixed allocation");
        var b = budget();
        long occupied = b.availableBytes() - 64;
        b.reserve(occupied);
        try (var packet = new BalancedPacket<>(recipes.iterator(), stocked, "T", 2L, 6L, b)) {
            if (!packet.step() || packet.proposal != null) throw new AssertionError("packet admission");
        }
        b.release(occupied);
        try (var packet = new BalancedPacket<>(recipes.iterator(), stocked, "T", 2L, 6L, b)) {
            if (packet.step()) throw new AssertionError();
            b.cancel();
            packet.step();
            throw new AssertionError("missed packet cancellation");
        } catch (CancellationException expected) {
            if (b.reservedBytes() != 0) throw new AssertionError("leaked cancelled packet");
        }
    }

    private static void optionalSupplier() {
        // The prefix can borrow one stocked carrier and every repetition
        // gives it back. The independent startup source must stay optional.
        var rows = new ArrayList<>(List.of(
                rule("supply", Map.of("feed", 1L), Map.of("C", 1L)),
                rule("use", Map.of("C", 1L, "raw", 1L), Map.of("part", 1L)),
                rule("return", Map.of("part", 1L), Map.of("T", 1L, "C", 1L))));
        var stock = Map.of("C", 1L, "raw", 35L, "feed", 35L);
        for (int i = 0; i < rows.size(); i++) {
            Collections.rotate(rows, 1);
            var b = budget();
            try (var packet = new BalancedPacket<>(rows.iterator(), stock, "T", 1, 35, b)) {
                while (!packet.step()) {}
                if (packet.proposal == null) throw new AssertionError("No stocked packet");
                var need = PlanVerifier.initialExact(packet.proposal, packet.bindings, "T", 35, Map.of());
                if (!need.equals(Map.of("raw", valueOf(35), "C", ONE)))
                    throw new AssertionError("Paid for optional replenishment " + need);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked optional packet");
        }
    }

    public static void main(String[] args) {
        optionalSupplier();
        repeatedJoins();
        paymentHandoff();
        stockedPorts();
        turns();
        internalLots();
        residues();
        credit();
        guards();
        System.out.println("BalancedFlowTest PASS");
    }
}
