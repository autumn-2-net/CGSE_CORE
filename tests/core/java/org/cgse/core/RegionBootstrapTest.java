// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Only a real regional start can replace a fallback loan. External and
 * upstream debits still appear in the word submitted for full verification. */
public final class RegionBootstrapTest {
    private final Map<String, GraphRecipe<String>> bindings = new LinkedHashMap<>();
    private final Set<String> outputs = new LinkedHashSet<>();
    private final List<PlanStep> steps = new ArrayList<>();
    private final Map<String, Long> seeds = new LinkedHashMap<>();

    private void add(String id, String input, Map<String, Long> products, boolean active) {
        bindings.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), products));
        outputs.addAll(products.keySet());
        if (active) steps.add(new PlanStep.Batch(id, 1));
    }

    public static void main(String[] args) {
        var prefix = new RegionBootstrapTest();
        prefix.add("make", "tool", Map.of("tool", 1L, "T", 1L), true);
        prefix.add("start", "raw", Map.of("tool", 1L), false);
        prefix.seeds.put("tool", 1L);
        prefix.exercise(Map.of(), Map.of("raw", 1L), 1);

        int n = 18;
        var ring = new RegionBootstrapTest();
        for (int i = 0; i < n; i++) {
            ring.add("give" + i, "B" + i, Map.of("A" + ((i + 1) % n), 1L, "T", 1L), true);
            ring.seeds.put("B" + i, 1L);
        }
        for (int i = 0; i < n; i++) ring.add("send" + i, "A" + i, Map.of("B" + i, 1L), true);
        // send0, give0, send1, give1, ... restores A0. The held key
        // does not appear in any subset of the original 18 loans.
        ring.exercise(Map.of("A0", 1L), Map.of("A0", 1L), n);
        ring.run(Map.of(), null, n, 1L << 20, -1);
    }

    private void exercise(Map<String, Long> held, Map<String, Long> expected, int count) {
        int visits = run(held, expected, count, 8L << 20, -1);
        for (int at : new int[]{0, visits / 2, visits - 1}) run(held, null, count, 8L << 20, at);
        run(held, null, count, 256, -1);
    }

    private int run(Map<String, Long> held, Map<String, Long> expected, int count, long bytes, int cancel) {
        var original = new PlanStep.Sequence(steps);
        var fallback = new RegionSelection.Choice<>(original, SequenceSummary.of(original, bindings), BigInteger.ONE, seeds);
        var budget = new PlanningBudget(0, 100_000, bytes, () -> false, System::nanoTime);
        int calls = 0;
        try (var startup = new RegionBootstrap<>(bindings, outputs, fallback, held, Set.of(), budget)) {
            try {
                do { if (calls++ == cancel) budget.cancel(); } while (!startup.step());
                if (cancel >= 0) throw new AssertionError("Cancellation missed");
            } catch (CancellationException ex) {
                if (cancel < 0) throw ex;
            }
            var choice = startup.result();
            if (expected == null) {
                if (choice != fallback) throw new AssertionError("Changed original loan without a funded start");
                return calls;
            }
            var word = PlanStep.repeat(choice.body(), choice.runs());
            var flow = PrimitivePlanOracle.summary(word, bindings, new IdentityHashMap<>());
            flow.need().forEach((key, need) -> {
                if (need.compareTo(BigInteger.valueOf(expected.getOrDefault(key, 0L))) > 0)
                    throw new AssertionError("Unfunded opening " + key + "=" + need);
            });
            if (flow.delta().getOrDefault("T", BigInteger.ZERO).compareTo(BigInteger.valueOf(count)) < 0)
                throw new AssertionError("Lost output");
            if (!PlanVerifier.initial(word, bindings, "T", count, choice.seeds()).equals(expected))
                throw new AssertionError("Upstream bill changed");
            if (held.isEmpty() ? !choice.seeds().isEmpty() : !choice.seeds().equals(held))
                throw new AssertionError("Wrong reserves " + choice.seeds());
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Startup workspace leaked");
        }
        return calls;
    }
}
