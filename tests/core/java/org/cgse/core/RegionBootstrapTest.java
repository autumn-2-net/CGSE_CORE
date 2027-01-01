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
        add(id, List.of(new GraphRecipe.Slot<>(input, 1)), products, active);
    }

    private void add(String id, List<GraphRecipe.Slot<String>> inputs, Map<String, Long> products, boolean active) {
        bindings.put(id, new GraphRecipe<>(id, id, inputs, products));
        outputs.addAll(products.keySet());
        if (active) steps.add(new PlanStep.Batch(id, 1));
    }

    public static void main(String[] args) {
        largeCycles();
        var prefix = new RegionBootstrapTest();
        prefix.add("make", "tool", Map.of("tool", 1L, "T", 1L), true);
        prefix.add("start", "raw", Map.of("tool", 1L), false);
        prefix.seeds.put("tool", 1L);
        prefix.exercise(Map.of(), Map.of("raw", 1L), 1);
        // Reordering the existing word cannot add the missing raw -> tool source.
        prefix.run(Map.of(), Map.of("raw", 1L), 1, 8L << 20, -1, Set.of("graph.region.reorder"));
        prefix.run(Map.of(), null, 1, 8L << 20, -1, Set.of("graph.region.prefix"));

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

    private void compressed(long count, Map<String, Long> stock, Map<String, Long> expected,
                            Map<String, BigInteger> upstream) {
        var body = new PlanStep.Sequence(steps);
        var one = PrimitivePlanOracle.summary(body, bindings, new IdentityHashMap<>());
        for (var key : outputs) {
            var need = one.need().getOrDefault(key, BigInteger.ZERO);
            if (need.signum() > 0 && one.delta().getOrDefault(key, BigInteger.ZERO).signum() >= 0)
                seeds.put(key, need.longValueExact());
        }
        var runs = BigInteger.valueOf(count);
        var original = new RegionSelection.Choice<>(body, SequenceSummary.of(body, bindings), runs, seeds);
        var b = new PlanningBudget(0, 4_000_000, 128L << 20, () -> false, System::nanoTime);
        try (var search = new RegionBootstrap<>(bindings, outputs, original, stock, Set.of(), b)) {
            while (!search.step()) {}
            var result = search.result();
            if (!result.seeds().equals(expected)) throw new AssertionError("startup " + result.seeds());
            var word = PlanStep.repeat(result.body(), result.runs());
            var actual = PrimitivePlanOracle.summary(word, bindings, new IdentityHashMap<>());
            var debits = new LinkedHashMap<String, BigInteger>();
            actual.need().forEach((key, debit) -> {
                if (!outputs.contains(key) && debit.signum() > 0) debits.put(key, debit);
            });
            if (!debits.equals(upstream)) throw new AssertionError("unpaid upstream input " + debits);
            var claimed = result.summary().repeat(result.runs());
            for (var key : claimed.keys())
                if (!claimed.required(key).equals(actual.need().getOrDefault(key, BigInteger.ZERO)))
                    throw new AssertionError("wrong physical prefix " + key);
            for (var key : outputs) {
                var gain = actual.delta().getOrDefault(key, BigInteger.ZERO);
                var promised = one.delta().getOrDefault(key, BigInteger.ZERO).multiply(runs);
                if (gain.compareTo(promised) < 0) throw new AssertionError("lost " + key);
                if (actual.need().getOrDefault(key, BigInteger.ZERO).compareTo(
                        BigInteger.valueOf(stock.getOrDefault(key, 0L))) > 0)
                    throw new AssertionError("unfunded startup " + key);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("retained cycle");
    }

    private static void largeCycles() {
        for (int n : new int[]{3, 7, 24, 64}) for (long count : new long[]{1, 1_000_000_000L, Long.MAX_VALUE}) {
            var ring = new RegionBootstrapTest();
            for (int i = 0; i < n; i++) {
                var out = new LinkedHashMap<String, Long>();
                out.put("S" + ((i + 1) % n), 1L);
                if (i == n - 1) out.put("P", 1L);
                ring.add("R" + i, "S" + i, out, true);
            }
            Collections.reverse(ring.steps);
            ring.compressed(count, Map.of("S0", 1L), Map.of("S0", 1L), Map.of());
            // Only the whole order may quote a hypothetical token. With
            // none on hand one unit is necessary, and also sufficient.
            var budget = new PlanningBudget(0, 4_000_000, 128L << 20, () -> false, System::nanoTime);
            var compiler = new GraphCompiler<>(List.copyOf(ring.bindings.values()));
            var plan = new GraphPlanner<>(compiler).plan("P", count, Map.of(), true, true, budget);
            if (plan.status().executable() || !plan.initialExact().equals(plan.missingExact()) ||
                    plan.missing().size() != 1 || !plan.missing().containsValue(1L) ||
                    plan.missing().keySet().stream().anyMatch(k -> !k.startsWith("S")))
                throw new AssertionError("wrong ring bill " + plan.missing());
            PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
            if (budget.reservedBytes() != 0) throw new AssertionError("retained ring quote");
        }
        var pair = new RegionBootstrapTest();
        pair.add("a", "A", Map.of("A", 1L, "X", 1L), true);
        pair.add("b", "B", Map.of("B", 1L, "Y", 1L), true);
        pair.add("p", List.of(new GraphRecipe.Slot<>("X", 1), new GraphRecipe.Slot<>("Y", 1)),
                Map.of("P", 1L), true);
        var loans = Map.of("A", 1L, "B", 1L);
        pair.compressed(Long.MAX_VALUE, loans, loans, Map.of());
        var grow = new RegionBootstrapTest();
        grow.add("grow", List.of(new GraphRecipe.Slot<>("A", 1), new GraphRecipe.Slot<>("R", 1)),
                Map.of("A", 1L, "P", 1L), true);
        grow.add("make", "R", Map.of("A", 1L), false);
        grow.compressed(Long.MAX_VALUE, Map.of(), Map.of(), Map.of("R", BigInteger.ONE.shiftLeft(63)));
    }

    private void exercise(Map<String, Long> held, Map<String, Long> expected, int count) {
        int visits = run(held, expected, count, 8L << 20, -1);
        for (int at : new int[]{0, visits / 2, visits - 1}) run(held, null, count, 8L << 20, at);
        run(held, null, count, 256, -1);
    }

    private int run(Map<String, Long> held, Map<String, Long> expected, int count, long bytes, int cancel) {
        return run(held, expected, count, bytes, cancel, Set.of());
    }

    private int run(Map<String, Long> held, Map<String, Long> expected, int count, long bytes, int cancel,
                    Set<String> disabled) {
        var original = new PlanStep.Sequence(steps);
        var fallback = new RegionSelection.Choice<>(original, SequenceSummary.of(original, bindings), BigInteger.ONE, seeds);
        var budget = new PlanningBudget(0, 100_000, bytes, () -> false, System::nanoTime).disableAlgorithms(disabled);
        budget.enableAlgorithmMetrics();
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
            var report = budget.algorithmMetrics();
            if (!report.instances().equals(budget.algorithmMetrics().instances()))
                throw new AssertionError("Retired startup still queues work");
            for (var id : disabled) if (report.algorithms().containsKey(id))
                throw new AssertionError("Disabled bootstrap algorithm was scheduled");
        }
        return calls;
    }
}
