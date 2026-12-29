// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

public final class CapturedProducerPairingTest {
    private record Result(int retries, Map<BigInteger, BigInteger> batches) {}

    private static Result recover(int width, boolean mixed, boolean ambiguous, int retry, boolean withoutIndex) {
        return recover(width, mixed, ambiguous, retry, withoutIndex, false);
    }

    private static Result recover(int width, boolean mixed, boolean ambiguous, int retry, boolean withoutIndex, boolean first) {
        var inputs = new ArrayList<Input<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var producers = new HashMap<String, List<Integer>>();
        var allocation = new ArrayList<Map<Integer, BigInteger>>();
        var n = valueOf(1_000_000_000L);
        for (int i = 0; i < width; i++) {
            int copies = mixed ? 2 + i % 3 : 1;
            var choices = new ArrayList<Candidate<String>>();
            for (String prefix : List.of("a", "b", "c"))
                choices.add(new Candidate<>(new Amount<>(prefix + i, 1), null, false));
            inputs.add(new Input<>(copies, choices, mixed ? InputMode.MIXED : InputMode.INDIVISIBLE));
            stock.put("a" + i, (long) copies);
            producers.put("b" + i, List.of(i % 2));
            producers.put("c" + i, List.of(1 - i % 2));
            var row = new LinkedHashMap<Integer, BigInteger>();
            row.put(0, valueOf(copies));
            row.put(1, valueOf(copies).multiply((i & 1) == 0 ? n : ONE));
            row.put(2, valueOf(copies).multiply((i & 1) == 0 ? ONE : n));
            allocation.add(row);
        }
        if (ambiguous) producers.put("b1", List.of(0, 1));
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>("T", 1)), false, false);
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime);
        try (var domain = recipe.domain(budget);
             var recovery = new CapturedAllocationRecovery<>(recipe, domain, n.add(TWO), allocation, budget)) {
            int retries = recovery.prioritize(stock, Set.of(), Map.of(), retry,
                    withoutIndex ? Map.of() : producers, first);
            while (!recovery.step()) {}
            if (!recovery.complete()) throw new AssertionError("partial recovery");
            if (!withoutIndex && !ambiguous && retry == (first ? 0 : 1)) {
                if (recovery.results().size() != 3 || !recovery.results().get(0).equals(ZERO))
                    throw new AssertionError(recovery.results());
                for (var e : recovery.batches().entrySet()) {
                    int expected = e.getKey().equals(ZERO) ? -1 : e.getValue().equals(n) ? 0 : 1;
                    for (var slot : domain.resolve(e.getKey()).slots()) {
                        var owner = producers.getOrDefault(slot.key(), List.of(-1)).get(0);
                        if (owner != expected) throw new AssertionError(slot);
                    }
                }
            }
            return new Result(retries, recovery.batches());
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("pairing leak");
        }
    }

    public static void main(String[] args) {
        for (boolean mixed : List.of(false, true)) {
            if (!recover(64, mixed, false, 1, false).equals(recover(64, mixed, false, 0, false, true)))
                throw new AssertionError("promoted source pairing changed the batches");
            for (int retry = 0; retry <= 4; retry++) {
                var plain = recover(3, mixed, false, retry, true);
                var indexed = recover(3, mixed, false, retry == 0 ? 0 : retry + 1, false);
                if (plain.retries() != 4 || indexed.retries() != 5 || !plain.batches().equals(indexed.batches()) ||
                        !plain.equals(recover(3, mixed, true, retry, false)) ||
                        !plain.equals(recover(3, mixed, true, retry, false, true)) ||
                        !indexed.equals(recover(3, mixed, false, retry + 1, false, true)))
                    throw new AssertionError("lost rotation " + retry);
            }
        }
        System.out.println("CapturedProducerPairingTest passed");
    }
}
