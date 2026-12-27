// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.lang.reflect.Field;
import java.util.*;

/** A paid original-stock proof and a physical bill can mature in distinct ticks. */
public final class CountSupplyStopTest {
    private static Field field(Class<?> owner, String name) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"proof", "bill", "replay", "coupled", "order"} : args)
            run(mode);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        boolean coupled = mode.equals("coupled");
        boolean natural = mode.equals("order");
        int n = coupled ? 12 : 217;
        long amount = coupled ? 7 : 9;
        List<GraphRecipe<String>> recipes = new ArrayList<>();
        if (coupled) {
            recipes.add(recipe("red", Map.of("m0", 1L, "a", 3L, "b", 1L), Map.of("m1", 1L)));
            recipes.add(recipe("blue", Map.of("m0", 1L, "a", 1L, "b", 3L), Map.of("m1", 1L)));
        } else {
            recipes.add(recipe("begin", Map.of("m0", 1L, "fuel", 1L, "b", 2L), Map.of("m1", 1L)));
            if (natural) recipes.add(recipe("second", Map.of("m0", 1L, "fuel", 2L, "b", 2L), Map.of("m1", 1L)));
        }
        for (int i = 1; i < n; i++)
            recipes.add(recipe("arc" + i, Map.of("m" + i, 1L), Map.of("m" + (i + 1), 1L)));
        recipes.add(recipe("end", Map.of("m" + n, 1L), Map.of("m0", 1L, "G", 1L)));
        Map<String, Long> stock = coupled ? Map.of("m0", 1L, "a", 13L, "b", 14L)
                : Map.of("m0", 1L, "fuel", 7L, "b", 18L);
        var compiler = new GraphCompiler<>(recipes);
        var b = new PlanningBudget(0, 60_000_000, 60_000_000, 60_000_000, 128L << 20,
                () -> false, System::nanoTime, true);
        var slot = field(GraphPlanningWork.class, "supplySearch");
        var phase = field(CountSupplySearch.class, "phase");
        var owner = new GraphPlanningWork<>(compiler, "G", amount, stock, Set.of(), Map.of(), true, true, b);
        try {
            // Except in the unmodified dispatch control, select the supply arm
            // directly. Do not inject solver state, proofs or candidate results.
            if (!natural) slot.set(owner, new CountSupplySearch<>(compiler, "G", amount, stock, Set.of(), true, b, System.nanoTime()));
            CountSupplySearch<String> s;
            while (true) {
                boolean finished = natural ? owner.step() : ((CountSupplySearch<String>) slot.get(owner)).step();
                if (finished) throw new AssertionError("No requested handoff " + mode + " " + b.diagnostics());
                s = (CountSupplySearch<String>) slot.get(owner);
                if (s == null) continue;
                if (mode.equals("proof") ? s.blocked() && s.result() == null :
                        mode.equals("replay") ? phase.get(s).toString().equals("REPLAY") && s.result() == null :
                        s.result() != null) break;
            }
            boolean proved = s.blocked();
            var ready = s.result();
            if (ready != null) {
                checkBill(ready, stock);
                if (!coupled && !natural && !ready.missingExact().equals(Map.of("fuel", BigInteger.TWO)))
                    throw new AssertionError("One token should make nine turns after adding two fuel");
            }
            String stage = phase.get(s).toString();
            long first = b.nodes();
            b.charge(b.remainingWork());
            b.compilationCharge(b.remainingCompilationWork());
            long before = b.nodes();
            var plan = owner.limited(b.exhausted(PlanningBudget.Limit.SEARCH_LIMIT, "after_supply_event"));
            System.out.println(mode + " phase=" + stage + " work=" + first + " child_proof=" + proved +
                    " child_bill=" + (ready == null ? null : ready.missingExact()) +
                    " owner_proof=" + owner.originalProofComplete() + " result=" + plan.result() + " bill=" + plan.missingExact());
            if (b.nodes() != before || owner.originalProofComplete() != proved || plan.feasible())
                throw new AssertionError("Proof transferred incorrectly or extra work performed");
            if (ready == null) {
                var expected = proved ? GraphPlan.Result.INFEASIBLE : GraphPlan.Result.SEARCH_LIMIT;
                if (plan.result() != expected || !plan.missingExact().isEmpty())
                    throw new AssertionError("Unfinished refill exposed or inventory proof discarded");
            } else {
                if (!ready.missingExact().equals(plan.missingExact()) || plan.result() !=
                        (proved ? GraphPlan.Result.MISSING_INPUT : GraphPlan.Result.INCOMPLETE_MODEL))
                    throw new AssertionError("Verified bill was lost or its evidence overstated");
                checkBill(plan, stock);
            }
        } finally { owner.close(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
    }

    private static void checkBill(GraphPlan<String> p, Map<String, Long> stock) {
        var required = PlanVerifier.initialExact(p.steps(), p.recipes(), "G", p.amount(), p.seeds());
        var actual = new HashMap<String, BigInteger>();
        required.forEach((k, v) -> {
            var missing = v.subtract(BigInteger.valueOf(stock.getOrDefault(k, 0L)));
            if (missing.signum() > 0) actual.put(k, missing);
        });
        if (actual.isEmpty() || !actual.equals(p.missingExact()) || actual.keySet().stream().anyMatch(k -> k.startsWith("m") || k.equals("G")))
            throw new AssertionError("Incomplete transfer or invented cycle token");
        PlanVerifier.verify(p.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
    }
}
