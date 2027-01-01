// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

public final class NextSupportTest {
    private static PlanningBudget budget() {
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 60_000_000, 128L << 20,
                () -> false, System::nanoTime);
        budget.enableMetrics();
        return budget;
    }

    public static void main(String[] args) {
        for (boolean reverse : new boolean[]{false, true}) {
            closure(reverse, false);
            closure(reverse, true);
        }
        blockedCycle();
        for (int n : new int[]{255, 256, 257}) boundary(1, n, 1);
        boundary(9, 16, 1_000_000_000_000L);
        incomplete();
    }

    private static Candidate<String> key(String key) {
        return new Candidate<>(new Amount<>(key, 1), null, false);
    }

    private static Input<String> one(String key) {
        return new Input<>(1, List.of(key(key)));
    }

    private static CapturedCatalog.Entry<String> pattern(String id, List<Input<String>> inputs, String... outputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                Arrays.stream(outputs).map(k -> new Amount<>(k, 1)).toList(), true, false));
    }

    private static void closure(boolean reverse, boolean refill) {
        var choose = new Input<>(1, List.of(new Candidate<>(new Amount<>("red", 1), "redCan", false),
                new Candidate<>(new Amount<>("blue", 1), "blueCan", false)));
        var sources = new ArrayList<>(List.of(
                pattern("paint", List.of(choose, one("brush")), "P", "co"),
                pattern("brush", List.of(one("raw")), "brush"),
                pattern("raw", List.of(), "raw"),
                pattern("unseeded", List.of(one("loop")), "blue"),
                pattern("back", List.of(one("blue")), "loop")));
        if (reverse) Collections.reverse(sources);
        var providers = new LinkedHashMap<String, List<Integer>>();
        for (int i = 0; i < sources.size(); i++) {
            var recipe = sources.get(i).recipe();
            for (var o : recipe.outputs()) providers.put(o.what(), List.of(i));
            for (var input : recipe.inputs()) for (var v : input.candidates())
                if (v.remaining() != null) providers.put(v.remaining(), List.of(i));
        }
        var b = budget();
        Set<String> external = refill ? Set.of("red", "blue") : Set.of("red");
        try (var support = new CapturedFlowSupport<>(sources, providers, Map.of(), external, b)) {
            support.root("P");
            support.root("blueCan"); // A final seed does not fund its own production.
            while (!support.step()) {}
            if (!support.supports("P") || !support.supports("co") || !support.supports("redCan") ||
                    support.supports("blueCan") != refill || support.supports("loop") != refill)
                throw new AssertionError("Unsound conditional return");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Support reservation leak");
    }

    private static void blockedCycle() {
        var inputs = new Input<>(1, List.of(key("cold"), key("ready")));
        var sources = new ArrayList<CapturedCatalog.Entry<String>>();
        sources.add(pattern("goal", List.of(inputs), "P"));
        // A large unsupported supplier set must not crowd out a terminal option.
        for (int i = 0; i < 520; i++) sources.add(pattern("cold" + i, List.of(one("cold")), "cold"));
        var budget = budget();
        var work = new CapturedCatalog<>(sources).begin("P", 1, Map.of("ready", 1L), false, true, budget);
        var answer = PlanRetention.solve(work, budget);
        if (!answer.plan().status().executable() || !answer.plan().initial().equals(Map.of("ready", 1L)) ||
                answer.plan().patternTimesExact().size() != 1 || answer.coverage().domains().stream().noneMatch(d ->
                        d.id().equals("goal") && d.expanded().signum() == 0 && d.additional().equals(List.of(BigInteger.ONE))))
            throw new AssertionError(budget.diagnostics());
        PlanVerifier.verifyRuntimeInventory(answer.plan());
        NextBindingSessionTest.evidence(work, GraphMode.FULL, false, false);
        if (budget.reservedBytes() != 0) throw new AssertionError("Cold graph leak");
    }

    private static void boundary(int slots, int choices, long count) {
        var inputs = new ArrayList<Input<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (int i = 0; i < slots; i++) {
            var options = new ArrayList<Candidate<String>>();
            for (int j = 0; j < choices; j++) options.add(key("dye" + i + "{variant:" + j + "}"));
            inputs.add(new Input<>(1, options));
            stock.put(options.get(choices - 1).stack().what(), count);
        }
        var b = budget();
        var answer = new CapturedCatalog<>(List.of(pattern("goal", inputs, "P"))).plan("P", count, stock, false, true, b);
        var scope = answer.coverage().domains().get(0);
        var last = BigInteger.valueOf(choices).pow(slots).subtract(BigInteger.ONE);
        System.out.println("shape=" + slots + "x" + choices + " work=" + b.nodes() +
                " expanded=" + scope.expanded() + " additional=" + scope.additional() + " result=" + answer.plan().status());
        if (!answer.plan().status().executable() || !stock.equals(answer.plan().initial()) || b.reservedBytes() != 0)
            throw new AssertionError("Missing final candidate");
        if (scope.expanded().signum() != 0 || !scope.additional().equals(List.of(last)))
            throw new AssertionError("Lost sparse ordinal");
        PlanVerifier.verify(answer.plan());
    }

    private static void incomplete() {
        var catalog = new CapturedCatalog<>(List.of(pattern("goal", List.of(one("missing")), "P")), false);
        var b = budget();
        var result = catalog.plan("P", 1, Map.of(), false, true, b);
        if (result.coverage().complete() || result.plan().status().proof() == PlanningStatus.Proof.INFEASIBLE ||
                result.plan().status().executable() || !result.plan().missingExact().isEmpty())
            throw new AssertionError("Restricted conclusion escaped");
        try (var work = catalog.begin("P", 1, Map.of(), false, true, b).conditionalPreviews(true)) {
            while (!work.step()) {}
            var preview = work.result().plan();
            if (preview.status().model() != PlanningStatus.Model.INCOMPLETE ||
                    !preview.missingExact().equals(Map.of("missing", BigInteger.ONE)))
                throw new AssertionError("Lost conditional refill " + preview.status());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Incomplete capture leaked");
    }
}
