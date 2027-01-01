// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Repeated physical words, equivalent zero stock and request-wide search boundaries. */
public final class BalancedPacketBudgetTest {
    private static GraphRecipe<String> rule(String id, Map<String, Long> credits, String... debits) {
        return new GraphRecipe<>(id, id, Arrays.stream(debits).map(k -> new GraphRecipe.Slot<>(k, 1)).toList(), credits);
    }

    // Spending C on the sink unlocks "hold" but strands the only seed.
    // One split supplies both ports of "repay", which releases C first.
    private static final List<GraphRecipe<String>> JOIN = List.of(
            rule("sink", Map.of("U", 1L), "C"),
            rule("split", Map.of("V", 1L, "W", 1L), "C"),
            rule("hold", Map.of("K", 1L), "U"),
            rule("repay", Map.of("C", 1L, "S", 1L), "V", "W"),
            rule("join", Map.of("T", 1L, "C", 1L), "K", "S"),
            rule("other", Map.of("U", 1L), "D"));

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_500_000, 128L << 20, () -> false, System::nanoTime);
    }

    private static void wideJoin() {
        int width = 3072;
        var ports = new ArrayList<GraphRecipe.Slot<String>>();
        var outputs = new LinkedHashMap<String, Long>();
        for (int i = 0; i < width; i++) {
            ports.add(new GraphRecipe.Slot<>("p" + i, 2));
            outputs.put("p" + i, 2L);
        }
        var rules = List.of(new GraphRecipe<>("join", "join", ports, Map.of("T", 1L, "C", 1L)),
                rule("split", outputs, "C"), rule("other", outputs, "C"), rule("refill", Map.of("C", 1L), "D"));
        var b = budget();
        var plan = new GraphPlanner<>(new GraphCompiler<>(rules)).plan("T", 2, Map.of("C", 1L), false, true, b);
        if (!plan.status().executable()) throw new AssertionError("Wide join exhausted the request: " + plan.status());
        PlanVerifier.verify(plan);
        if (!plan.initialExact().equals(Map.of("C", BigInteger.ONE))) throw new AssertionError("Borrowed startup");
        if (b.reservedBytes() != 0) throw new AssertionError("Wide join memory");
    }

    private static void weighted() {
        // Two distinct rows consume the same two-unit credit. No row uses
        // the incidental output X. Do not require it to clear to zero.
        var rules = List.of(rule("split", Map.of("A", 2L, "X", 1L), "C"),
                rule("left", Map.of("L", 1L), "A"), rule("right", Map.of("R", 1L), "A"),
                rule("join", Map.of("C", 1L, "T", 1L), "L", "R"));
        for (var stock : List.of(Map.of("C", 1L), Map.of("C", 0L))) {
            var b = budget();
            try (var packet = new BalancedPacket<>(rules.iterator(), stock, "T", 1, 4, b)) {
                while (!packet.step()) { }
                if (stock.get("C") == 0) {
                    if (packet.proposal != null) throw new AssertionError("Borrowed the first C");
                } else paid(packet);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Weighted memory");
        }
    }

    private static void paid(BalancedPacket<String> packet) {
        if (packet.proposal == null || !PlanVerifier.initialExact(packet.proposal, packet.bindings,
                "T", 4, Map.of()).equals(Map.of("C", BigInteger.ONE))) throw new AssertionError("Unpaid packet");
    }

    private static long runPacket(long limit, boolean interleave, boolean expected) {
        var b = new PlanningBudget(0, limit, 100_000, 0, 4L << 20, () -> false, System::nanoTime);
        try (var packet = new BalancedPacket<>(JOIN.iterator(), Map.of("C", 1L), "T", 1, 4, b)) {
            try {
                while (!packet.step()) {
                    if (packet.proposal != null) throw new AssertionError("Published a prefix");
                    if (interleave) b.charge(1);
                }
                if (!expected) throw new AssertionError("Exceeded shared budget");
                paid(packet);
            } catch (PlanningBudget.Exhausted limitReached) {
                if (expected || limitReached.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw limitReached;
                if (packet.proposal != null) throw new AssertionError("Interrupted prefix escaped");
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Packet memory at " + limit);
        }
        return b.searchWork();
    }

    private static void cuts() {
        for (boolean interleave : List.of(false, true)) {
            long cost = runPacket(100_000, interleave, true);
            for (long limit = 1; limit <= cost; limit++) runPacket(limit, interleave, limit == cost);
        }
    }

    private static long balance(Map<String, Long> stock) {
        var b = budget();
        try (var trial = new BalanceTrial<>(new GraphCompiler<>(JOIN), "T", 4, stock,
                Set.of(), false, false, b, System.nanoTime())) {
            while (!trial.step()) { }
            if (trial.result() == null) throw new AssertionError("No paid word");
            PlanVerifier.verify(trial.result());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Balance memory");
        return b.searchWork();
    }

    private static void cancellation() {
        var compiler = new GraphCompiler<>(JOIN);
        for (int stop = 1; ; stop++) {
            int[] left = {stop};
            var b = new PlanningBudget(0, 100_000, 4L << 20, () -> --left[0] <= 0, System::nanoTime);
            try (var trial = new BalanceTrial<>(compiler, "T", 4, Map.of("C", 1L),
                    Set.of(), false, false, b, System.nanoTime())) {
                while (!trial.step()) {
                    if (trial.result() != null) throw new AssertionError("Published before replay");
                }
                if (trial.result() == null) throw new AssertionError("Uninterrupted order lost");
                PlanVerifier.verify(trial.result());
                return;
            } catch (CancellationException expected) {
                if (left[0] > 0) throw expected;
            } finally {
                if (b.reservedBytes() != 0) throw new AssertionError("Leaked at checkpoint " + stop);
            }
        }
    }

    public static void main(String[] args) {
        wideJoin();
        weighted();
        cuts();
        if (balance(Map.of("C", 1L)) != balance(Map.of("C", 1L, "T", 0L)))
            throw new AssertionError("Explicit zero changed packet service");
        cancellation();
        System.out.println("BalancedPacketBudgetTest PASS");
    }
}
