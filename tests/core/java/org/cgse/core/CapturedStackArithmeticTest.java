// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

public final class CapturedStackArithmeticTest {
    private static Candidate<String> item(String key, long size) {
        return new Candidate<>(new Amount<>(key, size), null, false);
    }

    private static void checkPlan(List<Input<String>> inputs, Map<String, Long> stock,
                                  long runs, long expected, GraphMode mode) {
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime);
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>("T", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("T", "T", recipe)));
        try (var work = catalog.begin("T", runs, stock, true, true, budget)
                .graphMode(mode).conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            if (mode == GraphMode.FULL && !plan.missingExact().isEmpty()) {
                var proof = work.certificate(2_000_000, 64L << 20);
                var replay = CapturedProof.verifyAgainst(proof, work.proofTarget(2_000_000, 64L << 20), 2_000_000, 64L << 20);
                if (replay.conditional() != CountProof.Verdict.VERIFIED || !replay.checked().contains(CapturedProof.Claim.REFILL_PARETO))
                    throw new AssertionError("Detached bill " + replay + " " + budget.diagnostics());
            }
            var need = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", runs, plan.seeds());
            var bill = new LinkedHashMap<String, BigInteger>();
            need.forEach((key, value) -> {
                var delta = value.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L)));
                if (delta.signum() > 0) bill.put(key, delta);
            });
            if ((expected == 0 ? !plan.status().executable() : !(mode == GraphMode.ACYCLIC
                    ? plan.status().conditionalPreview() && !work.latest().status().originalInfeasible() && plan.refillOptimality() == null
                    : plan.status().plan() == PlanningStatus.Plan.REFILL && work.latest().status().originalInfeasible() &&
                    plan.refillOptimality() != null && plan.refillOptimality().quantitiesParetoProven())) ||
                    !need.equals(plan.initialExact()) || !bill.equals(plan.missingExact()) ||
                    !bill.values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.valueOf(expected)) ||
                    !plan.patternTimesExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add)
                            .equals(BigInteger.valueOf(runs)))
                throw new AssertionError(mode + " " + plan.status() + " " + bill + " " + budget.diagnostics());
            if (plan.status().executable()) PlanVerifier.verify(plan);
            try (var domain = recipe.domain(budget)) {
                for (String id : plan.patternTimesExact().keySet()) {
                    var ordinal = new BigInteger(id.substring(id.lastIndexOf('#') + 1));
                    if (!domain.resolve(ordinal).slots().equals(plan.recipes().get(id).slots()))
                        throw new AssertionError("Incorrect binding " + id);
                }
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
        }
    }

    private static void check(List<Input<String>> inputs, Map<String, Long> stock,
                              long runs, long expected, GraphMode mode) {
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime);
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>("T", 1)), false, false);
        try (var domain = new CapturedRecipeDomain<>(recipe, budget);
             var matcher = new CapturedTerminalMatching<>(stock, Map.of(), Map.of("T", List.of(0)),
                     Set.of(), "T", runs, false, mode, budget)) {
            matcher.addSource(0, recipe, domain);
            while (!matcher.step()) {}
            var left = new HashMap<>(stock);
            long fired = 0;
            for (var variant : matcher.results()) {
                long count = variant.firings().longValueExact();
                fired += count;
                for (var slot : domain.resolve(variant.ordinal()).slots())
                    left.merge(slot.key(), -Math.multiplyExact(slot.amount(), count), Math::addExact);
            }
            var bill = new HashMap<String, BigInteger>();
            left.forEach((key, n) -> { if (n < 0) bill.put(key, BigInteger.valueOf(-n)); });
            long gap = bill.values().stream().mapToLong(BigInteger::longValueExact).sum();
            if (matcher.declined() != null || fired != runs || !matcher.missing().equals(bill) ||
                    gap != expected || budget.nodes() > 100_000)
                throw new AssertionError(mode + " fired=" + fired + " gap=" + gap + " work=" +
                        budget.nodes() + " " + budget.diagnostics());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    private static void pair(boolean scaled, GraphMode mode) {
        long runs = 1_000_000_000L;
        var stock = new LinkedHashMap<String, Long>();
        var first = new ArrayList<Candidate<String>>();
        var second = new ArrayList<Candidate<String>>();
        // A witness takes runs/256 copies of each available edge. Scaling
        // adds unusable residues and one private key per group.
        for (int i = 0; i < 256; i++) {
            long scale = scaled ? i % 7 + 1 : 1;
            long a = 1_000_003L * scale, b = 1_000_033L * scale;
            String key = "k" + i;
            String other = scaled && i == 0 ? "private" : key;
            first.add(item(key, a));
            second.add(item(other, b));
            stock.put(key, a * (runs / 256) + scale - 1);
            stock.merge(other, b * (runs / 256), Long::sum);
        }
        if (scaled) Collections.reverse(second);
        check(List.of(new Input<>(1, first), new Input<>(1, second)), stock, runs, 0, mode);
        if (!scaled) checkPlan(List.of(new Input<>(1, first, InputMode.INDIVISIBLE),
                new Input<>(1, second, InputMode.INDIVISIBLE)), stock, runs, 0, mode);
    }

    private static void discounts(GraphMode mode) {
        var stock = new LinkedHashMap<String, Long>();
        var choices = new ArrayList<Candidate<String>>();
        for (int i = 0; i < 256; i++) {
            choices.add(item("k" + i, 1000 + i));
            stock.put("k" + i, 999L + i);
        }
        // Every key funds all but one item of its first stack.
        check(List.of(new Input<>(1, choices)), stock, 128, 128, mode);
        checkPlan(List.of(new Input<>(1, choices, InputMode.INDIVISIBLE)), stock, 128, 128, mode);
        // Take all free stacks, the two cheapest discounts, then (for
        // larger demand) all discounts followed by full-price stacks.
        var row = new Input<>(1, List.of(item("a", 7), item("b", 13), item("c", 8)));
        var balance = Map.of("a", 8L, "b", 25L, "c", 6L);
        check(List.of(row), balance, 4, 3, mode);
        check(List.of(row), balance, 7, 23, mode);
    }

    public static void main(String[] args) {
        for (var mode : List.of(GraphMode.FULL, GraphMode.ACYCLIC)) {
            pair(false, mode);
            pair(true, mode);
            discounts(mode);
        }
        System.out.println("CapturedStackArithmeticTest passed");
    }
}
