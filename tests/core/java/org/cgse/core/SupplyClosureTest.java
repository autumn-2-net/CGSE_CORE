// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Force a first-use choice. A hint must never remove a second legal source. */
public final class SupplyClosureTest {
    private static GraphRecipe<String> transfer(String id, String input, long debit, String output, long credit) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, debit)), Map.of(output, credit));
    }

    private static void check(boolean condition, Object detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static List<GraphRecipe<String>> choices(int size) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(transfer("submit", "x", 4, "goal", 1));
        for (int i = 0; i < size; i++) recipes.add(transfer("dust" + i, "missing" + i, 1, "x", 1));
        return recipes;
    }

    private static GraphPlan<String> plan(List<GraphRecipe<String>> recipes, Map<String, Long> stock,
            boolean preview, long limit, boolean reachable) {
        var budget = new PlanningBudget(0, limit, limit, 8192, 48L << 20, () -> false, System::nanoTime);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "goal", 1, stock, false, true, budget)
                .missingPreview(preview);
        try {
            GraphPlan<String> p;
            try {
                while (!work.step()) {}
                p = work.result();
            } catch (PlanningBudget.Exhausted exhausted) {
                p = work.limited(exhausted);
            }
            if (p.status().executable() || !p.missingExact().isEmpty()) {
                var funded = p.fundedForVerification();
                PlanVerifier.verify(funded);
                PlanVerifier.verifyRuntimeInventory(funded);
                var gap = new LinkedHashMap<String, BigInteger>();
                for (var entry : p.initialExact().entrySet()) {
                    var debt = entry.getValue().subtract(BigInteger.valueOf(stock.getOrDefault(entry.getKey(), 0L)));
                    if (debt.signum() > 0) gap.put(entry.getKey(), debt);
                }
                check(gap.equals(p.missingExact()), p.missingExact());
            }
            if (reachable)
                check(!work.originalProofComplete() && p.status().proof() != PlanningStatus.Proof.INFEASIBLE &&
                        p.status().plan() != PlanningStatus.Plan.REFILL, budget.diagnostics());
            else check(!p.status().executable(), budget.diagnostics());
            return p;
        } finally {
            work.close();
            check(budget.reservedBytes() == 0, budget.reservedBytes());
        }
    }

    private static void boundaries() {
        for (int n : new int[]{13, 4096}) for (int ordinal : new int[]{1, 1 + n / 2, 1 + n}) {
            var recipes = choices(n);
            recipes.add(ordinal, transfer("return", "y", 1, "x", 2));
            recipes.add(new GraphRecipe<>("pair", "pair",
                    List.of(new GraphRecipe.Slot<>("raw", 1), new GraphRecipe.Slot<>("x", 1)), Map.of("y", 1L)));
            check(plan(recipes, Map.of("x", 1L, "raw", 3L), true, 8192, true).status().executable(), ordinal);
            var bill = plan(recipes, Map.of("x", 1L, "raw", 2L), true, 8192, false);
            check(bill.status().plan() == PlanningStatus.Plan.REFILL &&
                    bill.missingExact().equals(Map.of("raw", BigInteger.ONE)), bill.status());
            // A free input dormant in the first graph can still enable the other route.
            recipes.add(transfer("partial", "alt", 1, "x", 1));
            var both = Map.of("x", 1L, "raw", 2L, "alt", 1L);
            for (boolean preview : List.of(false, true)) {
                plan(recipes, both, preview, 8192, true);
                if (n == 13) check(plan(recipes, both, preview, 900_000, true).status().executable(), ordinal);
            }
        }
    }

    // Only a,b,x,y can change before delivery. No transition increases
    // their total. Enumerate the independent physical state graph exactly.
    private static final List<String> KEYS = List.of("a", "b", "x", "y");

    private static boolean oracle(List<GraphRecipe<String>> recipes, Map<String, Long> stock) {
        var seen = new HashSet<Map<String, Long>>();
        var todo = new ArrayDeque<Map<String, Long>>();
        seen.add(stock);
        todo.add(stock);
        while (!todo.isEmpty()) {
            var state = todo.removeFirst();
            if (state.get("x") >= 4) return true;
            next: for (var r : recipes) {
                var after = new HashMap<>(state);
                for (var slot : r.slots()) {
                    if (after.getOrDefault(slot.key(), 0L) < slot.amount()) continue next;
                    after.merge(slot.key(), -slot.amount(), Long::sum);
                }
                r.executionOutputs().forEach((k, v) -> after.merge(k, v, Long::sum));
                if (seen.add(after)) todo.addLast(after);
            }
        }
        return false;
    }

    private static void exact(int count) {
        var random = new Random(731509);
        int sat = 0, feasible = 0, shortfall = 0;
        for (int i = 0; i < count; i++) {
            var stock = new HashMap<String, Long>();
            for (var k : KEYS) stock.put(k, (long) random.nextInt(4));
            var recipes = choices(16);
            for (int j = 0; j < 6; j++) {
                var from = KEYS.get(random.nextInt(KEYS.size()));
                var to = j < 2 ? "x" : KEYS.get(random.nextInt(KEYS.size()));
                int debit = 1 + random.nextInt(3);
                recipes.add(transfer("mix" + j, from, debit, to, 1 + random.nextInt(debit)));
            }
            if ((i & 1) == 1) recipes.add(new GraphRecipe<>("pair", "pair",
                    List.of(new GraphRecipe.Slot<>("a", 1), new GraphRecipe.Slot<>("b", 1)),
                    Map.of("x", 1L, "y", 1L)));
            boolean expected = oracle(recipes, stock);
            for (int order = 0; order < 2; order++) {
                Collections.shuffle(recipes, random);
                var p = plan(recipes, stock, true, 12000, expected);
                if (expected) feasible++;
                if (p.status().executable()) sat++;
                if (p.status().plan() == PlanningStatus.Plan.REFILL) shortfall++;
            }
        }
        check(feasible > 0 && feasible < count * 2, feasible);
        System.out.println("reachable=" + feasible + " solved=" + sat + " proved=" + shortfall);
    }

    private static void cancellation() {
        var cancel = new boolean[1];
        var budget = new PlanningBudget(0, 500_000, 500_000, 8192, 32L << 20, () -> cancel[0], System::nanoTime);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(choices(4096)), "goal", 1, Map.of(), false, true, budget);
        try {
            while (budget.searchWork() < 200) check(!work.step(), budget.diagnostics());
            check(!work.originalProofComplete(), budget.diagnostics());
            cancel[0] = true;
            while (!work.step()) {}
            throw new AssertionError("missed cancellation");
        } catch (CancellationException expected) {
            check(!work.originalProofComplete(), "partial first-use scan");
        } finally {
            work.close();
            check(budget.reservedBytes() == 0, budget.reservedBytes());
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) {
            boundaries();
            cancellation();
        }
        exact(args.length == 0 ? 36 : Integer.parseInt(args[0]));
    }
}
