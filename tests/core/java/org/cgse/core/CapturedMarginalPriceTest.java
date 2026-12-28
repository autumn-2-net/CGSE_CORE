// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static java.math.BigInteger.ONE;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

public final class CapturedMarginalPriceTest {
    private static final int A = 0, B = 1, C = 2, T = 3, E = 4;
    private static final long WORK = 1_000_000, ROOM = 16L << 20;
    private final List<CapturedCatalog.Entry<Integer>> entries = new ArrayList<>();
    private final List<CapturedCatalog.DomainCoverage> domains = new ArrayList<>();
    private final Map<String, GraphRecipe<Integer>> recipes = new LinkedHashMap<>();
    private final List<PlanStep> actions = new ArrayList<>();

    private void row(String id, int times, Map<Integer, Long> inputs, Map<Integer, Long> outputs) {
        var ports = new ArrayList<CapturedRecipe.Input<Integer>>();
        var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
        new TreeMap<>(inputs).forEach((key, amount) -> {
            var item = new CapturedRecipe.Amount<>(key, amount);
            ports.add(new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(item, null, false))));
            slots.add(new GraphRecipe.Slot<>(key, amount, slots.size()));
        });
        var products = new TreeMap<>(outputs).entrySet().stream()
                .map(e -> new CapturedRecipe.Amount<>(e.getKey(), e.getValue())).toList();
        entries.add(new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(ports, products, true, false)));
        domains.add(new CapturedCatalog.DomainCoverage(id, ONE, ONE, List.of(), true));
        recipes.put(id + "#0", new GraphRecipe<>(id + "#0", id, slots, outputs));
        if (times >= 0) actions.add(new PlanStep.Batch(id + "#0", times));
    }

    private void run(int spare, boolean reserve, boolean joint, boolean dormant, boolean split) {
        // A single unit of A buys 10/9 of B in the continuous relaxation.
        // A second simultaneous product or a reserve can consume that margin.
        var outputs = joint ? Map.of(B, 10L, C, 10L) : Map.of(B, 10L);
        row("roll", 2, Map.of(A, 9L), outputs);
        if (split) row("stamp", 2, Map.of(A, 7L), Map.of(C, 1L));
        else {
            row("line2", -1, Map.of(A, 9L), outputs);
            row("line3", -1, Map.of(A, 9L), outputs);
        }
        if (dormant) row("idle", 0, Map.of(A, 100L), Map.of(E, 1L));
        row("pack", 1, joint || split ? Map.of(B, 20L, C, split ? 2L : 20L) : Map.of(B, 20L), Map.of(T, 1L));
        var stock = split ? Map.of(A, 23L, B, 2L) : Map.of(B, (long) spare, E, 1L);
        Map<Integer, Long> seeds = reserve ? Map.of(B, 1L) : Map.of();
        var budget = new PlanningBudget(0, WORK, ROOM, () -> false, System::nanoTime);
        GraphPlan<Integer> plan;
        try (var assembly = new AllocationSearch.Candidate<>(new PlanStep.Sequence(actions), recipes, T, 1,
                stock, seeds, Set.of(), true, true, true, budget, System.nanoTime())) {
            while (!assembly.step()) {}
            plan = Objects.requireNonNull(assembly.plan);
        }
        PlanVerifier.verify(plan.fundedForVerification());
        var outcome = new CapturedCatalog.Result<>(plan, new CapturedCatalog.Coverage(1, domains, true));
        var order = new CapturedBounds.Order<>(T, 1, stock, Set.of(), seeds, true);
        var input = CapturedProof.capture(entries, true, T, 1, stock, Set.of(), seeds, true, true,
                GraphMode.FULL, null, CapturedBounds.Facts.empty(), WORK, ROOM);
        var expected = new CapturedProof.Target(input.snapshot(), input.request(), GraphMode.FULL);
        try (var scan = new CapturedCertification<>(entries, order, plan, budget)) {
            while (!scan.step()) {}
            var proof = CapturedProof.capture(entries, true, T, 1, stock, Set.of(), seeds, true, true,
                    GraphMode.FULL, outcome, scan.paid(), WORK, ROOM);
            var replay = CapturedProof.verifyAgainst(proof, expected, WORK, ROOM);
            var required = EnumSet.of(ORIGINAL_INFEASIBLE, REFILL_TYPES);
            if (spare == 1 || reserve || joint || split) required.add(REFILL_PARETO);
            if (!replay.anchored() || replay.conditional() != VERIFIED || replay.evidence() != VERIFIED ||
                    !replay.checked().equals(scan.paid().claims()) || !replay.checked().containsAll(required))
                throw new AssertionError(replay);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Unreleased proof workspace");
    }

    public static void main(String[] args) {
        new CapturedMarginalPriceTest().run(2, false, false, false, false);
        new CapturedMarginalPriceTest().run(1, false, false, false, false);
        new CapturedMarginalPriceTest().run(2, true, false, false, false);
        new CapturedMarginalPriceTest().run(2, false, true, false, false);
        new CapturedMarginalPriceTest().run(1, false, false, true, false);
        new CapturedMarginalPriceTest().run(2, false, false, false, true);
    }
}
