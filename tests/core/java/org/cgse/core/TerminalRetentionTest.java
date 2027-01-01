// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A published receipt survives a pause or resource denial in its real parent. */
public final class TerminalRetentionTest {
    private static GraphRecipe<String> recipe(String id, Map<String,Long> in, Map<String,Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void run(boolean bill, String stop) {
        var finish = recipe("finish", Map.of("B", 1L), Map.of("T", 1L));
        var source = recipe("source", Map.of("X", 1L, "S", 1L), Map.of("S", 1L, "B", 1L));
        var compiler = new GraphCompiler<>(List.of(finish, source));
        var stock = bill ? Map.of("S", 1L) : Map.of("S", 1L, "X", 1L);
        var seeds = Map.of("S", 1L);
        var b = new PlanningBudget(0, 2_000_000, 16L << 20, () -> false, System::nanoTime);
        GraphPlan<String> paid;
        long held = 0;
        var work = new GraphPlanningWork<>(compiler, "T", 1, stock, Set.of(), seeds, true, true, b);
        try {
            var channel = work.updates();
            boolean done;
            do {
                done = work.step();
                paid = channel.latest().plan();
            } while (!done && (paid == null || paid.status().executable() == bill || !paid.patternTimes().containsKey("source")));
            check(paid, stock, bill);
            if (stop.equals("memory")) {
                held = b.availableBytes();
                b.reserve(held);
            }
            if (stop.equals("work")) b.charge(b.remainingWork());
            if (!stop.equals("close")) {
                try {
                    while (!done) done = work.step();
                    check(work.result(), stock, bill);
                } catch (PlanningBudget.Exhausted cut) {
                    if (!stop.equals("work") && !stop.equals("memory")) throw cut;
                    check(work.limited(cut), stock, bill);
                }
            }
            work.close();
            check(channel.latest().plan(), stock, bill);
        } finally {
            work.close();
            b.release(held);
            if (b.reservedBytes() != 0) throw new AssertionError("Leak");
        }
    }

    private static void check(GraphPlan<String> p, Map<String, Long> stock, boolean bill) {
        if (p == null || p.status().executable() == bill || !p.missing().equals(bill ? Map.of("X", 1L) : Map.of()) ||
                !p.initial().equals(Map.of("S", 1L, "X", 1L)) ||
                !p.patternTimes().equals(Map.of("finish", 1L, "source", 1L)))
            throw new AssertionError("Lost terminal transfer " + (p == null ? null : p.missing()));
        PlanVerifier.verify(p.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
        for (var entry : p.initial().entrySet())
            if (entry.getValue() > stock.getOrDefault(entry.getKey(), 0L) + p.missing().getOrDefault(entry.getKey(), 0L))
                throw new AssertionError("Borrowed an unquoted starter");
    }

    public static void main(String[] args) {
        for (var stop : List.of("complete", "work", "memory", "close"))
            for (boolean bill : List.of(true, false)) run(bill, stop);
    }
}
