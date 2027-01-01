// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

public final class CapturedProportionalStacksTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime);
    }

    // Taking runs / width stacks from every key for each input is feasible
    // with slack. For negative slack it attains the total stock shortfall.
    private static void order(GraphMode mode, int slack, long... prices) {
        var inputs = new ArrayList<Input<String>>();
        var stock = new LinkedHashMap<String, Long>();
        long runs = 1_000_000_000L;
        int width = 64;
        for (long price : prices) {
            var choices = new ArrayList<Candidate<String>>();
            for (int i = 0; i < width; i++) {
                String key = "k" + i;
                choices.add(new Candidate<>(new Amount<>(key, price), null, false));
                stock.merge(key, price * (runs / width), Long::sum);
            }
            inputs.add(new Input<>(1, choices, InputMode.INDIVISIBLE));
        }
        stock.replaceAll((k, n) -> n + slack);
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>("T", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("T", "T", recipe)));
        var budget = budget();
        try (var work = catalog.begin("T", runs, stock, true, true, budget)
                .graphMode(mode).conditionalPreviews(true);
             var domain = recipe.domain(budget)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            if (mode == GraphMode.FULL && !plan.missingExact().isEmpty()) {
                var proof = work.certificate(2_000_000, 64L << 20);
                var replay = CapturedProof.verifyAgainst(proof, work.proofTarget(2_000_000, 64L << 20), 2_000_000, 64L << 20);
                if (replay.conditional() != CountProof.Verdict.VERIFIED || !replay.checked().contains(CapturedProof.Claim.REFILL_PARETO))
                    throw new AssertionError("Detached bill " + replay + " " + budget.diagnostics());
            }
            var bill = replay(plan, domain, stock, runs);
            var expected = BigInteger.valueOf(Math.max(0, -slack * width));
            if (!bill.values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(expected) ||
                    (slack < 0 ? !(mode == GraphMode.ACYCLIC
                    ? plan.status().conditionalPreview() && !work.latest().status().originalInfeasible() && plan.refillOptimality() == null
                    : plan.status().plan() == PlanningStatus.Plan.REFILL && work.latest().status().originalInfeasible() &&
                    plan.refillOptimality() != null && plan.refillOptimality().quantitiesParetoProven()) : !plan.status().executable()) || budget.nodes() > 100_000)
                throw new AssertionError(mode + " " + bill + " " + budget.diagnostics());
            if (plan.status().executable()) PlanVerifier.verifyRuntimeInventory(plan);
            else {
                // The primary can prove a minimum total and still have
                // incomparable single-material alternatives. Check each against
                // its exact ordinal and all slots, not a projected price.
                var lot = BigInteger.valueOf(Arrays.stream(prices).sum());
                var free = BigInteger.valueOf(runs / width - 1);
                var mixed = lot.multiply(BigInteger.valueOf(runs).subtract(free.multiply(BigInteger.valueOf(width - 1))));
                var alone = lot.multiply(BigInteger.valueOf(runs));
                var expectedBills = new HashSet<Map<String, BigInteger>>();
                stock.forEach((key, held) -> {
                    expectedBills.add(Map.of(key, mixed.subtract(BigInteger.valueOf(held))));
                    expectedBills.add(Map.of(key, alone.subtract(BigInteger.valueOf(held))));
                });
                for (var choice : plan.alternatives()) {
                    expectedBills.remove(replay(choice, domain, stock, runs));
                    PlanVerifier.verifyRuntimeInventory(choice.fundedForVerification());
                }
                if (!expectedBills.isEmpty() || plan.alternativesLimited())
                    throw new AssertionError(mode + " lost single-input alternatives " + expectedBills);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    private static Map<String, BigInteger> replay(GraphPlan<String> plan, CapturedRecipeDomain<String> domain,
                                                    Map<String, Long> stock, long runs) {
        var consumed = new HashMap<String, BigInteger>();
        var fired = BigInteger.ZERO;
        for (var e : plan.patternTimesExact().entrySet()) {
            String id = e.getKey();
            var ordinal = new BigInteger(id.substring(id.lastIndexOf('#') + 1));
            var slots = domain.resolve(ordinal).slots();
            if (!slots.equals(plan.recipes().get(id).slots())) throw new AssertionError(id);
            fired = fired.add(e.getValue());
            for (var slot : slots)
                consumed.merge(slot.key(), e.getValue().multiply(BigInteger.valueOf(slot.amount())), BigInteger::add);
        }
        var bill = new HashMap<String, BigInteger>();
        consumed.forEach((key, n) -> {
            var deficit = n.subtract(BigInteger.valueOf(stock.get(key)));
            if (deficit.signum() > 0) bill.put(key, deficit);
        });
        if (!fired.equals(BigInteger.valueOf(runs)) || !consumed.equals(plan.initialExact()) ||
                !consumed.equals(PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", runs, plan.seeds())) ||
                !bill.equals(plan.missingExact()))
            throw new AssertionError("Bad binding, startup or gap " + bill);
        return bill;
    }

    // Generate witnesses independently of the matching code, including
    // row-specific quantities, private stock and different candidate orders.
    private static void generated(Random random, boolean shortage) {
        int rows = 3 + random.nextInt(5), width = 3 + random.nextInt(12);
        var stock = new LinkedHashMap<String, BigInteger>();
        var copies = new LinkedHashMap<String, BigInteger>();
        for (int i = 0; i < width; i++) {
            copies.put("k" + i, BigInteger.valueOf(1 + random.nextInt(100_000)));
            stock.put("k" + i, BigInteger.valueOf(shortage ? -1 : random.nextInt(100)));
        }
        var budget = budget();
        var replay = new HashMap<String, BigInteger>();
        var prices = new ArrayList<Map<String, BigInteger>>();
        var picks = new ArrayList<Map<String, BigInteger>>();
        var needs = new ArrayList<BigInteger>();
        try (var matching = new CapturedStackMatching<>(stock, budget)) {
            for (int i = 0; i < rows; i++) {
                var price = new LinkedHashMap<String, BigInteger>();
                var keys = new ArrayList<>(copies.keySet());
                Collections.shuffle(keys, random);
                var mass = BigInteger.valueOf(1009 + i * 1061L);
                var factor = BigInteger.valueOf(i == 0 ? 0 : 1 + random.nextInt(8));
                var need = BigInteger.valueOf(1 + random.nextInt(31));
                price.put("private" + i, mass);
                stock.put("private" + i, mass.multiply(need));
                for (String key : keys) {
                    var cost = shortage ? mass : mass.add(BigInteger.valueOf(random.nextInt(300)));
                    var count = copies.get(key).multiply(factor);
                    stock.merge(key, cost.multiply(count), BigInteger::add);
                    price.put(key, cost);
                    need = need.add(count);
                }
                prices.add(price);
                needs.add(need);
                picks.add(new HashMap<>());
                if (!matching.add(price.keySet(), mass, need, picks.get(i), price))
                    throw new AssertionError(matching.declined());
            }
            replay.putAll(stock);
            while (!matching.step()) {}
            for (int i = 0; i < rows; i++) {
                var price = prices.get(i);
                if (!picks.get(i).values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(needs.get(i)))
                    throw new AssertionError("row " + i);
                picks.get(i).forEach((key, n) -> replay.merge(key, price.get(key).multiply(n).negate(), BigInteger::add));
            }
            var gap = replay.values().stream().map(n -> n.negate().max(BigInteger.ZERO)).reduce(BigInteger.ZERO, BigInteger::add);
            if (matching.declined() != null || !replay.equals(stock) || !gap.equals(BigInteger.valueOf(shortage ? width : 0)) ||
                    budget.nodes() > 100_000) throw new AssertionError(gap + " " + budget.diagnostics());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    public static void main(String[] args) {
        for (var mode : List.of(GraphMode.FULL, GraphMode.ACYCLIC)) {
            order(mode, 1, 1_000_003, 1_000_033);
            order(mode, 0, 1_000_003, 1_000_033, 1_000_037);
            order(mode, -1, 1_000_003, 1_000_033, 1_000_037);
        }
        var random = new Random(20261213L);
        for (int i = 0; i < 256; i++) generated(random, (i & 1) != 0);
        System.out.println("CapturedProportionalStacksTest passed (6 orders, 256 generated witnesses)");
    }
}
