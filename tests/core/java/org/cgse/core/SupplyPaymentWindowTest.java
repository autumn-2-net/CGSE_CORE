// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** A net-zero token cycle needs a starter as well as the net raw-material cut. */
public final class SupplyPaymentWindowTest {
    private static GraphRecipe<String> rule(String name, List<String> in, Map<String, Long> out) {
        return new GraphRecipe<>(name, name, in.stream().map(k -> new GraphRecipe.Slot<>(k, 1)).toList(), out);
    }

    private static List<GraphRecipe<String>> graph(int length, int seed) {
        var rules = new ArrayList<GraphRecipe<String>>();
        rules.add(rule("activate", List.of("starter"), Map.of("token", 1L)));
        rules.add(rule("start", List.of("raw", "power", "token"), Map.of("i0", 1L)));
        for (int i = 1; i <= length; i++)
            rules.add(rule("stage" + i, List.of("i" + (i - 1)), Map.of("i" + i, 1L)));
        rules.add(rule("end", List.of("i" + length), Map.of("G", 1L, "token", 1L)));
        if (seed != 0) Collections.shuffle(rules, new Random(seed));
        return rules;
    }

    private enum Stop { NONE, CANCEL, LIMIT }

    private static long check(int seed, ExecutorService worker, Stop stop) throws Exception {
        int cap = 280_000;
        var memory = new PlanningMemory(32L << 20);
        var budget = new PlanningBudget(0, cap, cap, 8192, 32L << 20, () -> false, System::nanoTime, true).memory(memory);
        var stock = Map.of("raw", 8L, "power", 9L);
        var compiler = new GraphCompiler<>(graph(160, seed));
        try (var arm = new CountSupplySearch<>(compiler, "G", 9, stock, Set.of(), true, budget, 0)) {
            for (int step = 0; ; step++) {
                if (stop != Stop.NONE && budget.searchWork() > cap / 8 && arm.result() == null) {
                    if (stop == Stop.CANCEL) budget.cancel();
                    else budget.charge(budget.remainingWork() - 1);
                    try {
                        while (!arm.step()) {}
                        throw new AssertionError("ignored account stop");
                    } catch (CancellationException expected) {
                        if (stop != Stop.CANCEL) throw expected;
                    } catch (PlanningBudget.Exhausted limit) {
                        if (stop != Stop.LIMIT || limit.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw limit;
                    }
                    if (!arm.blocked()) throw new AssertionError("lost original cut");
                    return budget.searchWork();
                }
                if (worker != null && step % 2 != 0 ? worker.submit(arm::step).get() : arm.step()) break;
            }
            // Every G consumes one raw, and a physical first firing needs
            // the missing token. One starter and one raw suffice for nine runs.
            var q = arm.result();
            if (!arm.blocked() || q == null || !q.missingExact().equals(Map.of("raw", BigInteger.ONE, "starter", BigInteger.ONE)))
                throw new AssertionError("lost verified starter proposal");
            if (stop != Stop.NONE || budget.searchWork() > cap || budget.compilationWork() > cap)
                throw new AssertionError("account window");
            var paid = q.fundedForVerification();
            PlanVerifier.verify(paid);
            PlanVerifier.verifyRuntimeInventory(paid);
            var wanted = new TreeMap<String, BigInteger>();
            paid.initialExact().forEach((k, v) -> {
                var n = v.subtract(BigInteger.valueOf(stock.getOrDefault(k, 0L)));
                if (n.signum() > 0) wanted.put(k, n);
            });
            if (!wanted.equals(q.missingExact())) throw new AssertionError("bill");
            return budget.searchWork();
        } finally {
            if (budget.reservedBytes() != 0 || memory.used() != 0) throw new AssertionError("leak");
        }
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int seed = 0; seed < 3; seed++) {
                long work = check(seed, null, Stop.NONE);
                if (check(seed, worker, Stop.NONE) != work) throw new AssertionError("thread-dependent work");
                System.out.println("payment seed="+seed+" work="+work);
            }
            check(0, null, Stop.CANCEL);
            check(0, null, Stop.LIMIT);
        } finally {
            worker.shutdownNow();
        }
    }
}
